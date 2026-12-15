#!/usr/bin/env python3
"""
서울 버스·지하철 노선 데이터를 받아 앱에 넣을 transit.db(SQLite)를 만듭니다.

  python tools/build_transit_db.py            # 버스 + 지하철
  python tools/build_transit_db.py --skip-subway

인증키는 프로젝트 루트의 local.properties 에서 읽습니다(명령줄 인자로도 줄 수 있음).
  DATA_GO_KR_KEY=...   공공데이터포털: 서울특별시_노선정보조회 서비스 (버스 노선·경유 정류소)
  SEOUL_DATA_KEY=...   서울 열린데이터광장: 서울교통공사 노선별 지하철역 정보, 역사마스터(좌표)

API 응답은 tools/.cache/ 에 저장되므로, 일일 호출 한도(개발계정 1,000건)에 걸려 멈추면
다음 날 같은 명령을 다시 실행하면 이어서 받습니다.

결과: app/src/main/assets/databases/transit.db
표 구조는 Room 이 만든 app/schemas/.../1.json 을 그대로 따릅니다.
"""
import argparse
import hashlib
import json
import os
import re
import sqlite3
import sys
import time
import urllib.parse
import urllib.request
from datetime import date

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CACHE = os.path.join(ROOT, "tools", ".cache")
SCHEMA = os.path.join(ROOT, "app", "schemas", "kr.transportalarm.data.TransitDatabase", "1.json")
OUT = os.path.join(ROOT, "app", "src", "main", "assets", "databases", "transit.db")

BUS_BASE = "http://ws.bus.go.kr/api/rest/busRouteInfo"
SEOUL_BASE = "http://openapi.seoul.go.kr:8088"

# 서울 버스 노선 유형 코드
ROUTE_TYPES = {"1": "공항", "2": "마을", "3": "간선", "4": "지선", "5": "순환", "6": "광역",
               "7": "인천", "8": "경기", "9": "폐지", "0": "공용"}


class QuotaExceeded(Exception):
    pass


def read_local_properties():
    props = {}
    path = os.path.join(ROOT, "local.properties")
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            for line in f:
                if "=" in line and not line.lstrip().startswith("#"):
                    k, v = line.split("=", 1)
                    props[k.strip()] = v.strip().strip('"')
    return props


def fetch_json(url, cache_key, calls):
    """URL 을 받아 JSON 으로 돌려줍니다. 같은 요청은 캐시에서 읽습니다."""
    os.makedirs(CACHE, exist_ok=True)
    path = os.path.join(CACHE, hashlib.sha1(cache_key.encode()).hexdigest() + ".json")
    if os.path.exists(path):
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    if calls["left"] <= 0:
        raise QuotaExceeded()
    calls["left"] -= 1
    for attempt in range(3):
        try:
            with urllib.request.urlopen(url, timeout=20) as r:
                text = r.read().decode("utf-8")
            break
        except Exception as e:  # 네트워크 일시 오류
            if attempt == 2:
                raise
            print(f"  재시도 ({e})", file=sys.stderr)
            time.sleep(2)
    try:
        data = json.loads(text)
    except json.JSONDecodeError:
        # 인증 오류 등은 XML 로 옵니다.
        if "LIMITED_NUMBER_OF_SERVICE_REQUESTS" in text:
            raise QuotaExceeded()
        raise RuntimeError(f"JSON 이 아닌 응답: {text[:300]}")
    with open(path, "w", encoding="utf-8") as f:
        json.dump(data, f, ensure_ascii=False)
    time.sleep(0.05)
    return data


# ───────────────────────── 버스 ─────────────────────────

def bus_items(data, what):
    header = data.get("msgHeader") or {}
    code = str(header.get("headerCd", "0"))
    if code not in ("0", "4"):  # 4 = 결과 없음
        msg = header.get("headerMsg", "")
        if code in ("7", "8", "22") or "LIMIT" in msg.upper() or "초과" in msg:
            raise QuotaExceeded()
        raise RuntimeError(f"{what}: 오류 {code} {msg}")
    return ((data.get("msgBody") or {}).get("itemList")) or []


def collect_bus(key, calls):
    k = key if "%" in key else urllib.parse.quote(key, safe="")
    routes = {}
    # 노선번호 부분 검색으로 전체 노선을 모읍니다(숫자 하나씩 + 숫자 없는 노선용 글자).
    for term in list("0123456789") + ["N", "심야", "TOUR", "A", "순환", "맞춤"]:
        url = f"{BUS_BASE}/getBusRouteList?serviceKey={k}&strSrch={urllib.parse.quote(term)}&resultType=json"
        for it in bus_items(fetch_json(url, "routelist:" + term, calls), "노선목록"):
            routes[it["busRouteId"]] = it
    print(f"버스 노선 {len(routes)}개 발견")

    out_routes, out_patterns = [], []
    done = 0
    for rid, r in sorted(routes.items()):
        rtype = str(r.get("routeType", ""))
        if rtype == "9":
            continue
        url = f"{BUS_BASE}/getStaionByRoute?serviceKey={k}&busRouteId={rid}&resultType=json"
        try:
            items = bus_items(fetch_json(url, "stations:" + rid, calls), "경유정류소")
        except QuotaExceeded:
            print(f"\n일일 호출 한도에 도달했습니다. {done}/{len(routes)} 노선 완료. 내일 다시 실행하면 이어서 받습니다.")
            raise
        done += 1
        if done % 50 == 0:
            print(f"  {done}/{len(routes)}")
        stops = []
        for it in sorted(items, key=lambda x: int(x["seq"])):
            try:
                stops.append({
                    "id": it.get("station") or it.get("arsId") or "",
                    "name": it["stationNm"],
                    "lat": float(it["gpsY"]), "lng": float(it["gpsX"]),
                    "seq": int(it["seq"]),
                    "dir": it.get("direction") or "",
                    "turn": it.get("transYn") == "Y",
                })
            except (KeyError, ValueError):
                continue
        if len(stops) < 2:
            continue
        name = r["busRouteNm"]
        detail = f"{ROUTE_TYPES.get(rtype, '버스')} · {r.get('stStationNm', '')} ↔ {r.get('edStationNm', '')}"
        out_routes.append((rid, "BUS", name, detail))

        # 회차 정류소(transYn=Y)를 기준으로 가는 방향 / 오는 방향 두 경로로 나눕니다.
        turn = next((i for i, s in enumerate(stops) if s["turn"]), None)
        if turn is None or turn in (0, len(stops) - 1):
            parts = [stops]
        else:
            parts = [stops[: turn + 1], stops[turn:]]
        for part in parts:
            if len(part) < 2:
                continue
            label = part[0]["dir"] or part[-1]["name"]
            out_patterns.append((rid, f"{label} 방면", 0, part))
    return out_routes, out_patterns


# ───────────────────────── 지하철 ─────────────────────────

def seoul_rows(key, service, calls, extra=""):
    rows, start = [], 1
    while True:
        end = start + 999
        url = f"{SEOUL_BASE}/{key}/json/{service}/{start}/{end}/{extra}"
        data = fetch_json(url, f"seoul:{service}:{start}:{extra}", calls)
        body = data.get(service)
        if not body:
            res = data.get("RESULT") or {}
            raise RuntimeError(f"{service}: {res.get('CODE')} {res.get('MESSAGE')}")
        rows += body.get("row", [])
        total = int(body.get("list_total_count", 0))
        if end >= total:
            return rows
        start = end + 1


def norm_station(name):
    return re.sub(r"\(.*?\)", "", name).replace(" ", "").removesuffix("역")


def norm_line(line):
    m = re.match(r"0*(\d+)호선", line.strip())
    return f"{m.group(1)}호선" if m else line.strip()


def code_key(code):
    m = re.match(r"([A-Za-z]*)(\d+)(?:-(\d+))?", code)
    if not m:
        return ("~", 0, 0)
    return (m.group(1), int(m.group(2)), int(m.group(3) or 0))


def collect_subway(key, calls, coords_csv=None):
    stations = seoul_rows(key, "SearchSTNBySubwayLineInfo", calls)
    print(f"지하철역 {len(stations)}개 (서울교통공사 노선)")

    coords = {}
    if coords_csv:
        import csv
        with open(coords_csv, encoding="utf-8-sig") as f:
            for row in csv.DictReader(f):
                coords[(norm_station(row["역명"]), norm_line(row["호선"]))] = (float(row["위도"]), float(row["경도"]))
    else:
        # 서울시 역사마스터 정보(역명·호선·위도·경도). 필드명은 BLDN_NM/ROUTE/LAT/LOT 로 추정.
        for r in seoul_rows(key, "subwayStationMaster", calls):
            try:
                coords[(norm_station(r["BLDN_NM"]), norm_line(r["ROUTE"]))] = (float(r["LAT"]), float(r["LOT"]))
            except (KeyError, ValueError):
                continue
    print(f"역 좌표 {len(coords)}개")

    by_line = {}
    missing = []
    for s in stations:
        line = norm_line(s["LINE_NUM"])
        c = coords.get((norm_station(s["STATION_NM"]), line))
        if c is None:
            # 같은 역명의 다른 호선 좌표라도 씁니다(환승역은 위치가 거의 같음).
            c = next((v for (n, _), v in coords.items() if n == norm_station(s["STATION_NM"])), None)
        if c is None:
            missing.append(f"{line} {s['STATION_NM']}")
            continue
        by_line.setdefault(line, []).append({
            "id": s["STATION_CD"], "name": s["STATION_NM"], "code": s["FR_CODE"],
            "lat": c[0], "lng": c[1], "seq": 0,
        })
    if missing:
        print(f"좌표가 없어 뺀 역 {len(missing)}개: {', '.join(missing[:20])}{' …' if len(missing) > 20 else ''}")

    out_routes, out_patterns = [], []
    for line, sts in sorted(by_line.items()):
        rid = f"SUBWAY_{line}"
        groups = {}
        for s in sts:
            prefix, num, sub = code_key(s["code"])
            gkey = (prefix, num) if sub else (prefix, None)
            groups.setdefault(gkey, []).append(s)
        main_key = max(groups, key=lambda g: len(groups[g]))
        main = sorted(groups.pop(main_key), key=lambda s: code_key(s["code"]))
        circular = line == "2호선"
        out_routes.append((rid, "SUBWAY", line, "지하철 · 서울교통공사"))
        if circular:
            out_patterns.append((rid, "외선순환", 1, main))
            out_patterns.append((rid, "내선순환", 1, main[:1] + main[:0:-1]))
        else:
            out_patterns.append((rid, f"{main[-1]['name']} 방면", 0, main))
            out_patterns.append((rid, f"{main[0]['name']} 방면", 0, main[::-1]))
        # 지선: 가장 가까운 본선 역에 이어 붙입니다.
        for g in groups.values():
            br = sorted(g, key=lambda s: code_key(s["code"]))
            first = br[0]
            base = min(main, key=lambda m: (m["lat"] - first["lat"]) ** 2 + (m["lng"] - first["lng"]) ** 2)
            path = [base] + br
            out_patterns.append((rid, f"{path[-1]['name']} 방면(지선)", 0, path))
            out_patterns.append((rid, f"{base['name']} 방면(지선)", 0, path[::-1]))
    return out_routes, out_patterns


# ───────────────────────── DB 쓰기 ─────────────────────────

def write_db(routes, patterns, sources):
    with open(SCHEMA, encoding="utf-8") as f:
        db = json.load(f)["database"]
    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    tmp = OUT + ".tmp"
    if os.path.exists(tmp):
        os.remove(tmp)
    con = sqlite3.connect(tmp)
    for e in db["entities"]:
        con.execute(e["createSql"].replace("${TABLE_NAME}", e["tableName"]))
        for idx in e.get("indices", []):
            con.execute(idx["createSql"].replace("${TABLE_NAME}", e["tableName"]))
    for q in db.get("setupQueries", []):
        con.execute(q)
    con.execute(f"PRAGMA user_version = {db['version']}")

    con.executemany("INSERT OR REPLACE INTO route VALUES (?,?,?,?)", routes)
    n_stops = 0
    for pid, (rid, direction, circular, stops) in enumerate(patterns, start=1):
        con.execute("INSERT INTO pattern VALUES (?,?,?,?)", (pid, rid, direction, circular))
        rows = [(pid, i, s["id"], s["name"], s["lat"], s["lng"], s["seq"]) for i, s in enumerate(stops)]
        con.executemany("INSERT INTO pattern_stop VALUES (?,?,?,?,?,?,?)", rows)
        n_stops += len(rows)
    con.executemany("INSERT INTO meta VALUES (?,?)", [
        ("built_at", date.today().isoformat()),
        ("sources", sources),
    ])
    con.commit()
    con.execute("VACUUM")
    con.close()
    os.replace(tmp, OUT)
    size = os.path.getsize(OUT) / 1024 / 1024
    print(f"\n완료: 노선 {len(routes)}개, 경로 {len(patterns)}개, 정류장 {n_stops}개 → {OUT} ({size:.1f} MB)")


def main():
    props = read_local_properties()
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data-go-kr-key", default=os.environ.get("DATA_GO_KR_KEY") or props.get("DATA_GO_KR_KEY"))
    ap.add_argument("--seoul-key", default=os.environ.get("SEOUL_DATA_KEY") or props.get("SEOUL_DATA_KEY"))
    ap.add_argument("--skip-bus", action="store_true")
    ap.add_argument("--skip-subway", action="store_true")
    ap.add_argument("--subway-coords", help="역명,호선,위도,경도 열이 있는 CSV (역사마스터 API 대신)")
    ap.add_argument("--max-calls", type=int, default=950, help="이번 실행에서 보낼 최대 API 호출 수")
    a = ap.parse_args()

    calls = {"left": a.max_calls}
    routes, patterns, sources = [], [], []
    try:
        if not a.skip_bus:
            if not a.data_go_kr_key:
                sys.exit("DATA_GO_KR_KEY 가 없습니다. local.properties 에 넣거나 --skip-bus 를 쓰세요.")
            r, p = collect_bus(a.data_go_kr_key, calls)
            routes += r; patterns += p
            sources.append("서울특별시_노선정보조회(공공데이터포털)")
        if not a.skip_subway:
            if not a.seoul_key:
                print("SEOUL_DATA_KEY 가 없어 지하철은 건너뜁니다.")
            else:
                r, p = collect_subway(a.seoul_key, calls, a.subway_coords)
                routes += r; patterns += p
                sources.append("서울교통공사 노선별 지하철역 정보, 서울시 역사마스터 정보(열린데이터광장)")
    except QuotaExceeded:
        sys.exit(2)
    if not routes:
        sys.exit("받은 노선이 없습니다.")
    write_db(routes, patterns, "; ".join(sources))


if __name__ == "__main__":
    main()
