"""SQLite persistence (one connection per request, WAL, foreign keys on)."""
import sqlite3
from contextlib import contextmanager

SCHEMA = """
CREATE TABLE IF NOT EXISTS users(id INTEGER PRIMARY KEY, email TEXT UNIQUE NOT NULL, pw TEXT NOT NULL,
  name TEXT NOT NULL DEFAULT '', tz TEXT NOT NULL DEFAULT 'UTC', created INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS auth_tokens(hash TEXT PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE, expires INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS reset_tokens(hash TEXT PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE, expires INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS attempts(key TEXT NOT NULL, ts INTEGER NOT NULL);
CREATE INDEX IF NOT EXISTS ix_attempts ON attempts(key, ts);
CREATE TABLE IF NOT EXISTS outbox(id INTEGER PRIMARY KEY, user_id INTEGER REFERENCES users(id) ON DELETE CASCADE,
  to_addr TEXT, subject TEXT, body TEXT, created INTEGER);
CREATE TABLE IF NOT EXISTS subjects(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  name TEXT NOT NULL, difficulty INTEGER NOT NULL DEFAULT 3);
CREATE TABLE IF NOT EXISTS tasks(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  subject_id INTEGER REFERENCES subjects(id) ON DELETE SET NULL, title TEXT NOT NULL, kind TEXT NOT NULL DEFAULT 'task',
  estimated_min INTEGER NOT NULL, done_min INTEGER NOT NULL DEFAULT 0, deadline TEXT, cutoff_min INTEGER NOT NULL DEFAULT 1440,
  importance INTEGER NOT NULL DEFAULT 3, difficulty INTEGER NOT NULL DEFAULT 3, status TEXT NOT NULL DEFAULT 'open',
  exam_id INTEGER, created INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS availability(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  weekday INTEGER NOT NULL, start_min INTEGER NOT NULL, end_min INTEGER NOT NULL, preferred INTEGER NOT NULL DEFAULT 0);
CREATE TABLE IF NOT EXISTS events(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  title TEXT NOT NULL, day TEXT NOT NULL, start_min INTEGER NOT NULL, end_min INTEGER NOT NULL);
CREATE TABLE IF NOT EXISTS exams(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  subject_id INTEGER REFERENCES subjects(id) ON DELETE SET NULL, title TEXT NOT NULL, day TEXT NOT NULL,
  start_min INTEGER, duration_min INTEGER NOT NULL DEFAULT 120, prep_min INTEGER NOT NULL, task_id INTEGER);
CREATE TABLE IF NOT EXISTS prefs(user_id INTEGER PRIMARY KEY REFERENCES users(id) ON DELETE CASCADE,
  sleep_start INTEGER, sleep_end INTEGER, session_min INTEGER, min_session_min INTEGER, break_min INTEGER,
  long_break_min INTEGER, long_break_every INTEGER, max_daily_min INTEGER, buffer_days INTEGER, default_horizon_days INTEGER);
CREATE TABLE IF NOT EXISTS plan(id INTEGER PRIMARY KEY, user_id INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
  task_id INTEGER REFERENCES tasks(id) ON DELETE CASCADE, day TEXT NOT NULL, start_min INTEGER NOT NULL, end_min INTEGER NOT NULL,
  kind TEXT NOT NULL, status TEXT NOT NULL DEFAULT 'planned', done_min INTEGER NOT NULL DEFAULT 0, locked INTEGER NOT NULL DEFAULT 0);
CREATE INDEX IF NOT EXISTS ix_plan ON plan(user_id, day);
"""


class DB:
    def __init__(self, path):
        self.path = path
        with self.conn() as c:
            c.executescript(SCHEMA)

    @contextmanager
    def conn(self):
        c = sqlite3.connect(self.path, timeout=10)
        c.row_factory = sqlite3.Row
        c.execute("PRAGMA foreign_keys=ON")
        c.execute("PRAGMA journal_mode=WAL")
        try:
            yield c
            c.commit()
        except BaseException:
            c.rollback()
            raise
        finally:
            c.close()
