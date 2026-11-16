import unittest
from datetime import date, timedelta
from studyapp.engine import Prefs, Window, Busy, Fixed, TaskIn, plan, DAY

MON = date(2026, 11, 16)                       # a Monday
WEEKDAYS = [Window(d, 16 * 60, 20 * 60) for d in range(5)]
ALLWEEK = [Window(d, 16 * 60, 20 * 60) for d in range(7)]


def study(res): return [b for b in res.blocks if b.kind == "study"]
def per_day(res):
    out = {}
    for b in study(res): out[b.day] = out.get(b.day, 0) + b.end - b.start
    return out
def total(res, tid=None): return sum(b.end - b.start for b in study(res) if tid in (None, b.task_id))


class EngineTests(unittest.TestCase):
    def test_distributes_within_availability(self):
        r = plan([TaskIn(1, 600, MON + timedelta(6))], WEEKDAYS, today=MON)
        self.assertEqual(r.shortages, [])
        self.assertEqual(total(r), 600)
        for b in study(r):
            self.assertLess(b.day.weekday(), 5)
            self.assertGreaterEqual(b.start, 16 * 60); self.assertLessEqual(b.end, 20 * 60)

    def test_no_overlap_with_events_or_each_other(self):
        busy = [Busy(MON, 17 * 60, 18 * 60), Busy(MON + timedelta(1), 16 * 60, 17 * 60)]
        tasks = [TaskIn(1, 300, MON + timedelta(4), importance=4), TaskIn(2, 250, MON + timedelta(5)), TaskIn(3, 100, MON + timedelta(2))]
        r = plan(tasks, WEEKDAYS, busy=busy, today=MON)
        bl = sorted(r.blocks, key=lambda b: (b.day, b.start))
        for a, b in zip(bl, bl[1:]):
            if a.day == b.day: self.assertLessEqual(a.end, b.start)
        for b in bl:
            for e in busy:
                if b.day == e.day: self.assertTrue(b.end <= e.start or b.start >= e.end)

    def test_breaks_between_sessions_and_none_trailing(self):
        r = plan([TaskIn(1, 150, MON)], WEEKDAYS, today=MON)
        self.assertEqual([b.kind for b in r.blocks], ["study", "break", "study", "break", "study"])
        self.assertEqual(r.blocks[1].end - r.blocks[1].start, 10)

    def test_daily_cap_respected(self):
        r = plan([TaskIn(1, 300, MON + timedelta(5))], ALLWEEK, Prefs(max_daily_min=100), today=MON)
        self.assertTrue(all(v <= 100 for v in per_day(r).values()))

    def test_deadlines_respected(self):
        tasks = [TaskIn(1, 200, MON + timedelta(1)), TaskIn(2, 300, MON + timedelta(3)), TaskIn(3, 100, MON + timedelta(6))]
        r = plan(tasks, ALLWEEK, today=MON)
        dl = {t.id: t.deadline for t in tasks}
        for b in study(r): self.assertLessEqual(b.day, dl[b.task_id])
        self.assertEqual(r.shortages, [])

    def test_important_task_wins_when_time_is_short(self):
        tasks = [TaskIn(1, 200, MON, importance=1), TaskIn(2, 400, MON + timedelta(1), importance=5)]
        r = plan(tasks, WEEKDAYS, today=MON)
        self.assertEqual(r.strategy, "importance")
        self.assertEqual([s.task_id for s in r.shortages], [1])
        self.assertEqual(total(r, 2), 400)

    def test_shortage_has_verified_suggestions(self):
        t = TaskIn(1, 1000, MON + timedelta(2))
        r = plan([t], WEEKDAYS, today=MON)
        self.assertEqual(len(r.shortages), 1)
        self.assertGreater(r.shortages[0].missing, 0)
        kinds = {s["type"] for s in r.suggestions}
        self.assertIn("extend_deadline", kinds)
        s = next(s for s in r.suggestions if s["type"] == "extend_deadline")
        r2 = plan([TaskIn(1, 1000, MON + timedelta(2 + s["days"]))], WEEKDAYS, today=MON)
        self.assertEqual(r2.shortages, [])
        ea = next((s for s in r.suggestions if s["type"] == "extend_availability"), None)
        if ea:
            from studyapp.engine import _widen
            r3 = plan([t], _widen(WEEKDAYS, ea["minutes_per_day"], Prefs()), today=MON)
            self.assertEqual(r3.shortages, [])

    def test_preferred_window_used_first(self):
        ws = [Window(0, 8 * 60, 10 * 60), Window(0, 16 * 60, 18 * 60, True)]
        r = plan([TaskIn(1, 50, MON)], ws, today=MON)
        self.assertEqual(study(r)[0].start, 16 * 60)

    def test_never_schedules_in_the_past(self):
        r = plan([TaskIn(1, 100, MON + timedelta(1))], WEEKDAYS, today=MON, now_min=17 * 60 + 5)
        first = [b for b in study(r) if b.day == MON]
        self.assertTrue(all(b.start >= 17 * 60 + 5 for b in first))

    def test_recalculates_when_availability_changes(self):
        t = [TaskIn(1, 800, MON + timedelta(4))]
        full = plan(t, WEEKDAYS, today=MON)
        less = plan(t, [Window(d, 16 * 60, 17 * 60) for d in range(5)], today=MON)
        self.assertEqual(full.shortages, [])
        self.assertTrue(less.shortages)
        self.assertNotEqual([(b.day, b.start) for b in full.blocks], [(b.day, b.start) for b in less.blocks])

    def test_comfortable_load_is_spread_not_crammed(self):
        r = plan([TaskIn(1, 600, MON + timedelta(9))], ALLWEEK, today=MON)
        self.assertEqual(r.mode, "spread")
        self.assertGreaterEqual(len(per_day(r)), 5)
        self.assertLessEqual(max(per_day(r).values()), 150)

    def test_exam_cutoff_time_and_day_before(self):
        wed = MON + timedelta(2)
        r = plan([TaskIn(1, 480, wed, cutoff=18 * 60)], WEEKDAYS, today=MON)
        self.assertTrue(all(b.end <= 18 * 60 for b in r.blocks if b.day == wed))
        self.assertEqual(r.shortages, [])
        r0 = plan([TaskIn(1, 200, wed, cutoff=0)], WEEKDAYS, today=MON)
        self.assertTrue(all(b.day < wed for b in r0.blocks))

    def test_empty_inputs(self):
        self.assertEqual(plan([], []).blocks, [])
        r = plan([TaskIn(1, 60, MON + timedelta(3))], [], today=MON)
        self.assertEqual(len(r.shortages), 1)
        self.assertIn({"type": "no_availability"}, r.warnings)
        self.assertIn({"type": "add_availability"}, r.suggestions)

    def test_variety_no_three_in_a_row(self):
        r = plan([TaskIn(1, 150, MON, importance=3), TaskIn(2, 150, MON, importance=3)], [Window(0, 8 * 60, 20 * 60)], today=MON)
        self.assertEqual(r.mode, "spread")
        ids = [b.task_id for b in study(r)]
        for i in range(len(ids) - 2):
            self.assertFalse(ids[i] == ids[i + 1] == ids[i + 2])

    def test_overdue_task_is_scheduled_today_with_warning(self):
        r = plan([TaskIn(1, 100, MON - timedelta(2))], WEEKDAYS, today=MON)
        self.assertIn({"type": "overdue", "task_id": 1}, r.warnings)
        self.assertTrue(all(b.day == MON for b in study(r)))

    def test_done_sessions_count_toward_daily_cap(self):
        fixed = [Fixed(MON, 9 * 60, 9 * 60 + 100)]
        r = plan([TaskIn(1, 300, MON)], WEEKDAYS, Prefs(max_daily_min=150), fixed=fixed, today=MON)
        self.assertLessEqual(total(r), 50)

    def test_sleep_hours_respected(self):
        r = plan([TaskIn(1, 200, MON + timedelta(2))], [Window(0, 22 * 60, DAY), Window(1, 22 * 60, DAY), Window(2, 22 * 60, DAY)], today=MON)
        self.assertTrue(all(b.end <= 23 * 60 for b in r.blocks))

    def test_buffer_days_finish_earlier(self):
        wed = MON + timedelta(3)
        r = plan([TaskIn(1, 200, wed)], WEEKDAYS, Prefs(buffer_days=1), today=MON)
        self.assertTrue(all(b.day <= wed - timedelta(1) for b in r.blocks))

    def test_pure_and_deterministic(self):
        t = [TaskIn(1, 500, MON + timedelta(4)), TaskIn(2, 300, MON + timedelta(6), importance=5)]
        a, b = plan(t, WEEKDAYS, today=MON), plan(t, WEEKDAYS, today=MON)
        self.assertEqual(a.blocks, b.blocks)


if __name__ == "__main__":
    unittest.main()
