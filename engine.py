"""Smart Study scheduling engine.

Pure Python, no I/O: takes tasks, weekly availability, busy events and
preferences, and returns study sessions + breaks, shortages and verified
suggestions.  Times are minutes since midnight; dates are datetime.date.
"""
from __future__ import annotations
from collections import defaultdict
from dataclasses import dataclass, replace
from datetime import date, timedelta

DAY, INF = 1440, 10 ** 9


def ceil5(x): return -(-int(x) // 5) * 5
def floor5(x): return (int(x) // 5) * 5


@dataclass
class Prefs:
    sleep_start: int = 23 * 60
    sleep_end: int = 6 * 60
    session_min: int = 50
    min_session_min: int = 20
    break_min: int = 10
    long_break_min: int = 20
    long_break_every: int = 4
    max_daily_min: int = 480
    buffer_days: int = 0
    default_horizon_days: int = 14


@dataclass
class Window:
    weekday: int          # 0 = Monday
    start: int
    end: int
    preferred: bool = False


@dataclass
class Busy:
    day: date
    start: int
    end: int
    title: str = ""


@dataclass
class Fixed:              # already-placed study time (done / locked sessions)
    day: date
    start: int
    end: int
    study: bool = True


@dataclass
class TaskIn:
    id: int
    remaining: int
    deadline: date | None = None
    cutoff: int = DAY     # minute of the deadline day by which work must end (<=0: day before)
    importance: int = 3
    difficulty: int = 3


@dataclass
class Block:
    day: date
    start: int
    end: int
    kind: str             # 'study' | 'break'
    task_id: int | None = None


@dataclass
class Shortage:
    task_id: int
    needed: int
    scheduled: int
    missing: int
    deadline: date | None
    overdue: bool = False


@dataclass
class PlanResult:
    blocks: list
    shortages: list
    suggestions: list
    warnings: list
    strategy: str
    mode: str


def _subtract(ivs, cut):
    cs, ce = cut
    out = []
    for s, e, p in ivs:
        if ce <= s or cs >= e:
            out.append((s, e, p)); continue
        if cs > s: out.append((s, cs, p))
        if ce < e: out.append((ce, e, p))
    return out


def free_intervals(day, windows, prefs, busy=(), fixed=(), now_min=None):
    ivs = [(w.start, w.end, w.preferred) for w in windows if w.weekday == day.weekday() and w.end > w.start]
    cuts = []
    ss, se = prefs.sleep_start, prefs.sleep_end
    if ss != se:
        cuts += [(ss, DAY), (0, se)] if ss > se else [(ss, se)]
    cuts += [(b.start, b.end) for b in busy if b.day == day]
    cuts += [(f.start, f.end) for f in fixed if f.day == day]
    if now_min is not None:
        cuts.append((0, now_min))
    for c in cuts:
        ivs = _subtract(ivs, c)
    return sorted((s, e, p) for s, e, p in ivs if e - s >= 5)


def _capacity(day, ivs, prefs, fixed):
    done = sum(f.end - f.start for f in fixed if f.day == day and f.study)
    room = max(0, prefs.max_daily_min - done)
    free = sum(e - s for s, e, _ in ivs)
    eff = int(free * prefs.session_min / (prefs.session_min + prefs.break_min))
    return min(room, eff), room


def _last_day(t, today, prefs):
    if t.deadline is None:
        return today + timedelta(days=prefs.default_horizon_days - 1), DAY, False
    ld, cut = t.deadline, t.cutoff
    if cut <= 0:
        ld -= timedelta(days=1); cut = DAY
    if prefs.buffer_days and ld - timedelta(days=prefs.buffer_days) >= today:
        ld -= timedelta(days=prefs.buffer_days); cut = DAY
    if ld < today:
        return today, DAY, True
    return ld, cut, False


def _simulate(tasks, windows, prefs, busy, fixed, today, now_min, key):
    if not tasks:
        return [], {}, "spread"
    info = {t.id: _last_day(t, today, prefs) for t in tasks}
    end = max(i[0] for i in info.values())
    days = [today + timedelta(i) for i in range((end - today).days + 1)]
    idx = {d: i for i, d in enumerate(days)}
    free = {d: free_intervals(d, windows, prefs, busy, fixed, now_min if d == today else None) for d in days}
    caps, rooms = {}, {}
    for d in days:
        caps[d], rooms[d] = _capacity(d, free[d], prefs, fixed)
    P = [0]
    for d in days:
        P.append(P[-1] + caps[d])
    def cap_until(t, di):          # usable minutes from day index di through the task's last day/cutoff
        ld, cut, _o = info[t.id]
        li = idx[ld]
        last = caps[ld]
        if cut < DAY:
            fr = sum(max(0, min(e, cut) - s) for s, e, _ in free[ld])
            last = min(rooms[ld], int(fr * prefs.session_min / (prefs.session_min + prefs.break_min)))
        return P[li] - P[di] + last if li >= di else 0

    cum, tight = 0, False
    for t in sorted(tasks, key=lambda t: (info[t.id][0], t.id)):
        cum += t.remaining
        if cum > 0.9 * cap_until(t, 0):
            tight = True; break
    rem = {t.id: t.remaining for t in tasks}
    blocks = []
    for d in days:
        di, room, placed = idx[d], rooms[d], 0
        assigned = defaultdict(int)
        target = {}
        for t in tasks:
            ld = info[t.id][0]
            if rem[t.id] <= 0 or ld < d:
                continue
            if tight:
                target[t.id] = INF
            else:
                until = cap_until(t, di)
                share = ceil5(rem[t.id] * caps[d] / until) if until > 0 else rem[t.id]
                target[t.id] = max(min(prefs.min_session_min, rem[t.id]), share)
        hist = []
        for s, e, _ in sorted(free[d], key=lambda x: (not x[2], x[0])):
            cur, run, last_break = s, 0, None
            while cur < e and placed < room:
                cand = [t for t in tasks if t.id in target and rem[t.id] > 0 and assigned[t.id] < target[t.id]]
                cand.sort(key=lambda t: key(t, info[t.id]))
                if not tight and len(hist) >= 2 and hist[-1] == hist[-2] and len(cand) > 1:
                    cand = [c for c in cand if c.id != hist[-1]] + [c for c in cand if c.id == hist[-1]]
                choice = None
                for t in cand:
                    ld, cut, _o = info[t.id]
                    lim = e if (ld > d or cut >= DAY) else min(e, cut)
                    r5 = floor5(min(prefs.session_min, lim - cur, room - placed))
                    need = rem[t.id]
                    L = need if need <= r5 else (r5 if r5 >= prefs.min_session_min else 0)
                    if L >= 5:
                        choice = (t, L); break
                if not choice:
                    break
                t, L = choice
                blocks.append(Block(d, cur, cur + L, "study", t.id))
                rem[t.id] -= L; assigned[t.id] += L; placed += L
                hist.append(t.id); cur += L; run += 1; last_break = None
                if cur < e:
                    b = prefs.long_break_min if run % prefs.long_break_every == 0 else prefs.break_min
                    be = min(cur + b, e)
                    blocks.append(Block(d, cur, be, "break", None)); last_break = blocks[-1]; cur = be
            if last_break is not None:
                blocks.remove(last_break)
    blocks.sort(key=lambda b: (b.day, b.start))
    return blocks, rem, "tight" if tight else "spread"


def _widen(windows, extra, prefs):
    by = defaultdict(list)
    for w in windows:
        by[w.weekday].append(w)
    out = []
    for ws in by.values():
        ws.sort(key=lambda w: w.start)
        for i, w in enumerate(ws):
            if i == len(ws) - 1:
                lim = prefs.sleep_start if prefs.sleep_start > w.end else DAY
                out.append(replace(w, end=max(w.end, min(w.end + extra, lim))))
            else:
                out.append(w)
    return out


def plan(tasks, windows, prefs=None, busy=(), fixed=(), today=None, now_min=0, suggest=True):
    prefs = prefs or Prefs()
    today = today or date.today()
    tasks = [replace(t, remaining=ceil5(t.remaining)) for t in tasks if t.remaining > 0]
    byid = {t.id: t for t in tasks}
    kd = lambda t, i: (i[0], -t.importance, -t.difficulty, t.id)
    ki = lambda t, i: (-t.importance, i[0], -t.difficulty, t.id)
    best = _simulate(tasks, windows, prefs, busy, fixed, today, now_min, kd)
    strategy = "deadline"
    wsum = lambda rem: sum(byid[i].importance * m for i, m in rem.items() if m > 0)
    if any(m > 0 for m in best[1].values()):
        alt = _simulate(tasks, windows, prefs, busy, fixed, today, now_min, ki)
        if wsum(alt[1]) < wsum(best[1]):
            best, strategy = alt, "importance"
    blocks, rem, mode = best
    shortages, warnings = [], []
    for t in tasks:
        _ld, _c, over = _last_day(t, today, prefs)
        if over:
            warnings.append({"type": "overdue", "task_id": t.id})
        if rem.get(t.id, 0) > 0:
            shortages.append(Shortage(t.id, t.remaining, t.remaining - rem[t.id], rem[t.id], t.deadline, over))
    if tasks and not windows:
        warnings.append({"type": "no_availability"})
    sugg = _suggest(tasks, windows, prefs, busy, fixed, today, now_min, shortages) if (suggest and shortages) else []
    return PlanResult(blocks, shortages, sugg, warnings, strategy, mode)


def _suggest(tasks, windows, prefs, busy, fixed, today, now_min, shortages):
    out, sh_ids = [], [s.task_id for s in shortages]
    byid = {t.id: t for t in tasks}
    run = lambda ts, ws=windows: plan(ts, ws, prefs, busy, fixed, today, now_min, False)
    if not windows:
        out.append({"type": "add_availability"})
    else:
        for extra in (15, 30, 45, 60, 90, 120):
            if not run(tasks, _widen(windows, extra, prefs)).shortages:
                out.append({"type": "extend_availability", "minutes_per_day": extra}); break
    for tid in sh_ids[:5]:
        t = byid[tid]
        if t.deadline is None:
            continue
        for n in range(1, 31):
            nt = [replace(x, deadline=x.deadline + timedelta(days=n)) if x.id == tid else x for x in tasks]
            if not any(s.task_id == tid for s in run(nt).shortages):
                out.append({"type": "extend_deadline", "task_id": tid, "days": n,
                            "new_deadline": (t.deadline + timedelta(days=n)).isoformat()}); break
    cands = sorted((t for t in tasks if t.id not in sh_ids and t.importance <= 3), key=lambda t: (t.importance, -t.remaining))
    removed = []
    for t in cands:
        removed.append(t.id)
        if not run([x for x in tasks if x.id not in removed]).shortages:
            out.append({"type": "defer_tasks", "task_ids": removed[:]}); break
    return out
