"""배포 전 검사 테스트:  python -m unittest discover -s tools/tests"""
import os
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import build_transit_db as b  # noqa: E402
import compare_manifest as cm  # noqa: E402


def stops(n):
    return [{"id": str(i), "name": f"s{i}", "lat": 37.5, "lng": 127.0, "seq": i} for i in range(n)]


def dataset(bus_routes, bus_stops_each, sub_routes, sub_stops_each):
    routes, patterns = [], []
    for i in range(bus_routes):
        routes.append((f"B{i}", "BUS", str(i), ""))
        patterns.append((f"B{i}", "a", 0, stops(bus_stops_each)))
    for i in range(sub_routes):
        routes.append((f"S{i}", "SUBWAY", f"{i}호선", ""))
        patterns.append((f"S{i}", "a", 0, stops(sub_stops_each)))
    return routes, patterns


class MinimumTest(unittest.TestCase):
    def test_full_data_passes(self):
        self.assertEqual(b.check_minimums(*dataset(1000, 50, 24, 90)), [])

    def test_subway_with_one_station_fails(self):
        bad = b.check_minimums(*dataset(1000, 50, 1, 1))
        self.assertTrue(any(x.startswith("SUBWAY routes") for x in bad))
        self.assertTrue(any(x.startswith("SUBWAY stops") for x in bad))

    def test_missing_bus_fails(self):
        bad = b.check_minimums(*dataset(0, 0, 24, 90))
        self.assertTrue(any(x.startswith("BUS") for x in bad))


class CompareTest(unittest.TestCase):
    def manifest(self, *args):
        r, p = dataset(*args)
        c = b.type_counts(r, p)
        return {"routes": len(r), "patterns": len(p), "stops": sum(len(x[3]) for x in p), "by_type": c}

    def test_same_size_passes(self):
        m = self.manifest(1000, 50, 24, 90)
        self.assertEqual(cm.problems(m, m), [])

    def test_one_mode_dropping_is_caught_even_if_total_is_fine(self):
        old = self.manifest(1000, 100, 24, 90)
        new = self.manifest(1000, 100, 12, 90)  # 지하철만 절반, 전체로는 2% 미만 감소
        bad = cm.problems(old, new)
        self.assertTrue(any(x.startswith("SUBWAY routes") for x in bad), bad)
        self.assertFalse(any(not x.startswith("SUBWAY") for x in bad), bad)

    def test_total_drop_without_by_type(self):
        self.assertTrue(cm.problems({"routes": 100}, {"routes": 80}))
        self.assertFalse(cm.problems({"routes": 100}, {"routes": 95}))


if __name__ == "__main__":
    unittest.main()
