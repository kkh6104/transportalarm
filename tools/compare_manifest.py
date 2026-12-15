"""새로 만든 노선 데이터가 지난 배포보다 크게 줄었는지 확인합니다.

  python tools/compare_manifest.py 지난번.json 새것.json

줄어든 항목이 있으면 이유를 출력하고 종료 코드 1 로 끝납니다.
교통수단별 수(by_type)가 양쪽에 다 있으면 교통수단마다 따로 비교하고, 전체 합계도 비교합니다.
"""
import json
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


def main(argv):
    with open(argv[1], encoding="utf-8") as f:
        old = json.load(f)
    with open(argv[2], encoding="utf-8") as f:
        new = json.load(f)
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
