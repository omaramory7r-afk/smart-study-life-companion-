"""Domain operations: planning from DB state, sessions, progress, views."""
from dataclasses import asdict
from datetime import date, datetime, timedelta
from zoneinfo import ZoneInfo

from .engine import Busy, Fixed, Prefs, TaskIn, Window, plan, ceil5, DAY


class Conflict(Exception): pass
class Invalid(Exception): pass
class NotFound(Exception): pass


def hm(m): return f"{m // 60:02d}:{m % 60:02d}"


def now_local(c, uid, clock):
    tz = c.execute("SELECT tz FROM users WHERE id=?", (uid,)).fetchone()["tz"]
    return clock().astimezone(ZoneInfo(tz))


PREF_COLS = list(asdict(Prefs()).keys())


def load_prefs(c, uid):
    row = c.execute("SELECT * FROM prefs WHERE user_id=?", (uid,)).fetchone()
    base = asdict(Prefs())
    if row:
        base.update({k: row[k] for k in PREF_COLS if row[k] is not None})
    return Prefs(**base)


def save_prefs(c, uid, values):
    cur = asdict(load_prefs(c, uid)); cur.update(values)
    c.execute("DELETE FROM prefs WHERE user_id=?", (uid,))
    c.execute(f"INSERT INTO prefs(user_id,{','.join(PREF_COLS)}) VALUES({','.join('?' * (len(PREF_COLS) + 1))})",
              [uid] + [cur[k] for k in PREF_COLS])
    return cur


def regenerate(c, uid, clock):
    now = now_local(c, uid, clock)
    today, nm = now.date(), min(DAY, ceil5(now.hour * 60 + now.minute))
    t, n = today.isoformat(), nm
    past = "(day<? OR (day=? AND end_min<=?))"
    c.execute(f"UPDATE plan SET status='missed' WHERE user_id=? AND kind='study' AND status='planned' AND {past}", (uid, t, t, n))
    c.execute(f"DELETE FROM plan WHERE user_id=? AND kind='break' AND status='planned' AND {past}", (uid, t, t, n))
    c.execute("DELETE FROM plan WHERE user_id=? AND status='planned' AND locked=0", (uid,))
    prefs = load_prefs(c, uid)
    windows = [Window(r["weekday"], r["start_min"], r["end_min"], bool(r["preferred"]))
               for r in c.execute("SELECT * FROM availability WHERE user_id=?", (uid,))]
    busy = [Busy(date.fromisoformat(r["day"]), r["start_min"], r["end_min"], r["title"])
            for r in c.execute("SELECT * FROM events WHERE user_id=? AND day>=?", (uid, t))]
    busy += [Busy(date.fromisoformat(r["day"]), r["start_min"], min(DAY, r["start_min"] + r["duration_min"]), r["title"])
             for r in c.execute("SELECT * FROM exams WHERE user_id=? AND day>=? AND start_min IS NOT NULL", (uid, t))]
    fixed, locked_min = [], {}
    for r in c.execute("SELECT * FROM plan WHERE user_id=? AND kind='study' AND day>=? AND (status='done' OR (status='planned' AND locked=1))", (uid, t)):
        fixed.append(Fixed(date.fromisoformat(r["day"]), r["start_min"], r["end_min"]))
        if r["status"] == "planned":
            locked_min[r["task_id"]] = locked_min.get(r["task_id"], 0) + r["end_min"] - r["start_min"]
    tasks, titles = [], {}
    for r in c.execute("SELECT * FROM tasks WHERE user_id=? AND status='open'", (uid,)):
        titles[r["id"]] = r["title"]
        rem = r["estimated_min"] - r["done_min"] - locked_min.get(r["id"], 0)
        if rem > 0:
            tasks.append(TaskIn(r["id"], rem, date.fromisoformat(r["deadline"]) if r["deadline"] else None,
                                r["cutoff_min"], r["importance"], r["difficulty"]))
    res = plan(tasks, windows, prefs, busy, fixed, today, nm)
    for b in res.blocks:
        c.execute("INSERT INTO plan(user_id,task_id,day,start_min,end_min,kind) VALUES(?,?,?,?,?,?)",
                  (uid, b.task_id, b.day.isoformat(), b.start, b.end, b.kind))
    return {
        "mode": res.mode, "strategy": res.strategy,
        "sessions": sum(1 for b in res.blocks if b.kind == "study"),
        "shortages": [{"task_id": s.task_id, "title": titles.get(s.task_id), "needed_min": s.needed, "scheduled_min": s.scheduled,
                       "missing_min": s.missing, "deadline": s.deadline.isoformat() if s.deadline else None, "overdue": s.overdue}
                      for s in res.shortages],
        "suggestions": res.suggestions, "warnings": res.warnings,
    }


def session_out(r):
    return {"id": r["id"], "task_id": r["task_id"], "task": r["title"], "subject": r["subject"], "day": r["day"],
            "start": hm(r["start_min"]), "end": hm(r["end_min"]), "kind": r["kind"], "status": r["status"],
            "done_min": r["done_min"], "locked": bool(r["locked"])}


SESSION_SQL = ("SELECT p.*, t.title AS title, s.name AS subject FROM plan p LEFT JOIN tasks t ON t.id=p.task_id "
               "LEFT JOIN subjects s ON s.id=t.subject_id WHERE p.user_id=? AND p.day BETWEEN ? AND ? ORDER BY p.day, p.start_min")


def schedule_view(c, uid, view, anchor):
    if view == "day":
        a = b = anchor
    elif view == "week":
        a = anchor - timedelta(days=anchor.weekday()); b = a + timedelta(days=6)
    else:
        a = anchor.replace(day=1)
        b = (a.replace(day=28) + timedelta(days=4)).replace(day=1) - timedelta(days=1)
    rows = c.execute(SESSION_SQL, (uid, a.isoformat(), b.isoformat())).fetchall()
    if view == "month":
        days = {}
        for r in rows:
            if r["kind"] != "study": continue
            d = days.setdefault(r["day"], {"planned_min": 0, "done_min": 0, "missed_min": 0, "sessions": 0})
            n = r["end_min"] - r["start_min"]; d["sessions"] += 1
            d["done_min" if r["status"] == "done" else "missed_min" if r["status"] == "missed" else "planned_min"] += (r["done_min"] if r["status"] == "done" else n)
        return {"view": view, "from": a.isoformat(), "to": b.isoformat(), "days": days}
    return {"view": view, "from": a.isoformat(), "to": b.isoformat(), "sessions": [session_out(r) for r in rows]}


def _own_session(c, uid, sid):
    r = c.execute("SELECT * FROM plan WHERE id=? AND user_id=?", (sid, uid)).fetchone()
    if not r: raise NotFound()
    return r


def mark_done(c, uid, sid, minutes, clock):
    r = _own_session(c, uid, sid)
    if r["kind"] != "study" or r["status"] == "done":
        raise Invalid("only a study session that is not done yet can be completed")
    m = minutes if minutes is not None else r["end_min"] - r["start_min"]
    c.execute("UPDATE plan SET status='done', done_min=? WHERE id=?", (m, sid))
    c.execute("UPDATE tasks SET done_min=done_min+? WHERE id=?", (m, r["task_id"]))
    c.execute("UPDATE tasks SET status='done' WHERE id=? AND done_min>=estimated_min AND status='open'", (r["task_id"],))
    return regenerate(c, uid, clock)


def mark_missed(c, uid, sid, clock):
    r = _own_session(c, uid, sid)
    if r["kind"] != "study" or r["status"] != "planned":
        raise Invalid("only a planned study session can be marked as missed")
    c.execute("UPDATE plan SET status='missed' WHERE id=?", (sid,))
    return regenerate(c, uid, clock)


def move_session(c, uid, sid, day, start, clock):
    r = _own_session(c, uid, sid)
    if r["kind"] != "study" or r["status"] != "planned":
        raise Invalid("only a planned study session can be moved")
    length = r["end_min"] - r["start_min"]
    end = start + length
    if start < 0 or end > DAY:
        raise Invalid("session must stay within one day")
    now = now_local(c, uid, clock)
    if (day, start) < (now.date(), now.hour * 60 + now.minute):
        raise Invalid("cannot move a session into the past")
    p = load_prefs(c, uid)
    ss, se = p.sleep_start, p.sleep_end
    sleep = [(ss, DAY), (0, se)] if ss > se else [(ss, se)]
    if ss != se and any(start < e and end > s for s, e in sleep):
        raise Invalid("session falls inside your sleep hours")
    d = day.isoformat()
    clash = c.execute("SELECT 1 FROM plan WHERE user_id=? AND id!=? AND day=? AND status!='missed' AND start_min<? AND end_min>?",
                      (uid, sid, d, end, start)).fetchone()
    clash = clash or c.execute("SELECT 1 FROM events WHERE user_id=? AND day=? AND start_min<? AND end_min>?", (uid, d, end, start)).fetchone()
    clash = clash or c.execute("SELECT 1 FROM exams WHERE user_id=? AND day=? AND start_min IS NOT NULL AND start_min<? AND start_min+duration_min>?",
                               (uid, d, end, start)).fetchone()
    if clash:
        raise Conflict("overlaps another session or event")
    c.execute("UPDATE plan SET day=?, start_min=?, end_min=?, locked=1 WHERE id=?", (d, start, end, sid))
    return session_out(c.execute(SESSION_SQL.replace("p.day BETWEEN ? AND ?", "p.id=? AND ?=?"), (uid, sid, 1, 1)).fetchone())


def progress(c, uid, clock):
    today = now_local(c, uid, clock).date()
    mon = today - timedelta(days=today.weekday())
    tasks = c.execute("SELECT t.*, s.name AS subject FROM tasks t LEFT JOIN subjects s ON s.id=t.subject_id "
                      "WHERE t.user_id=? AND t.status!='archived'", (uid,)).fetchall()
    pct = lambda d, e: round(100 * min(d, e) / e, 1) if e else 0.0
    subj, tot_d, tot_e = {}, 0, 0
    for t in tasks:
        k = t["subject"] or "-"
        s = subj.setdefault(k, [0, 0]); s[0] += min(t["done_min"], t["estimated_min"]); s[1] += t["estimated_min"]
        tot_d += min(t["done_min"], t["estimated_min"]); tot_e += t["estimated_min"]
    wk = c.execute("SELECT status, SUM(end_min-start_min) AS planned, SUM(done_min) AS done FROM plan WHERE user_id=? AND kind='study' AND day BETWEEN ? AND ? GROUP BY status",
                   (uid, mon.isoformat(), (mon + timedelta(days=6)).isoformat())).fetchall()
    week = {"planned_min": 0, "done_min": 0, "missed_min": 0}
    for r in wk:
        if r["status"] == "done": week["done_min"] += r["done"] or 0
        elif r["status"] == "missed": week["missed_min"] += r["planned"] or 0
        else: week["planned_min"] += r["planned"] or 0
    return {"overall_pct": pct(tot_d, tot_e),
            "tasks": [{"id": t["id"], "title": t["title"], "subject": t["subject"], "status": t["status"], "done_min": t["done_min"],
                       "estimated_min": t["estimated_min"], "pct": pct(t["done_min"], t["estimated_min"])} for t in tasks],
            "subjects": [{"subject": k, "pct": pct(v[0], v[1]), "done_min": v[0], "estimated_min": v[1]} for k, v in subj.items()],
            "week": week}


def sync_exam_task(c, uid, exam_id):
    e = c.execute("SELECT * FROM exams WHERE id=? AND user_id=?", (exam_id, uid)).fetchone()
    diff = 3
    if e["subject_id"]:
        s = c.execute("SELECT difficulty FROM subjects WHERE id=?", (e["subject_id"],)).fetchone()
        diff = s["difficulty"] if s else 3
    cutoff = e["start_min"] if e["start_min"] is not None else 0
    vals = (e["subject_id"], "Exam prep: " + e["title"], e["prep_min"], e["day"], cutoff, diff)
    if e["task_id"]:
        c.execute("UPDATE tasks SET subject_id=?, title=?, estimated_min=?, deadline=?, cutoff_min=?, difficulty=? WHERE id=?", vals + (e["task_id"],))
    else:
        cur = c.execute("INSERT INTO tasks(user_id,subject_id,title,kind,estimated_min,deadline,cutoff_min,importance,difficulty,exam_id,created) "
                        "VALUES(?,?,?,'exam_prep',?,?,?,5,?,?,strftime('%s','now'))", (uid,) + vals[:2] + vals[2:3] + vals[3:5] + (vals[5], exam_id))
        c.execute("UPDATE exams SET task_id=? WHERE id=?", (cur.lastrowid, exam_id))
