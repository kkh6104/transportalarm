#!/usr/bin/env python3
"""
서울 버스·지하철 노선 데이터를 받아 앱에 넣을 transit.db(SQLite)를 만듭니다.

  python tools/build_transit_db.py            # 버스 + 지하철
  python tools/build_transit_db.py --skip-subway

인증키는 프로젝트 루트의 local.properties 에서 읽습니다(명령줄 인자로도 줄 수 있음).
  DATA_GO_KR_KEY=...   공공데이터포털: 서울특별시_노선정보조회 서비스 (버스 노선·경유 정류소)
  SEOUL_DATA_KEY=...   서울 열린데이터광장: 서울교통공사 노선별 지하철역 정보, 역사마스터(좌표)

API 응답은 tools/.cache/ 에 저장되므로, 일일 호출 한도(개발계정 1,000건)에 걸려 멈추면(종료 코드 2)
다음 날 같은 명령을 다시 실행하면 이어서 받습니다. 저장한 지 --refresh-days(기본 20일)가 지난 응답은
다시 받으므로, 한 달에 한 번 실행하면 그달 노선도가 반영됩니다.

  --manifest out/transit-data.json   앱이 새 데이터를 확인할 때 읽는 버전 정보(JSON)를 함께 씁니다.
  --smoke                            API 마다 한 번씩만 호출해 키·접속을 확인하고 끝냅니다.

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
from datetime import date, datetime, timezone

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


REFRESH_SECONDS = 20 * 86400


def _cacheable(data):
    """정상 응답만 캐시합니다. 오류(한도 초과 등)를 저장하면 다음 실행이 계속 실패합니다."""
    header = data.get("msgHeader") if isinstance(data, dict) else None
    if header is not None:
        return str(header.get("headerCd", "")) in ("0", "4")
    if isinstance(data, dict) and "RESULT" in data and len(data) == 1:
        return False  # 서울 열린데이터광장 오류 응답
    if isinstance(data, dict) and "errorMessage" in data:
        return str((data.get("errorMessage") or {}).get("code", "")).startswith("INFO-0")
    return True


def fetch_json(url, cache_key, calls):
    """URL 을 받아 JSON 으로 돌려줍니다. 같은 요청은 캐시에서 읽습니다."""
    os.makedirs(CACHE, exist_ok=True)
    path = os.path.join(CACHE, hashlib.sha1(cache_key.encode()).hexdigest() + ".json")
    if calls.get("cache_only"):
        if not os.path.exists(path):
            if cache_key.startswith("stations:"):
                calls["missing"] += 1
                return {"msgHeader": {"headerCd": "4"}}
            raise SystemExit(f"필수 캐시가 없습니다: {cache_key}")
        with open(path, encoding="utf-8") as f:
            return json.load(f)
    if os.path.exists(path) and time.time() - os.path.getmtime(path) < REFRESH_SECONDS:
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
    if _cacheable(data):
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
            # 첫 정류소가 회차 정류소면 아직 이전 방향값을 갖고 있어 두 번째 정류소 값을 씁니다.
            label = part[1]["dir"] or part[-1]["name"]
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


# 역사마스터의 ROUTE 이름 → 노선별 지하철역 정보의 LINE_NUM 이름
LINE_ALIASES = {
    "경부선": "1호선", "경인선": "1호선", "경원선": "1호선", "장항선": "1호선",
    "일산선": "3호선", "과천선": "4호선", "안산선": "4호선", "진접선": "4호선",
    "별내선": "8호선", "경의중앙선": "경의선", "중앙선": "경의선",
    "분당선": "수인분당선", "수인선": "수인분당선",
    "신분당선(연장)": "신분당선", "신분당선(연장2)": "신분당선",
    "공항철도1호선": "공항철도", "수도권 광역급행철도": "GTX-A", "김포골드라인": "김포도시철도",
    "에버라인선": "용인경전철", "우이신설선": "우이신설경전철", "의정부선": "의정부경전철",
    "인천1호선": "인천선",
}

# 노선별 지하철역 정보의 역명 → 역사마스터의 역명 (개명 등으로 이름이 다른 역)
NAME_ALIASES = {
    "자양": "뚝섬유원지", "평택지제": "지제", "운정중앙": "운정", "한국항공대": "화전",
    "용인중앙시장": "운동장.송담대", "서해구청": "서구청",
}

# 지선이 갈라지는 역: (호선, 지선의 첫 역) → 분기역. 없으면 가장 가까운 역을 씁니다.
JUNCTIONS = {
    ("1호선", "청산"): "소요산",
    ("1호선", "가산디지털단지"): "구로",   # 경부선(P코드) 쪽은 구로에서 갈라짐
    ("1호선", "광명"): "금천구청",
    ("1호선", "서동탄"): "병점",
    ("2호선", "용답"): "성수",
    ("2호선", "도림천"): "신도림",
    ("경의선", "신촌"): "가좌",
}

# 본선에서 지선으로 바로 이어 달리는 열차가 있는 지선: (호선, 지선의 첫 역).
# 이 지선은 본선+지선을 한 경로로 묶은 "직통" 경로도 만듭니다(탄 역과 내릴 역이 한 경로에 있어야 하므로).
THROUGH = {
    ("1호선", "가산디지털단지"),  # 소요산…구로…신창
    ("1호선", "서동탄"),          # 소요산…구로…병점…서동탄
    ("1호선", "청산"),            # 인천…소요산…연천
}

# FR_CODE 순서가 실제 운행 순서와 다른 노선의 본선 역 순서
LINE_ORDER = {
    "경의선": "임진강 운천 문산 파주 월롱 금촌 금릉 운정 야당 탄현 일산 풍산 백마 곡산 대곡 능곡 행신 강매 "
             "한국항공대 수색 디지털미디어시티 가좌 홍대입구 서강대 공덕 효창공원앞 용산 이촌 서빙고 한남 옥수 "
             "응봉 왕십리 청량리 회기 중랑 상봉 망우 양원 구리 도농 양정 덕소 도심 팔당 운길산 양수 신원 국수 "
             "아신 오빈 양평 원덕 용문 지평".split(),
    "공항철도": "서울역 공덕 홍대입구 디지털미디어시티 마곡나루 김포공항 계양 검암 청라국제도시 영종 운서 "
               "공항화물청사 인천공항1터미널 인천공항2터미널".split(),
}


def norm_station(name):
    return re.sub(r"\(.*?\)", "", name).replace(" ", "").replace(".", "").replace("·", "").removesuffix("역")


def norm_line(line):
    line = line.strip()
    m = re.match(r"0*(\d+)호선", line)
    return f"{m.group(1)}호선" if m else LINE_ALIASES.get(line, line)


def dist_km(a, b):
    import math
    dy = (a["lat"] - b["lat"]) * 111.0
    dx = (a["lng"] - b["lng"]) * 111.0 * math.cos(math.radians(a["lat"]))
    return math.hypot(dx, dy)


def check_gaps(patterns, limit_km=8.0):
    """이웃한 두 역 사이가 limit_km 보다 먼 경로를 출력합니다(순서가 꼬인 경로 찾기용)."""
    bad = []
    for rid, direction, _, stops in patterns:
        for a, b in zip(stops, stops[1:]):
            d = dist_km(a, b)
            if d > limit_km:
                bad.append(f"  {rid} [{direction}] {a['name']} → {b['name']} {d:.1f}km")
    if bad:
        print(f"역 간격이 {limit_km:g}km 넘는 곳 {len(bad)}개:")
        print("\n".join(bad[:40]) + ("\n  …" if len(bad) > 40 else ""))
    else:
        print(f"역 간격 검사: {limit_km:g}km 넘는 곳 없음")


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
        nm = norm_station(NAME_ALIASES.get(s["STATION_NM"], s["STATION_NM"]))
        c = coords.get((nm, line))
        if c is None:
            # 같은 역명의 다른 호선 좌표라도 씁니다(환승역은 위치가 거의 같음).
            c = next((v for (n, _), v in coords.items() if n == nm), None)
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
        if line in LINE_ORDER:
            pos = {n: i for i, n in enumerate(LINE_ORDER[line])}
            extra = [s["name"] for s in main if s["name"] not in pos]
            if extra:
                print(f"{line}: 순서표에 없는 역 {extra} (끝에 붙임)")
            main.sort(key=lambda s: pos.get(s["name"], len(pos)))
        circular = line == "2호선"
        out_routes.append((rid, "SUBWAY", line, "지하철 · 서울교통공사"))
        if circular:
            out_patterns.append((rid, "내선순환", 1, main))
            out_patterns.append((rid, "외선순환", 1, main[:1] + main[:0:-1]))
        else:
            out_patterns.append((rid, f"{main[-1]['name']} 방면", 0, main))
            out_patterns.append((rid, f"{main[0]['name']} 방면", 0, main[::-1]))
        # 지선: JUNCTIONS 에 적힌 분기역(없으면 가장 가까운 본선 역)에 이어 붙입니다.
        branches = []
        for g in groups.values():
            br = sorted(g, key=lambda s: code_key(s["code"]))
            first = br[0]
            jname = JUNCTIONS.get((line, first["name"]))
            base = next((s for s in sts if s["name"] == jname), None) if jname else None
            if jname and base is None:
                print(f"{line}: 분기역 {jname} 이 데이터에 없어 가까운 역을 씁니다")
            if base is None:
                base = min(main, key=lambda m: dist_km(m, first))
            branches.append((first["name"], base, br))
            path = [base] + br
            out_patterns.append((rid, f"{path[-1]['name']} 방면(지선)", 0, path))
            out_patterns.append((rid, f"{base['name']} 방면(지선)", 0, path[::-1]))

        # 직통: 본선(또는 이미 만든 직통 경로)을 분기역까지 타고 지선으로 이어지는 경로.
        through = {}  # 지선 첫 역 이름 → 본선 끝에서 지선 끝까지의 전체 경로
        pending = [b for b in branches if (line, b[0]) in THROUGH]
        while pending:
            progressed = False
            for b in list(pending):
                name, base, br = b
                parents = [main] + list(through.values())
                parent = next((p for p in parents if base in p), None)
                if parent is None:
                    continue  # 부모 지선의 직통 경로가 아직 없음
                i = parent.index(base)
                # 분기역이 본선 끝이면 본선 전체를 거슬러 올라와 잇습니다(예: 인천…소요산…연천).
                upstream = parent[::-1] if i == 0 else parent[: i + 1]
                through[name] = upstream + br
                pending.remove(b)
                progressed = True
            if not progressed:
                print(f"{line}: 직통 경로를 만들 수 없는 지선 {[b[0] for b in pending]}")
                break
        for path in through.values():
            out_patterns.append((rid, f"{path[-1]['name']} 방면(직통)", 0, path))
            # 돌아오는 방향은 종점이 겹치기 쉬워(소요산) 출발 지선을 함께 적습니다.
            out_patterns.append((rid, f"{path[0]['name']} 방면({path[-1]['name']}발 직통)", 0, path[::-1]))

    # 정류장 순서가 똑같은 경로는 하나만 남깁니다.
    seen, unique = set(), []
    for p in out_patterns:
        k = (p[0], tuple(s["id"] for s in p[3]))
        if k not in seen:
            seen.add(k)
            unique.append(p)
    return out_routes, unique


# ───────────────────────── DB 쓰기 ─────────────────────────

# --require-all 일 때 교통수단별 최소 규모. 이보다 작으면 일부만 받은 데이터로 보고 DB 를 만들지 않습니다.
# (2026-12 기준 지하철 24개 노선·2,014개 경로 정류장, 서울 버스 노선 약 1,300개)
MIN_COUNTS = {
    "BUS": {"routes": 500, "stops": 20000},
    "SUBWAY": {"routes": 20, "stops": 1500},
}


def type_counts(routes, patterns):
    """교통수단(BUS/SUBWAY)별 노선·경로·경로 정류장 수."""
    kind = {r[0]: r[1] for r in routes}
    out = {}
    for r in routes:
        out.setdefault(r[1], {"routes": 0, "patterns": 0, "stops": 0})["routes"] += 1
    for rid, _, _, stops in patterns:
        c = out.setdefault(kind.get(rid, "?"), {"routes": 0, "patterns": 0, "stops": 0})
        c["patterns"] += 1
        c["stops"] += len(stops)
    return out


def check_minimums(routes, patterns):
    """교통수단마다 최소 규모를 넘는지 확인하고, 모자란 항목 설명 목록을 돌려줍니다."""
    counts = type_counts(routes, patterns)
    bad = []
    for kind, mins in MIN_COUNTS.items():
        c = counts.get(kind, {})
        for k, v in mins.items():
            if c.get(k, 0) < v:
                bad.append(f"{kind} {k} {c.get(k, 0)} < {v}")
    return bad


def content_hash(routes, patterns):
    """노선·경로·정류장 내용만으로 만든 해시. 내용이 같으면 새로 배포하지 않는 데 씁니다."""
    h = hashlib.sha256()
    for r in sorted(routes):
        h.update(repr(r).encode())
    for rid, direction, circular, stops in sorted(patterns, key=lambda p: (p[0], p[1], [s["id"] for s in p[3]])):
        h.update(repr((rid, direction, circular)).encode())
        for s in stops:
            h.update(repr((s["id"], s["name"], round(s["lat"], 6), round(s["lng"], 6), s["seq"])).encode())
    return h.hexdigest()


def file_sha256(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def write_db(routes, patterns, sources, manifest=None):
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
    # 버전은 UTC 기준 생성 시각(yyyyMMddHHmm). 앱은 이 숫자가 더 크면 새 데이터로 봅니다.
    version = datetime.now(timezone.utc).strftime("%Y%m%d%H%M")
    chash = content_hash(routes, patterns)
    con.executemany("INSERT INTO meta VALUES (?,?)", [
        ("built_at", date.today().isoformat()),
        ("version", version),
        ("content_hash", chash),
        ("sources", sources),
        ("line2_direction_fixed", "1"),
    ])
    con.commit()
    con.execute("VACUUM")
    con.close()
    os.replace(tmp, OUT)
    size = os.path.getsize(OUT) / 1024 / 1024
    print(f"\n완료: 노선 {len(routes)}개, 경로 {len(patterns)}개, 정류장 {n_stops}개 → {OUT} ({size:.1f} MB)")
    if manifest:
        os.makedirs(os.path.dirname(os.path.abspath(manifest)), exist_ok=True)
        info = {
            "version": int(version),
            "built_at": date.today().isoformat(),
            "schema_version": db["version"],
            "schema_hash": db["identityHash"],
            "content_hash": chash,
            "sha256": file_sha256(OUT),
            "size": os.path.getsize(OUT),
            "routes": len(routes),
            "patterns": len(patterns),
            "stops": n_stops,
            "by_type": type_counts(routes, patterns),
        }
        with open(manifest, "w", encoding="utf-8") as f:
            json.dump(info, f, ensure_ascii=False, indent=2)
        print(f"버전 정보: {manifest} (version {version})")


def main():
    props = read_local_properties()
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data-go-kr-key", default=os.environ.get("DATA_GO_KR_KEY") or props.get("DATA_GO_KR_KEY"))
    ap.add_argument("--seoul-key", default=os.environ.get("SEOUL_DATA_KEY") or props.get("SEOUL_DATA_KEY"))
    ap.add_argument("--skip-bus", action="store_true")
    ap.add_argument("--skip-subway", action="store_true")
    ap.add_argument("--subway-coords", help="역명,호선,위도,경도 열이 있는 CSV (역사마스터 API 대신)")
    ap.add_argument("--max-calls", type=int, default=950, help="이번 실행에서 보낼 최대 API 호출 수")
    ap.add_argument("--refresh-days", type=float, default=20, help="이보다 오래된 캐시 응답은 다시 받음")
    ap.add_argument("--cache-only", action="store_true", help="로컬 테스트용. 저장된 응답만 사용하고 정류장 캐시가 없는 버스는 제외")
    ap.add_argument("--cache-dir", help="API 응답 캐시 폴더 (기본 tools/.cache)")
    ap.add_argument("--out", help="만들 DB 경로 (기본 app/src/main/assets/databases/transit.db)")
    ap.add_argument("--manifest", help="버전 정보 JSON 을 쓸 경로")
    ap.add_argument("--smoke", action="store_true", help="API 마다 한 번만 호출해 접속·키를 확인")
    ap.add_argument("--require-all", action="store_true",
                    help="버스와 지하철을 모두 받지 못하면 DB 를 만들지 않고 실패 (배포용)")
    a = ap.parse_args()

    global CACHE, OUT, REFRESH_SECONDS
    if a.cache_dir:
        CACHE = os.path.abspath(a.cache_dir)
    if a.out:
        OUT = os.path.abspath(a.out)
    REFRESH_SECONDS = a.refresh_days * 86400
    if a.cache_only and (a.smoke or a.require_all or a.manifest):
        ap.error("--cache-only 는 접속 점검이나 배포용 옵션과 함께 사용할 수 없습니다.")
    if a.smoke:
        sys.exit(smoke(a.data_go_kr_key, a.seoul_key))

    if a.require_all and (a.skip_bus or a.skip_subway):
        sys.exit("--require-all 은 --skip-bus, --skip-subway 와 함께 쓸 수 없습니다.")
    if a.require_all and not (a.data_go_kr_key and a.seoul_key):
        sys.exit("--require-all: DATA_GO_KR_KEY 와 SEOUL_DATA_KEY 가 모두 있어야 합니다.")

    calls = {"left": a.max_calls, "cache_only": a.cache_only, "missing": 0}
    routes, patterns, sources = [], [], []
    try:
        if not a.skip_bus:
            if not a.data_go_kr_key and not a.cache_only:
                sys.exit("DATA_GO_KR_KEY 가 없습니다. local.properties 에 넣거나 --skip-bus 를 쓰세요.")
            r, p = collect_bus(a.data_go_kr_key or "", calls)
            routes += r; patterns += p
            sources.append("서울특별시_노선정보조회(공공데이터포털)")
        if not a.skip_subway:
            if not a.seoul_key and not a.cache_only:
                print("SEOUL_DATA_KEY 가 없어 지하철은 건너뜁니다.")
            else:
                r, p = collect_subway(a.seoul_key, calls, a.subway_coords)
                routes += r; patterns += p
                sources.append("서울교통공사 노선별 지하철역 정보, 서울시 역사마스터 정보(열린데이터광장)")
    except QuotaExceeded:
        sys.exit(2)
    if a.cache_only:
        print(f"로컬 캐시 사용 · 정류장 정보가 없어 제외한 버스 {calls['missing']}개")
        if not a.skip_bus and not any(r[1] == "BUS" for r in routes):
            sys.exit("사용할 수 있는 버스 캐시가 없습니다.")
    if not routes:
        sys.exit("받은 노선이 없습니다.")
    if a.require_all:
        bad = check_minimums(routes, patterns)
        if bad:
            sys.exit("--require-all: 받은 데이터가 최소 규모보다 작아 DB 를 만들지 않습니다.\n  " + "\n  ".join(bad))
    check_gaps(patterns)
    write_db(routes, patterns, "; ".join(sources), a.manifest)


def smoke(bus_key, seoul_key):
    """캐시 없이 API 마다 한 번씩 호출합니다. 해외 서버(GitHub Actions 등)에서 접속되는지 확인용."""
    tests = []
    if bus_key:
        k = bus_key if "%" in bus_key else urllib.parse.quote(bus_key, safe="")
        tests.append(("버스 노선목록", f"{BUS_BASE}/getBusRouteList?serviceKey={k}&strSrch=146&resultType=json"))
    if seoul_key:
        tests.append(("지하철역 목록", f"{SEOUL_BASE}/{seoul_key}/json/SearchSTNBySubwayLineInfo/1/2/"))
        tests.append(("역사마스터", f"{SEOUL_BASE}/{seoul_key}/json/subwayStationMaster/1/2/"))
    failed = 0
    for name, url in tests:
        try:
            with urllib.request.urlopen(url, timeout=20) as r:
                text = r.read().decode("utf-8", "replace")
            data = json.loads(text)
            ok = _cacheable(data) and "RESULT" not in data
            print(f"{'OK ' if ok else 'ERR'} {name}: {text[:160] if not ok else '정상 응답'}")
            failed += 0 if ok else 1
        except Exception as e:
            print(f"ERR {name}: {type(e).__name__}: {e}")
            failed += 1
    if not tests:
        print("키가 없습니다.")
        return 1
    return 1 if failed else 0


if __name__ == "__main__":
    main()
