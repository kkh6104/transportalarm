"""새로 만든 노선 데이터가 지난 배포보다 크게 줄었는지 확인합니다.

  python tools/compare_manifest.py 지난번.json 새것.json

줄어든 항목이 있으면 이유를 출력하고 종료 코드 1 로 끝납니다.
교통수단별 수(by_type)가 양쪽에 다 있으면 교통수단마다 따로 비교하고, 전체 합계도 비교합니다.
"""
import hashlib
import json
import sqlite3
from pathlib import Path
import sys

KEYS = ("routes", "patterns", "stops")
MAX_DROP = 0.10


def problems(old, new, max_drop=MAX_DROP):
    bad = []

    def cmp(label, o, n):
        for k in KEYS:
            ov, nv = (o or {}).get(k) or 0, (n or {}).get(k) or 0
            if ov and nv < ov * (1 - max_drop):
                bad.append(f"{label}{k}: {ov} → {nv}")

    cmp("", old, new)
    old_t, new_t = old.get("by_type"), new.get("by_type")
    if old_t:
        for kind, o in old_t.items():
            cmp(f"{kind} ", o, (new_t or {}).get(kind))
    return bad


def legacy_counts(manifest, db_path):
    """교통수단별 집계가 없는 구버전은 같은 릴리스의 DB에서 복원합니다."""
    path = Path(db_path).resolve()
    with path.open("rb") as stream:
        digest = hashlib.sha256()
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    if digest.hexdigest() != manifest["sha256"]:
        raise ValueError("지난 배포의 DB 해시가 일치하지 않습니다.")
    db = sqlite3.connect(path.as_uri() + "?mode=ro", uri=True)
    try:
        rows = db.execute("""
            SELECT r.type, COUNT(DISTINCT r.id), COUNT(DISTINCT p.id), COUNT(s.seq)
            FROM route r LEFT JOIN pattern p ON p.route_id = r.id
            LEFT JOIN pattern_stop s ON s.pattern_id = p.id GROUP BY r.type
        """)
        result = {kind: dict(zip(KEYS, counts)) for kind, *counts in rows}
    finally:
        db.close()
    if any(sum(c[k] for c in result.values()) != manifest[k] for k in KEYS):
        raise ValueError("지난 배포의 DB와 집계가 다릅니다.")
    return result


def main(argv):
    with open(argv[1], encoding="utf-8") as f:
        old = json.load(f)
    with open(argv[2], encoding="utf-8") as f:
        new = json.load(f)
    if not old.get("by_type"):
        old["by_type"] = legacy_counts(old, Path(argv[1]).with_name("transit.db"))
    for kind in ("BUS", "SUBWAY"):
        if any(old["by_type"].get(kind, {}).get(k, 0) <= 0 for k in KEYS):
            raise ValueError(f"지난 배포의 {kind} 집계가 불완전합니다.")
    for k in KEYS:
        print(f"- {k}: {old.get(k)} → {new.get(k)}")
    for kind, c in (new.get("by_type") or {}).items():
        o = (old.get("by_type") or {}).get(kind, {})
        print(f"- {kind}: " + ", ".join(f"{k} {o.get(k)} → {c.get(k)}" for k in KEYS))
    bad = problems(old, new)
    if bad:
        print(f"**지난번보다 {int(MAX_DROP * 100)}% 넘게 줄어 올리지 않았습니다:** " + "; ".join(bad))
        print("원인을 확인한 뒤 allow_shrink 를 켜고 다시 실행하세요.")
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
