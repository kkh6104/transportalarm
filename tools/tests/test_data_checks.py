"""배포 전 검사 테스트:  python -m unittest discover -s tools/tests"""
import json
import os
import tempfile
from pathlib import Path
from unittest.mock import patch
import sys
import unittest

sys.path.insert(0, os.path.join(os.path.dirname(__file__), ".."))
import build_transit_db as b  # noqa: E402
import compare_manifest as cm  # noqa: E402


class CacheOnlyTest(unittest.TestCase):
    def test_offline_cache_ignores_age_and_skips_missing_stations(self):
        with tempfile.TemporaryDirectory() as directory, patch.object(b, "CACHE", directory):
            calls = {"cache_only": True, "missing": 0, "left": 0}
            key = "stations:123"
            path = Path(directory) / (b.hashlib.sha1(key.encode()).hexdigest() + ".json")
            path.write_text('{"msgBody": {"itemList": [1]}}', encoding="utf-8")
            os.utime(path, (1, 1))
            self.assertEqual([1], b.bus_items(b.fetch_json("", key, calls), "cached"))
            self.assertEqual([], b.bus_items(b.fetch_json("", "stations:456", calls), "missing"))
            self.assertEqual(1, calls["missing"])
            with self.assertRaises(SystemExit):
                b.fetch_json("", "routelist:1", calls)

    def test_offline_data_cannot_be_published(self):
        for flag in (["--require-all"], ["--manifest", "release.json"]):
            with patch.object(sys, "argv", ["build", "--cache-only"] + flag), patch("sys.stderr"):
                with self.assertRaises(SystemExit) as error:
                    b.main()
                self.assertEqual(2, error.exception.code)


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


class DirectionTest(unittest.TestCase):
    def test_line2_station_order(self):
        names = ["시청", "을지로입구", "을지로3가", "충정로"]
        stations = [dict(STATION_CD=c, FR_CODE=c, STATION_NM=n, LINE_NUM="2호선")
                    for c, n in zip(["201", "202", "203", "243"], names)]
        coords = [dict(BLDN_NM=n, ROUTE="2호선", LAT=37.5, LOT=127) for n in names]
        with patch.object(b, "seoul_rows", side_effect=[stations, coords]):
            _, patterns = b.collect_subway("fixture", {})
        next_stop = {direction: stops[1]["name"] for _, direction, _, stops in patterns}
        self.assertEqual(next_stop, {"내선순환": "을지로입구", "외선순환": "충정로"})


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

    def test_legacy_db_recovers_per_type_drop_and_rejects_bad_hash(self):
        with tempfile.TemporaryDirectory() as directory:
            db = Path(directory) / "transit.db"
            manifest = db.with_name("transit-data.json")
            new = db.with_name("new.json")
            with patch.object(b, "OUT", str(db)):
                b.write_db(*dataset(10, 100, 5, 5), "fixture", str(manifest))
            old = json.loads(manifest.read_text(encoding="utf8"))
            old.pop("by_type")
            manifest.write_text(json.dumps(old), encoding="utf8")
            new.write_text(json.dumps(self.manifest(10, 100, 4, 5)), encoding="utf8")
            self.assertEqual(cm.main(["compare", manifest, new]), 1)
            with self.assertRaises(ValueError):
                cm.legacy_counts(dict(old, sha256="bad"), db)

    def test_total_drop_without_by_type(self):
        self.assertTrue(cm.problems({"routes": 100}, {"routes": 80}))
        self.assertFalse(cm.problems({"routes": 100}, {"routes": 95}))


if __name__ == "__main__":
    unittest.main()
