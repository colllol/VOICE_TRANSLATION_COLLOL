"""Test module định tuyến âm thanh per-app (Mục 5 rev 9).

Không đụng COM thật: dùng factory giả. Trường hợp máy không có COM và
registry endpoint được kiểm bằng cách chạy trực tiếp module.

Chạy: .venv-windows/Scripts/python.exe -B -m unittest scripts.tests.test_app_audio_routing -v
"""
import sys
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "packaging" / "windows-inno"))

import app_audio_routing as r  # noqa: E402


class FakeFactory:
    def __init__(self, initial=None):
        self.store = dict(initial or {})
        self.calls = []

    def set_app_default_endpoint(self, pid, flow, role, endpoint_id):
        self.calls.append(("set", pid, flow, role, endpoint_id))
        self.store[(pid, flow, role)] = endpoint_id

    def get_app_default_endpoint(self, pid, flow, role):
        self.calls.append(("get", pid, flow, role))
        return self.store.get((pid, flow, role), "")

    def clear_app_default_endpoint(self, pid, flow, role):
        self.calls.append(("clear", pid, flow, role))
        self.store.pop((pid, flow, role), None)


class RoutingTest(unittest.TestCase):
    def test_snapshot_reads_both_flows_and_all_roles(self):
        initial = {(99, flow, role): f"EP-{flow}-{role}" for flow in (0, 1) for role in (0, 1, 2)}
        fake = FakeFactory(initial)
        snap = r.snapshot(99, factory=fake)
        self.assertEqual(len(snap), 6)
        self.assertEqual(snap[(0, 2)], "EP-0-2")

    def test_force_sets_render_and_capture_for_all_roles(self):
        fake = FakeFactory()
        r.force(99, "OUT-EP", "IN-EP", factory=fake)
        sets = [c for c in fake.calls if c[0] == "set"]
        self.assertEqual(len(sets), 6)
        self.assertEqual(fake.store[(99, 0, 1)], "OUT-EP")
        self.assertEqual(fake.store[(99, 1, 2)], "IN-EP")

    def test_restore_prefers_snapshot_then_system_default(self):
        fake = FakeFactory()
        snap = {(0, 0): "PREV-OUT"}
        defaults = {(0, 0): "SYS-OUT", (1, 0): "SYS-IN"}
        r.restore(99, snap, factory=fake, system_defaults=defaults)
        self.assertEqual(fake.store[(99, 0, 0)], "PREV-OUT")
        self.assertEqual(fake.store[(99, 1, 0)], "SYS-IN")

    def test_restore_clears_when_no_snapshot_or_default(self):
        fake = FakeFactory({(99, 0, 0): "X"})
        r.restore(99, {(0, 0): ""}, factory=fake)
        self.assertNotIn((99, 0, 0), fake.store)

    def test_unavailable_factory_raises_routing_unavailable(self):
        class BadFactory(FakeFactory):
            def set_app_default_endpoint(self, *a):
                raise r.RoutingUnavailable("REGDB_E_CLASSNOTREG")

        with self.assertRaises(r.RoutingUnavailable):
            r.force(1, "OUT", "IN", factory=BadFactory())

    def test_snapshot_tolerates_read_failure(self):
        class ReadBad(FakeFactory):
            def get_app_default_endpoint(self, *a):
                raise r.RoutingUnavailable("no read")

        snap = r.snapshot(7, factory=ReadBad())
        self.assertEqual(snap, {(0, 0): "", (0, 1): "", (0, 2): "", (1, 0): "", (1, 1): "", (1, 2): ""})


if __name__ == "__main__":
    unittest.main()
