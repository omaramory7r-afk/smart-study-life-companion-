import io, json, os, tempfile, unittest
from datetime import datetime, timedelta, timezone
from studyapp.api import make_app

STATIC = os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "static")


class Clock:
    def __init__(self): self.t = datetime(2026, 11, 16, 8, 0, tzinfo=timezone.utc)   # Monday 08:00 UTC
    def __call__(self): return self.t
    def advance(self, **kw): self.t += timedelta(**kw)


class Client:
    def __init__(self, app, ip="10.0.0.1"): self.app, self.token, self.ip = app, None, ip

    def call(self, method, path, body=None, raw=None, token="self", headers=None, ctype="application/json"):
        data = raw if raw is not None else (json.dumps(body).encode() if body is not None else b"")
        env = {"REQUEST_METHOD": method, "PATH_INFO": path.split("?")[0], "QUERY_STRING": path.split("?")[1] if "?" in path else "",
               "CONTENT_LENGTH": str(len(data)), "CONTENT_TYPE": ctype, "wsgi.input": io.BytesIO(data), "REMOTE_ADDR": self.ip}
        tk = self.token if token == "self" else token
        if tk: env["HTTP_AUTHORIZATION"] = "Bearer " + tk
        env.update(headers or {})
        out = {}
        def sr(st, h): out["s"] = int(st.split()[0]); out["h"] = dict(h)
        body_b = b"".join(self.app(env, sr))
        ct = out["h"].get("Content-Type", "")
        self.headers = out["h"]
        return out["s"], (json.loads(body_b) if body_b and "json" in ct else body_b)

    def get(self, p, **k): return self.call("GET", p, **k)
    def post(self, p, b=None, **k): return self.call("POST", p, b, **k)
    def patch(self, p, b=None, **k): return self.call("PATCH", p, b, **k)
    def put(self, p, b=None, **k): return self.call("PUT", p, b, **k)
    def delete(self, p, b=None, **k): return self.call("DELETE", p, b, **k)


class Base(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.clock = Clock()
        self.app = make_app(os.path.join(self.tmp.name, "t.db"), self.clock, ["https://ok.example"], STATIC)

    def tearDown(self): self.tmp.cleanup()

    def user(self, email="a@example.com", tz="UTC", ip="10.0.0.1", pw="password123"):
        c = Client(self.app, ip)
        s, r = c.post("/api/auth/register", {"email": email, "password": pw, "tz": tz}, token=None)
        self.assertEqual(s, 201, r)
        c.token = r["token"]
        return c

    def weekday_hours(self, c, days=range(5), start="16:00", end="20:00", **extra):
        for d in days:
            s, r = c.post("/api/availability?regen=0", {"weekday": d, "start": start, "end": end, **extra})
            self.assertEqual(s, 201, r)

    def sessions(self, c, view="week", date="2026-11-16"):
        s, r = c.get(f"/api/schedule?view={view}&date={date}")
        self.assertEqual(s, 200, r)
        return r["sessions"]

    def planned_min(self, c, **kw):
        return sum(int(x["end"][:2]) * 60 + int(x["end"][3:]) - int(x["start"][:2]) * 60 - int(x["start"][3:])
                   for x in self.sessions(c, **kw) if x["kind"] == "study" and x["status"] == "planned")


class AuthTests(Base):
    def test_register_login_logout(self):
        c = self.user()
        s, me = c.get("/api/me"); self.assertEqual((s, me["email"]), (200, "a@example.com"))
        old = c.token
        self.assertEqual(c.post("/api/auth/logout")[0], 204)
        self.assertEqual(c.get("/api/me", token=old)[0], 401)
        s, r = c.post("/api/auth/login", {"email": "A@Example.com", "password": "password123"}, token=None)
        self.assertEqual(s, 200); c.token = r["token"]
        self.assertEqual(c.get("/api/me")[0], 200)

    def test_registration_validation(self):
        c = Client(self.app)
        for body in ({"email": "bad", "password": "password123"}, {"email": "x@y.com", "password": "short"},
                     {"email": "x@y.com", "password": "password123", "tz": "Mars/Base"}):
            self.assertEqual(c.post("/api/auth/register", body, token=None)[0], 422, body)
        self.user("dup@example.com")
        self.assertEqual(c.post("/api/auth/register", {"email": "dup@example.com", "password": "password123"}, token=None)[0], 409)

    def test_login_rate_limit_and_recovery_after_window(self):
        self.user("rl@example.com")
        c = Client(self.app, "9.9.9.9")
        for _ in range(5):
            self.assertEqual(c.post("/api/auth/login", {"email": "rl@example.com", "password": "wrong-password"}, token=None)[0], 401)
        self.assertEqual(c.post("/api/auth/login", {"email": "rl@example.com", "password": "password123"}, token=None)[0], 429)
        self.clock.advance(seconds=901)
        self.assertEqual(c.post("/api/auth/login", {"email": "rl@example.com", "password": "password123"}, token=None)[0], 200)

    def test_unknown_user_and_wrong_password_look_identical(self):
        self.user("known@example.com"); c = Client(self.app)
        a = c.post("/api/auth/login", {"email": "known@example.com", "password": "nope-nope-1"}, token=None)
        b = c.post("/api/auth/login", {"email": "ghost@example.com", "password": "nope-nope-1"}, token=None)
        self.assertEqual(a, b)

    def test_auth_required_and_token_expiry(self):
        c = Client(self.app)
        self.assertEqual(c.get("/api/tasks", token=None)[0], 401)
        self.assertEqual(c.get("/api/tasks", token="garbage")[0], 401)
        u = self.user("exp@example.com")
        self.clock.advance(days=15)
        self.assertEqual(u.get("/api/me")[0], 401)

    def test_password_reset_flow(self):
        u = self.user("pr@example.com"); c = Client(self.app)
        self.assertEqual(c.post("/api/auth/forgot", {"email": "ghost@example.com"}, token=None)[0], 202)   # no enumeration
        self.assertEqual(c.post("/api/auth/forgot", {"email": "pr@example.com"}, token=None)[0], 202)
        with self.app.db.conn() as db:
            body = db.execute("SELECT body FROM outbox").fetchone()["body"]
        tok = body.split(": ")[1]
        self.assertEqual(c.post("/api/auth/reset", {"token": "wrong", "password": "newpassword1"}, token=None)[0], 400)
        self.assertEqual(c.post("/api/auth/reset", {"token": tok, "password": "newpassword1"}, token=None)[0], 204)
        self.assertEqual(u.get("/api/me")[0], 401)                                   # old sessions revoked
        self.assertEqual(c.post("/api/auth/reset", {"token": tok, "password": "another-pass1"}, token=None)[0], 400)  # single use
        self.assertEqual(c.post("/api/auth/login", {"email": "pr@example.com", "password": "newpassword1"}, token=None)[0], 200)

    def test_account_export_and_deletion(self):
        c = self.user("del@example.com"); self.user("keep@example.com", ip="10.0.0.2")
        c.post("/api/subjects", {"name": "Math"})
        s, ex = c.get("/api/account/export")
        self.assertEqual((s, [x["name"] for x in ex["subjects"]]), (200, ["Math"]))
        self.assertNotIn("pw", ex["user"])
        self.assertEqual(c.delete("/api/account", {"password": "wrong-password"})[0], 403)
        self.assertEqual(c.delete("/api/account", {"password": "password123"})[0], 204)
        self.assertEqual(c.post("/api/auth/login", {"email": "del@example.com", "password": "password123"}, token=None)[0], 401)
        with self.app.db.conn() as db:
            self.assertEqual(db.execute("SELECT COUNT(*) FROM subjects").fetchone()[0], 0)
            self.assertEqual(db.execute("SELECT COUNT(*) FROM users").fetchone()[0], 1)


class IsolationTests(Base):
    def test_users_cannot_see_or_touch_each_others_data(self):
        a, b = self.user("a@example.com", ip="1.1.1.1"), self.user("b@example.com", ip="2.2.2.2")
        self.weekday_hours(a)
        sid = a.post("/api/subjects", {"name": "Secret"})[1]["id"]
        tid = a.post("/api/tasks", {"title": "A-task", "estimated_min": 120, "deadline": "2026-11-20", "subject_id": sid})[1]["id"]
        ev = a.post("/api/events", {"title": "A-event", "day": "2026-11-17", "start": "10:00", "end": "11:00"})[1]["id"]
        ex = a.post("/api/exams", {"title": "A-exam", "day": "2026-11-25"})[1]["id"]
        a_sessions = [x for x in self.sessions(a) if x["kind"] == "study"]
        self.assertTrue(a_sessions)
        for coll in ("subjects", "tasks", "availability", "events", "exams"):
            self.assertEqual(b.get(f"/api/{coll}")[1], [], coll)
        for path in (f"/api/subjects/{sid}", f"/api/tasks/{tid}", f"/api/events/{ev}"):
            self.assertEqual(b.get(path)[0], 404); self.assertEqual(b.patch(path, {})[0], 404); self.assertEqual(b.delete(path)[0], 404)
        self.assertEqual(b.patch(f"/api/exams/{ex}", {"title": "x"})[0], 404)
        self.assertEqual(b.delete(f"/api/exams/{ex}")[0], 404)
        sess = a_sessions[0]["id"]
        self.assertEqual(b.post(f"/api/sessions/{sess}/done")[0], 404)
        self.assertEqual(b.post(f"/api/sessions/{sess}/miss")[0], 404)
        self.assertEqual(b.patch(f"/api/sessions/{sess}", {"day": "2026-11-18", "start": "10:00"})[0], 404)
        self.assertEqual(self.sessions(b), [])
        s, r = b.post("/api/tasks", {"title": "steal", "estimated_min": 60, "subject_id": sid})
        self.assertEqual((s, r["details"]["subject_id"]), (422, "unknown subject"))
        s, ex_b = b.get("/api/account/export")
        self.assertEqual([len(ex_b[k]) for k in ("subjects", "tasks", "events", "exams", "plan")], [0] * 5)
        self.assertEqual(a.get(f"/api/tasks/{tid}")[0], 200)


class ValidationTests(Base):
    def test_validation_and_malformed_requests(self):
        c = self.user()
        s, r = c.post("/api/tasks", {"title": "x", "estimated_min": 1, "importance": 9, "bogus": 1})
        self.assertEqual(s, 422); self.assertEqual(set(r["error"]["details"]), {"estimated_min", "importance", "bogus"})
        self.assertEqual(c.post("/api/tasks", {"title": "x", "estimated_min": 60, "deadline": "not-a-date"})[0], 422)
        self.assertEqual(c.post("/api/tasks", {"estimated_min": 60})[0], 422)
        self.assertEqual(c.post("/api/availability", {"weekday": 1, "start": "20:00", "end": "19:00"})[0], 422)
        self.assertEqual(c.post("/api/availability", {"weekday": 7, "start": "10:00", "end": "11:00"})[0], 422)
        self.assertEqual(c.post("/api/tasks", raw=b"{not json")[0], 400)
        self.assertEqual(c.post("/api/tasks", {"title": "x", "estimated_min": 60}, ctype="text/plain")[0], 415)
        self.assertEqual(c.post("/api/tasks", raw=b"x" * 1_000_001)[0], 413)
        self.assertEqual(c.post("/api/tasks", raw=b"[1,2]")[0], 400)
        self.assertEqual(c.get("/api/nope")[0], 404)
        self.assertEqual(c.put("/api/tasks")[0], 405)

    def test_overlapping_availability_rejected(self):
        c = self.user()
        self.assertEqual(c.post("/api/availability", {"weekday": 1, "start": "16:00", "end": "18:00"})[0], 201)
        self.assertEqual(c.post("/api/availability", {"weekday": 1, "start": "17:00", "end": "19:00"})[0], 409)
        self.assertEqual(c.post("/api/availability", {"weekday": 1, "start": "18:00", "end": "19:00"})[0], 201)
        self.assertEqual(c.post("/api/availability", {"weekday": 2, "start": "17:00", "end": "19:00"})[0], 201)

    def test_prefs_roundtrip_validation_and_effect(self):
        c = self.user(); self.weekday_hours(c)
        self.assertEqual(c.put("/api/prefs", {"session_min": 5})[0], 422)
        self.assertEqual(c.put("/api/prefs", {"min_session_min": 90, "session_min": 40})[0], 422)
        s, p = c.put("/api/prefs", {"break_min": 15}); self.assertEqual((s, p["break_min"], p["sleep_start"]), (200, 15, "23:00"))
        c.post("/api/tasks", {"title": "T", "estimated_min": 150, "deadline": "2026-11-16"})
        br = [x for x in self.sessions(c) if x["kind"] == "break"]
        self.assertTrue(br)
        self.assertTrue(all((int(x["end"][:2]) * 60 + int(x["end"][3:])) - (int(x["start"][:2]) * 60 + int(x["start"][3:])) == 15 for x in br))


class SchedulingTests(Base):
    def setUp(self):
        super().setUp()
        self.c = self.user(); self.weekday_hours(self.c)

    def test_end_to_end_plan_respects_availability(self):
        c = self.c
        s, t = c.post("/api/tasks", {"title": "Essay", "kind": "assignment", "estimated_min": 300, "deadline": "2026-11-20", "importance": 4})
        self.assertEqual(s, 201)
        sess = self.sessions(c)
        study = [x for x in sess if x["kind"] == "study"]
        self.assertEqual(self.planned_min(c), 300)
        for x in sess:
            self.assertGreaterEqual(x["start"], "16:00"); self.assertLessEqual(x["end"], "20:00"); self.assertLessEqual(x["day"], "2026-11-20")
        s, g = c.post("/api/schedule/generate"); self.assertEqual((s, g["shortages"]), (200, []))
        self.assertEqual(g["sessions"], len(study))

    def test_never_plans_in_the_past(self):
        self.c.post("/api/tasks", {"title": "T", "estimated_min": 100, "deadline": "2026-11-17"})
        self.clock.advance(hours=10)                                     # 18:00 Monday
        self.c.post("/api/schedule/generate")
        first = [x for x in self.sessions(self.c) if x["day"] == "2026-11-16" and x["kind"] == "study"]
        self.assertTrue(all(x["start"] >= "18:00" for x in first))

    def test_missed_session_is_replanned(self):
        c = self.c
        c.post("/api/tasks", {"title": "T", "estimated_min": 300, "deadline": "2026-11-20"})
        first = [x for x in self.sessions(c) if x["kind"] == "study"][0]
        s, g = c.post(f"/api/sessions/{first['id']}/miss"); self.assertEqual(s, 200)
        self.assertEqual(self.planned_min(c), 300)                       # missed minutes were re-planned
        self.assertEqual([x for x in self.sessions(c) if x["id"] == first["id"]][0]["status"], "missed")
        self.assertEqual(c.post(f"/api/sessions/{first['id']}/miss")[0], 422)

    def test_sessions_left_in_the_past_become_missed_and_are_replanned(self):
        c = self.c
        c.post("/api/tasks", {"title": "T", "estimated_min": 300, "deadline": "2026-11-20"})
        self.clock.advance(days=1, hours=12)                              # Tuesday 20:00 — Monday sessions are over
        c.post("/api/schedule/generate")
        old = [x for x in self.sessions(c) if x["day"] == "2026-11-16" and x["kind"] == "study"]
        self.assertTrue(old and all(x["status"] == "missed" for x in old))
        self.assertEqual(self.planned_min(c), 300)

    def test_done_updates_progress_and_completes_task(self):
        c = self.c
        tid = c.post("/api/tasks", {"title": "T", "estimated_min": 100, "deadline": "2026-11-20"})[1]["id"]
        study = [x for x in self.sessions(c) if x["kind"] == "study"]
        s, g = c.post(f"/api/sessions/{study[0]['id']}/done", {"minutes": 50}); self.assertEqual(s, 200)
        s, p = c.get("/api/progress"); self.assertEqual(p["overall_pct"], 50.0)
        self.assertEqual(self.planned_min(c), 50)
        self.assertEqual(c.post(f"/api/sessions/{study[0]['id']}/done")[0], 422)
        nxt = [x for x in self.sessions(c) if x["kind"] == "study" and x["status"] == "planned"][0]
        c.post(f"/api/sessions/{nxt['id']}/done")
        self.assertEqual(c.get(f"/api/tasks/{tid}")[1]["status"], "done")
        self.assertEqual(self.planned_min(c), 0)
        self.assertEqual(c.post(f"/api/sessions/{nxt['id']}/done", {"minutes": 0})[0], 422)

    def test_move_session_validation_and_lock(self):
        c = self.c
        c.post("/api/tasks", {"title": "T", "estimated_min": 400, "deadline": "2026-11-20"})
        study = [x for x in self.sessions(c) if x["kind"] == "study"]
        a, b = study[0], study[1]
        self.assertEqual(c.patch(f"/api/sessions/{a['id']}", {"day": b["day"], "start": b["start"]})[0], 409)
        self.assertEqual(c.patch(f"/api/sessions/{a['id']}", {"day": "2026-11-21", "start": "23:30"})[0], 422)   # sleep hours
        self.assertEqual(c.patch(f"/api/sessions/{a['id']}", {"day": "2026-11-15", "start": "10:00"})[0], 422)   # past
        self.assertEqual(c.patch(f"/api/sessions/{a['id']}", {"day": "2026-11-21", "start": "25:00"})[0], 422)
        s, r = c.patch(f"/api/sessions/{a['id']}", {"day": "2026-11-21", "start": "10:00"})
        self.assertEqual((s, r["day"], r["start"], r["locked"]), (200, "2026-11-21", "10:00", True))
        c.post("/api/tasks", {"title": "Other", "estimated_min": 100, "deadline": "2026-11-20"})   # triggers a re-plan
        kept = [x for x in self.sessions(c, date="2026-11-21") if x["id"] == a["id"]]
        self.assertEqual(len(kept), 1)
        self.assertEqual(self.planned_min(c) + self.planned_min(c, date="2026-11-21") - self.planned_min(c, date="2026-11-21") * 0, self.planned_min(c))

    def test_changing_availability_replans(self):
        c = self.c
        c.post("/api/tasks", {"title": "T", "estimated_min": 200, "deadline": "2026-11-20"})
        self.assertEqual(self.planned_min(c), 200)
        for w in c.get("/api/availability")[1]: c.delete(f"/api/availability/{w['id']}?regen=0")
        c.post("/api/schedule/generate")
        self.assertEqual(self.planned_min(c), 0)
        self.weekday_hours(c, days=[0], start="09:00", end="12:00")
        c.post("/api/schedule/generate")
        self.assertGreater(self.planned_min(c), 0)

    def test_shortage_and_suggestions_are_reported(self):
        s, g = self.c.post("/api/schedule/generate")
        self.assertEqual(g["shortages"], [])
        self.c.post("/api/tasks", {"title": "Huge", "estimated_min": 3000, "deadline": "2026-11-18"})
        g = self.c.post("/api/schedule/generate")[1]
        self.assertEqual(len(g["shortages"]), 1); self.assertGreater(g["shortages"][0]["missing_min"], 0)
        self.assertTrue(any(x["type"] == "extend_deadline" for x in g["suggestions"]))

    def test_exam_owns_a_prep_task_and_blocks_its_time(self):
        c = self.c
        s, e = c.post("/api/exams", {"title": "Physics", "day": "2026-11-18", "start": "18:00", "duration_min": 120, "prep_min": 240})
        self.assertEqual(s, 201)
        t = [x for x in c.get("/api/tasks")[1] if x["kind"] == "exam_prep"][0]
        self.assertEqual((t["deadline"], t["cutoff"], t["estimated_min"], t["importance"]), ("2026-11-18", "18:00", 240, 5))
        wed = [x for x in self.sessions(c) if x["day"] == "2026-11-18"]
        self.assertTrue(all(x["end"] <= "18:00" for x in wed))
        self.assertEqual(self.planned_min(c), 240)
        self.assertEqual(c.patch(f"/api/exams/{e['id']}", {"prep_min": 100})[0], 200)
        self.assertEqual(c.get(f"/api/tasks/{t['id']}")[1]["estimated_min"], 100)
        self.assertEqual(c.delete(f"/api/exams/{e['id']}")[0], 204)
        self.assertEqual([x for x in c.get("/api/tasks")[1] if x["kind"] == "exam_prep"], [])
        self.assertEqual(self.planned_min(c), 0)

    def test_events_block_planning_and_views(self):
        c = self.c
        c.post("/api/events", {"title": "Lab", "day": "2026-11-17", "start": "16:00", "end": "20:00"})
        c.post("/api/tasks", {"title": "T", "estimated_min": 600, "deadline": "2026-11-21"})
        self.assertEqual([x for x in self.sessions(c) if x["day"] == "2026-11-17"], [])
        day = self.sessions(c, view="day", date="2026-11-18")
        self.assertTrue(day and all(x["day"] == "2026-11-18" for x in day))
        s, m = c.get("/api/schedule?view=month&date=2026-11-10")
        self.assertEqual(s, 200); self.assertTrue(m["days"]); self.assertEqual(m["from"], "2026-11-01")
        self.assertEqual(sum(v["planned_min"] for v in m["days"].values()), 600)
        self.assertEqual(c.get("/api/schedule?view=year")[0], 422)

    def test_deleting_a_task_removes_its_sessions(self):
        c = self.c
        tid = c.post("/api/tasks", {"title": "T", "estimated_min": 200, "deadline": "2026-11-20"})[1]["id"]
        self.assertGreater(self.planned_min(c), 0)
        c.delete(f"/api/tasks/{tid}")
        self.assertEqual(self.sessions(c), [])


class TimezoneAndHttpTests(Base):
    def test_user_time_zone_decides_today(self):
        c = self.user("cairo@example.com", tz="Africa/Cairo")
        self.clock.t = datetime(2026, 11, 16, 22, 30, tzinfo=timezone.utc)        # 00:30 Tuesday in Cairo
        self.weekday_hours(c, days=[0, 1])
        c.post("/api/tasks", {"title": "T", "estimated_min": 100, "deadline": "2026-11-17"})
        days = {x["day"] for x in self.sessions(c) if x["kind"] == "study"}
        self.assertEqual(days, {"2026-11-17"})

    def test_static_console_headers_and_cors(self):
        c = Client(self.app)
        s, body = c.get("/", token=None); self.assertEqual(s, 200); self.assertIn(b"Smart Study", body)
        self.assertIn("default-src 'self'", c.headers["Content-Security-Policy"])
        self.assertEqual(c.headers["X-Content-Type-Options"], "nosniff")
        self.assertEqual(c.get("/app.js", token=None)[0], 200)
        self.assertEqual(c.get("/../studyapp/api.py", token=None)[0], 404)
        self.assertEqual(c.get("/%2e%2e/studyapp/api.py", token=None)[0], 404)
        c.get("/api/health", token=None, headers={"HTTP_ORIGIN": "https://ok.example"})
        self.assertEqual(c.headers.get("Access-Control-Allow-Origin"), "https://ok.example")
        c.get("/api/health", token=None, headers={"HTTP_ORIGIN": "https://evil.example"})
        self.assertNotIn("Access-Control-Allow-Origin", c.headers)
        self.assertEqual(c.call("OPTIONS", "/api/tasks", token=None)[0], 204)


if __name__ == "__main__":
    unittest.main()
