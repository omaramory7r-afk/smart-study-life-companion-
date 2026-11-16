"""WSGI JSON API: auth, CRUD, scheduling. Standard library only."""
import json, logging, os, re, time, traceback
from datetime import date, datetime, timezone
from urllib.parse import parse_qs
from zoneinfo import ZoneInfo

from . import auth, service
from .db import DB

log = logging.getLogger("studyapp")
MAX_BODY = 1_000_000
EMAIL = re.compile(r"^[^@\s]{1,64}@[^@\s]{1,255}\.[^@\s]{2,}$")


class HTTPError(Exception):
    def __init__(self, status, message, code=None, details=None):
        self.status, self.message, self.code, self.details = status, message, code or "error", details


# ---------- validators (raise ValueError with a readable message) ----------
def vint(lo, hi):
    def f(v):
        if isinstance(v, bool) or not isinstance(v, int) or not lo <= v <= hi:
            raise ValueError(f"must be an integer between {lo} and {hi}")
        return v
    return f

def vstr(mx, mn=1):
    def f(v):
        if not isinstance(v, str) or not mn <= len(v.strip()) <= mx:
            raise ValueError(f"must be text of {mn}-{mx} characters")
        return v.strip()
    return f

def venum(*opts):
    def f(v):
        if v not in opts: raise ValueError("must be one of: " + ", ".join(opts))
        return v
    return f

def vbool(v):
    if not isinstance(v, bool): raise ValueError("must be true or false")
    return v

def vdate(v):
    try: return date.fromisoformat(v).isoformat()
    except Exception: raise ValueError("must be a date like 2026-11-16")

def vtime(v):
    m = re.fullmatch(r"(\d{1,2}):(\d{2})", v) if isinstance(v, str) else None
    if not m: raise ValueError("must be a time like 16:30")
    h, mi = int(m[1]), int(m[2])
    if mi > 59 or h > 24 or (h == 24 and mi): raise ValueError("must be a time between 00:00 and 24:00")
    return h * 60 + mi

def vnullable(fn):
    return lambda v: None if v is None else fn(v)

class F:
    def __init__(self, col, val, req=False, default=None, out=None):
        self.col, self.val, self.req, self.default, self.out = col, val, req, default, out

def clean(body, fields, partial=False):
    if not isinstance(body, dict): raise HTTPError(400, "JSON object expected", "bad_body")
    unknown = [k for k in body if k not in fields]
    errs = {k: "unknown field" for k in unknown}
    out = {}
    for k, f in fields.items():
        if k in body:
            try: out[f.col] = f.val(body[k])
            except ValueError as e: errs[k] = str(e)
        elif not partial:
            if f.req: errs[k] = "required"
            elif f.default is not None: out[f.col] = f.default
    if errs: raise HTTPError(422, "validation failed", "validation", errs)
    return out

HM = lambda m: None if m is None else service.hm(m)
SPEC = {
    "subjects": dict(table="subjects", order="name", fields={
        "name": F("name", vstr(80), True), "difficulty": F("difficulty", vint(1, 5), False, 3)}),
    "tasks": dict(table="tasks", order="COALESCE(deadline,'9999'), id", ro=["done_min", "exam_id"], fields={
        "subject_id": F("subject_id", vnullable(vint(1, 10 ** 12))), "title": F("title", vstr(120), True),
        "kind": F("kind", venum("task", "assignment", "study", "exam_prep"), False, "task"),
        "estimated_min": F("estimated_min", vint(5, 6000), True), "deadline": F("deadline", vnullable(vdate)),
        "cutoff": F("cutoff_min", vtime, False, 1440, HM), "importance": F("importance", vint(1, 5), False, 3),
        "difficulty": F("difficulty", vint(1, 5), False, 3), "status": F("status", venum("open", "done", "archived"), False, "open")}),
    "availability": dict(table="availability", order="weekday, start_min", fields={
        "weekday": F("weekday", vint(0, 6), True), "start": F("start_min", vtime, True, None, HM),
        "end": F("end_min", vtime, True, None, HM), "preferred": F("preferred", vbool, False, False)}),
    "events": dict(table="events", order="day, start_min", fields={
        "title": F("title", vstr(120), True), "day": F("day", vdate, True), "start": F("start_min", vtime, True, None, HM),
        "end": F("end_min", vtime, True, None, HM)}),
}
EXAMS = {"subject_id": F("subject_id", vnullable(vint(1, 10 ** 12))), "title": F("title", vstr(120), True), "day": F("day", vdate, True),
         "start": F("start_min", vnullable(vtime), False, None, HM), "duration_min": F("duration_min", vint(15, 600), False, 120),
         "prep_min": F("prep_min", vint(30, 6000))}
PREFS = {k: F(k, v) for k, v in {
    "sleep_start": vtime, "sleep_end": vtime, "session_min": vint(20, 180), "min_session_min": vint(5, 90), "break_min": vint(0, 60),
    "long_break_min": vint(0, 90), "long_break_every": vint(1, 10), "max_daily_min": vint(30, 1020), "buffer_days": vint(0, 14),
    "default_horizon_days": vint(1, 90)}.items()}


def out_row(spec, r):
    d = {"id": r["id"]}
    for k, f in spec["fields"].items():
        d[k] = f.out(r[f.col]) if f.out else (bool(r[f.col]) if k == "preferred" else r[f.col])
    for k in spec.get("ro", []): d[k] = r[k]
    return d


class Req:
    def __init__(self, env):
        self.env, self.method, self.path = env, env["REQUEST_METHOD"], env.get("PATH_INFO", "/")
        self.query = {k: v[0] for k, v in parse_qs(env.get("QUERY_STRING", "")).items()}
        self.ip = env.get("REMOTE_ADDR", "?")
        self.uid = None
        self._body = None

    def header(self, name): return self.env.get("HTTP_" + name.upper().replace("-", "_"), "")

    @property
    def body(self):
        if self._body is None:
            try: n = int(self.env.get("CONTENT_LENGTH") or 0)
            except ValueError: raise HTTPError(400, "bad Content-Length", "bad_body")
            if n > MAX_BODY: raise HTTPError(413, "request body too large", "too_large")
            raw = self.env["wsgi.input"].read(n) if n else b""
            if not raw: self._body = {}
            else:
                if "json" not in self.env.get("CONTENT_TYPE", ""): raise HTTPError(415, "Content-Type must be application/json", "bad_type")
                try: self._body = json.loads(raw)
                except ValueError: raise HTTPError(400, "invalid JSON", "bad_json")
        return self._body


class App:
    def __init__(self, db_path, clock=None, cors=(), static_dir=None):
        self.db = DB(db_path)
        self.clock = clock or (lambda: datetime.now(timezone.utc))
        self.cors = set(cors)
        self.static = static_dir
        self.routes = []
        r = self.route
        r("GET", r"/api/health", self.health, public=True)
        r("POST", r"/api/auth/register", self.register, public=True)
        r("POST", r"/api/auth/login", self.login, public=True)
        r("POST", r"/api/auth/forgot", self.forgot, public=True)
        r("POST", r"/api/auth/reset", self.reset, public=True)
        r("POST", r"/api/auth/logout", self.logout)
        r("GET", r"/api/me", self.me)
        r("PATCH", r"/api/me", self.me_update)
        r("GET", r"/api/account/export", self.export)
        r("DELETE", r"/api/account", self.delete_account)
        r("GET", r"/api/prefs", self.prefs_get)
        r("PUT", r"/api/prefs", self.prefs_put)
        for name in SPEC:
            r("GET", rf"/api/{name}", self.crud_list(name))
            r("POST", rf"/api/{name}", self.crud_create(name))
            r("GET", rf"/api/{name}/(?P<id>\d+)", self.crud_get(name))
            r("PATCH", rf"/api/{name}/(?P<id>\d+)", self.crud_update(name))
            r("DELETE", rf"/api/{name}/(?P<id>\d+)", self.crud_delete(name))
        r("GET", r"/api/exams", self.exams_list)
        r("POST", r"/api/exams", self.exams_create)
        r("PATCH", r"/api/exams/(?P<id>\d+)", self.exams_update)
        r("DELETE", r"/api/exams/(?P<id>\d+)", self.exams_delete)
        r("POST", r"/api/schedule/generate", self.generate)
        r("GET", r"/api/schedule", self.schedule)
        r("POST", r"/api/sessions/(?P<id>\d+)/done", self.s_done)
        r("POST", r"/api/sessions/(?P<id>\d+)/miss", self.s_miss)
        r("PATCH", r"/api/sessions/(?P<id>\d+)", self.s_move)
        r("GET", r"/api/progress", self.progress)

    def route(self, method, pattern, fn, public=False):
        self.routes.append((method, re.compile("^" + pattern + "$"), fn, public))

    # ---------- WSGI ----------
    def __call__(self, env, start):
        req = Req(env)
        try:
            status, payload, extra = self.dispatch(req)
        except HTTPError as e:
            status, extra = e.status, []
            payload = {"error": {"code": e.code, "message": e.message, **({"details": e.details} if e.details else {})}}
        except Exception:
            log.error("unhandled error: %s", traceback.format_exc())
            status, extra, payload = 500, [], {"error": {"code": "internal", "message": "internal server error"}}
        if isinstance(payload, tuple):  # (content_type, bytes) for static files
            ctype, body = payload
        else:
            ctype, body = "application/json; charset=utf-8", b"" if status == 204 else json.dumps(payload, ensure_ascii=False).encode()
        origin = req.header("Origin")
        hdrs = [("Content-Type", ctype), ("Content-Length", str(len(body))), ("X-Content-Type-Options", "nosniff"),
                ("X-Frame-Options", "DENY"), ("Referrer-Policy", "no-referrer"), ("Cache-Control", "no-store"),
                ("Content-Security-Policy", "default-src 'self'; frame-ancestors 'none'")] + extra
        if origin and origin in self.cors:
            hdrs += [("Access-Control-Allow-Origin", origin), ("Vary", "Origin"),
                     ("Access-Control-Allow-Headers", "Authorization, Content-Type"),
                     ("Access-Control-Allow-Methods", "GET, POST, PUT, PATCH, DELETE, OPTIONS")]
        start(f"{status} {'OK' if status < 400 else 'Error'}", hdrs)
        return [body]

    def dispatch(self, req):
        if req.method == "OPTIONS":
            return 204, None, []
        if not req.path.startswith("/api/"):
            return self.static_file(req)
        for method, rx, fn, public in self.routes:
            m = rx.match(req.path)
            if m and method == req.method:
                with self.db.conn() as c:
                    if not public:
                        req.uid = self.authenticate(c, req)
                    out = fn(c, req, **m.groupdict())
                return out if len(out) == 3 else (*out, [])
        if any(rx.match(req.path) for _, rx, _, _ in self.routes):
            raise HTTPError(405, "method not allowed", "method")
        raise HTTPError(404, "not found", "not_found")

    def static_file(self, req):
        if not self.static or req.method != "GET": raise HTTPError(404, "not found", "not_found")
        name = {"/": "index.html"}.get(req.path, req.path.lstrip("/"))
        full = os.path.realpath(os.path.join(self.static, name))
        if not full.startswith(os.path.realpath(self.static) + os.sep) or not os.path.isfile(full):
            raise HTTPError(404, "not found", "not_found")
        ctype = {"html": "text/html; charset=utf-8", "js": "text/javascript; charset=utf-8", "css": "text/css"}.get(full.rsplit(".", 1)[-1], "application/octet-stream")
        return 200, (ctype, open(full, "rb").read()), []

    def authenticate(self, c, req):
        h = req.header("Authorization")
        if not h.startswith("Bearer "): raise HTTPError(401, "authentication required", "unauthorized")
        row = c.execute("SELECT user_id FROM auth_tokens WHERE hash=? AND expires>?", (auth.token_hash(h[7:].strip()), self.ts())).fetchone()
        if not row: raise HTTPError(401, "invalid or expired token", "unauthorized")
        return row["user_id"]

    def ts(self): return int(self.clock().timestamp())

    def issue_token(self, c, uid):
        raw, h = auth.new_token()
        c.execute("INSERT INTO auth_tokens(hash,user_id,expires) VALUES(?,?,?)", (h, uid, self.ts() + auth.TOKEN_TTL))
        return raw

    # ---------- misc ----------
    def health(self, c, req): return 200, {"status": "ok"}

    # ---------- auth ----------
    def _creds(self, req, need_name=False):
        b = req.body
        if not isinstance(b, dict): raise HTTPError(400, "JSON object expected", "bad_body")
        email = b.get("email"); pw = b.get("password")
        if not isinstance(email, str) or not EMAIL.match(email.strip()): raise HTTPError(422, "validation failed", "validation", {"email": "invalid email"})
        if not isinstance(pw, str) or not 8 <= len(pw) <= 128: raise HTTPError(422, "validation failed", "validation", {"password": "must be 8-128 characters"})
        return email.strip().lower(), pw, b

    def register(self, c, req):
        email, pw, b = self._creds(req)
        tz = b.get("tz", "UTC")
        try: ZoneInfo(tz)
        except Exception: raise HTTPError(422, "validation failed", "validation", {"tz": "unknown time zone"})
        name = vstr(80, 0)(b.get("name", "")) if isinstance(b.get("name", ""), str) else ""
        if c.execute("SELECT 1 FROM users WHERE email=?", (email,)).fetchone(): raise HTTPError(409, "email already registered", "conflict")
        uid = c.execute("INSERT INTO users(email,pw,name,tz,created) VALUES(?,?,?,?,?)", (email, auth.hash_password(pw), name, tz, self.ts())).lastrowid
        return 201, {"token": self.issue_token(c, uid), "user": {"id": uid, "email": email, "name": name, "tz": tz}}

    def login(self, c, req):
        email, pw, _ = self._creds(req)
        key, now = f"{req.ip}|{email}", self.ts()
        if auth.too_many_failures(c, key, now):
            c.commit(); raise HTTPError(429, "too many failed attempts, try again later", "rate_limited")
        u = c.execute("SELECT * FROM users WHERE email=?", (email,)).fetchone()
        ok = auth.verify_password(pw, u["pw"] if u else auth.DUMMY) and u is not None
        if not ok:
            auth.record_failure(c, key, now); c.commit()
            raise HTTPError(401, "wrong email or password", "bad_credentials")
        auth.clear_failures(c, key)
        return 200, {"token": self.issue_token(c, u["id"]), "user": {"id": u["id"], "email": u["email"], "name": u["name"], "tz": u["tz"]}}

    def logout(self, c, req):
        c.execute("DELETE FROM auth_tokens WHERE hash=?", (auth.token_hash(req.header("Authorization")[7:].strip()),))
        return 204, None

    def forgot(self, c, req):
        b = req.body
        email = (b.get("email") if isinstance(b, dict) else None) or ""
        u = c.execute("SELECT id FROM users WHERE email=?", (str(email).strip().lower(),)).fetchone()
        if u:
            raw, h = auth.new_token()
            c.execute("INSERT INTO reset_tokens(hash,user_id,expires) VALUES(?,?,?)", (h, u["id"], self.ts() + auth.RESET_TTL))
            c.execute("INSERT INTO outbox(user_id,to_addr,subject,body,created) VALUES(?,?,?,?,?)",
                      (u["id"], email, "Password reset", f"Reset token (valid 1 hour): {raw}", self.ts()))
            log.warning("password reset requested; delivery backend is 'outbox' (no SMTP configured)")
        return 202, {"message": "if the email exists, reset instructions were sent"}

    def reset(self, c, req):
        b = req.body
        tok, pw = b.get("token"), b.get("password")
        if not isinstance(pw, str) or not 8 <= len(pw) <= 128: raise HTTPError(422, "validation failed", "validation", {"password": "must be 8-128 characters"})
        row = c.execute("SELECT user_id FROM reset_tokens WHERE hash=? AND expires>?", (auth.token_hash(str(tok)), self.ts())).fetchone()
        if not row: raise HTTPError(400, "invalid or expired reset token", "bad_token")
        c.execute("UPDATE users SET pw=? WHERE id=?", (auth.hash_password(pw), row["user_id"]))
        c.execute("DELETE FROM reset_tokens WHERE user_id=?", (row["user_id"],))
        c.execute("DELETE FROM auth_tokens WHERE user_id=?", (row["user_id"],))
        return 204, None

    def me(self, c, req):
        u = c.execute("SELECT id,email,name,tz FROM users WHERE id=?", (req.uid,)).fetchone()
        return 200, dict(u)

    def me_update(self, c, req):
        f = {"name": F("name", vstr(80, 0)), "tz": F("tz", vstr(64))}
        d = clean(req.body, f, partial=True)
        if "tz" in d:
            try: ZoneInfo(d["tz"])
            except Exception: raise HTTPError(422, "validation failed", "validation", {"tz": "unknown time zone"})
        for k, v in d.items(): c.execute(f"UPDATE users SET {k}=? WHERE id=?", (v, req.uid))
        return self.me(c, req)

    def export(self, c, req):
        u = dict(c.execute("SELECT id,email,name,tz,created FROM users WHERE id=?", (req.uid,)).fetchone())
        data = {"user": u}
        for t in ("subjects", "tasks", "availability", "events", "exams", "prefs", "plan"):
            key = "user_id"
            data[t] = [dict(r) for r in c.execute(f"SELECT * FROM {t} WHERE {key}=?", (req.uid,))]
        return 200, data

    def delete_account(self, c, req):
        pw = req.body.get("password") if isinstance(req.body, dict) else None
        u = c.execute("SELECT pw FROM users WHERE id=?", (req.uid,)).fetchone()
        if not isinstance(pw, str) or not auth.verify_password(pw, u["pw"]): raise HTTPError(403, "password confirmation failed", "forbidden")
        c.execute("DELETE FROM users WHERE id=?", (req.uid,))
        return 204, None

    # ---------- settings ----------
    def _regen(self, c, req):
        if req.query.get("regen") == "0": return None
        return service.regenerate(c, req.uid, self.clock)

    def prefs_get(self, c, req):
        from dataclasses import asdict
        p = asdict(service.load_prefs(c, req.uid))
        for k in ("sleep_start", "sleep_end"): p[k] = service.hm(p[k])
        return 200, p

    def prefs_put(self, c, req):
        d = clean(req.body, PREFS, partial=True)
        cur = service.load_prefs(c, req.uid); merged = {**cur.__dict__, **d}
        if merged["min_session_min"] > merged["session_min"]: raise HTTPError(422, "validation failed", "validation", {"min_session_min": "must not exceed session_min"})
        service.save_prefs(c, req.uid, d); self._regen(c, req)
        return self.prefs_get(c, req)

    # ---------- generic CRUD ----------
    def _check_refs(self, c, uid, d):
        if d.get("subject_id") is not None and not c.execute("SELECT 1 FROM subjects WHERE id=? AND user_id=?", (d["subject_id"], uid)).fetchone():
            raise HTTPError(422, "validation failed", "validation", {"subject_id": "unknown subject"})

    def _check_times(self, c, uid, name, d, cur=None, rid=None):
        m = {**(dict(cur) if cur else {}), **d}
        if name in ("availability", "events") and m["end_min"] <= m["start_min"]:
            raise HTTPError(422, "validation failed", "validation", {"end": "must be after start"})
        if name == "availability":
            clash = c.execute("SELECT 1 FROM availability WHERE user_id=? AND weekday=? AND id!=? AND start_min<? AND end_min>?",
                              (uid, m["weekday"], rid or -1, m["end_min"], m["start_min"])).fetchone()
            if clash: raise HTTPError(409, "availability window overlaps another window on that weekday", "conflict")

    def crud_list(self, name):
        spec = SPEC[name]
        def h(c, req):
            rows = c.execute(f"SELECT * FROM {spec['table']} WHERE user_id=? ORDER BY {spec['order']}", (req.uid,)).fetchall()
            return 200, [out_row(spec, r) for r in rows]
        return h

    def crud_get(self, name):
        spec = SPEC[name]
        def h(c, req, id):
            r = c.execute(f"SELECT * FROM {spec['table']} WHERE id=? AND user_id=?", (int(id), req.uid)).fetchone()
            if not r: raise HTTPError(404, "not found", "not_found")
            return 200, out_row(spec, r)
        return h

    def crud_create(self, name):
        spec = SPEC[name]
        def h(c, req):
            d = clean(req.body, spec["fields"])
            self._check_refs(c, req.uid, d); self._check_times(c, req.uid, name, d)
            if name == "tasks": d.setdefault("created", self.ts()); d["done_min"] = 0
            cols = list(d) + ["user_id"]
            rid = c.execute(f"INSERT INTO {spec['table']}({','.join(cols)}) VALUES({','.join('?' * len(cols))})", list(d.values()) + [req.uid]).lastrowid
            self._regen(c, req)
            return 201, out_row(spec, c.execute(f"SELECT * FROM {spec['table']} WHERE id=?", (rid,)).fetchone())
        return h

    def crud_update(self, name):
        spec = SPEC[name]
        def h(c, req, id):
            cur = c.execute(f"SELECT * FROM {spec['table']} WHERE id=? AND user_id=?", (int(id), req.uid)).fetchone()
            if not cur: raise HTTPError(404, "not found", "not_found")
            d = clean(req.body, spec["fields"], partial=True)
            self._check_refs(c, req.uid, d); self._check_times(c, req.uid, name, d, cur, int(id))
            if d: c.execute(f"UPDATE {spec['table']} SET {','.join(k + '=?' for k in d)} WHERE id=?", list(d.values()) + [int(id)])
            self._regen(c, req)
            return 200, out_row(spec, c.execute(f"SELECT * FROM {spec['table']} WHERE id=?", (int(id),)).fetchone())
        return h

    def crud_delete(self, name):
        spec = SPEC[name]
        def h(c, req, id):
            if not c.execute(f"SELECT 1 FROM {spec['table']} WHERE id=? AND user_id=?", (int(id), req.uid)).fetchone(): raise HTTPError(404, "not found", "not_found")
            c.execute(f"DELETE FROM {spec['table']} WHERE id=?", (int(id),))
            self._regen(c, req)
            return 204, None
        return h

    # ---------- exams (each exam owns a linked preparation task) ----------
    def _exam_out(self, r):
        return {"id": r["id"], "subject_id": r["subject_id"], "title": r["title"], "day": r["day"], "start": HM(r["start_min"]),
                "duration_min": r["duration_min"], "prep_min": r["prep_min"], "task_id": r["task_id"]}

    def exams_list(self, c, req):
        return 200, [self._exam_out(r) for r in c.execute("SELECT * FROM exams WHERE user_id=? ORDER BY day", (req.uid,))]

    def exams_create(self, c, req):
        fields = {k: (F(f.col, f.val, k in ("title", "day"), f.default, f.out)) for k, f in EXAMS.items()}
        d = clean(req.body, fields); self._check_refs(c, req.uid, d)
        if "prep_min" not in d:
            diff = 3
            if d.get("subject_id"): diff = c.execute("SELECT difficulty FROM subjects WHERE id=?", (d["subject_id"],)).fetchone()["difficulty"]
            d["prep_min"] = 120 * diff
        cols = list(d) + ["user_id"]
        eid = c.execute(f"INSERT INTO exams({','.join(cols)}) VALUES({','.join('?' * len(cols))})", list(d.values()) + [req.uid]).lastrowid
        service.sync_exam_task(c, req.uid, eid); self._regen(c, req)
        return 201, self._exam_out(c.execute("SELECT * FROM exams WHERE id=?", (eid,)).fetchone())

    def exams_update(self, c, req, id):
        if not c.execute("SELECT 1 FROM exams WHERE id=? AND user_id=?", (int(id), req.uid)).fetchone(): raise HTTPError(404, "not found", "not_found")
        d = clean(req.body, EXAMS, partial=True); self._check_refs(c, req.uid, d)
        if d: c.execute(f"UPDATE exams SET {','.join(k + '=?' for k in d)} WHERE id=?", list(d.values()) + [int(id)])
        service.sync_exam_task(c, req.uid, int(id)); self._regen(c, req)
        return 200, self._exam_out(c.execute("SELECT * FROM exams WHERE id=?", (int(id),)).fetchone())

    def exams_delete(self, c, req, id):
        e = c.execute("SELECT * FROM exams WHERE id=? AND user_id=?", (int(id), req.uid)).fetchone()
        if not e: raise HTTPError(404, "not found", "not_found")
        if e["task_id"]: c.execute("DELETE FROM tasks WHERE id=?", (e["task_id"],))
        c.execute("DELETE FROM exams WHERE id=?", (int(id),)); self._regen(c, req)
        return 204, None

    # ---------- scheduling ----------
    def generate(self, c, req): return 200, service.regenerate(c, req.uid, self.clock)

    def schedule(self, c, req):
        view = req.query.get("view", "week")
        if view not in ("day", "week", "month"): raise HTTPError(422, "validation failed", "validation", {"view": "day, week or month"})
        try: anchor = date.fromisoformat(req.query["date"]) if "date" in req.query else service.now_local(c, req.uid, self.clock).date()
        except ValueError: raise HTTPError(422, "validation failed", "validation", {"date": "must be a date like 2026-11-16"})
        return 200, service.schedule_view(c, req.uid, view, anchor)

    def _handle(self, fn, *a):
        try: return fn(*a)
        except service.NotFound: raise HTTPError(404, "not found", "not_found")
        except service.Conflict as e: raise HTTPError(409, str(e), "conflict")
        except service.Invalid as e: raise HTTPError(422, str(e), "invalid")

    def s_done(self, c, req, id):
        m = req.body.get("minutes") if isinstance(req.body, dict) else None
        if m is not None:
            try: m = vint(1, 600)(m)
            except ValueError as e: raise HTTPError(422, "validation failed", "validation", {"minutes": str(e)})
        return 200, self._handle(service.mark_done, c, req.uid, int(id), m, self.clock)

    def s_miss(self, c, req, id): return 200, self._handle(service.mark_missed, c, req.uid, int(id), self.clock)

    def s_move(self, c, req, id):
        d = clean(req.body, {"day": F("day", vdate, True), "start": F("start", vtime, True)})
        return 200, self._handle(service.move_session, c, req.uid, int(id), date.fromisoformat(d["day"]), d["start"], self.clock)

    def progress(self, c, req): return 200, service.progress(c, req.uid, self.clock)


def make_app(db_path=None, clock=None, cors=None, static_dir=None):
    db_path = db_path or os.environ.get("DATABASE_PATH", "studyapp.db")
    cors = cors if cors is not None else [o for o in os.environ.get("CORS_ORIGINS", "").split(",") if o]
    static = static_dir if static_dir is not None else os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))), "static")
    return App(db_path, clock, cors, static)
