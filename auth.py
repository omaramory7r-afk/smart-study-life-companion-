"""Password hashing (scrypt), opaque session tokens, login rate limiting."""
import hashlib, hmac, os, secrets

TOKEN_TTL = 14 * 86400
RESET_TTL = 3600
MAX_FAILS, WINDOW = 5, 900


def hash_password(pw, salt=None):
    salt = salt or os.urandom(16)
    h = hashlib.scrypt(pw.encode(), salt=salt, n=2 ** 14, r=8, p=1, dklen=32)
    return salt.hex() + ":" + h.hex()


def verify_password(pw, stored):
    try:
        salt_hex, h_hex = stored.split(":")
        h = hashlib.scrypt(pw.encode(), salt=bytes.fromhex(salt_hex), n=2 ** 14, r=8, p=1, dklen=32)
        return hmac.compare_digest(h.hex(), h_hex)
    except Exception:
        return False


DUMMY = hash_password("dummy-password-for-timing")


def new_token():
    raw = secrets.token_urlsafe(32)
    return raw, hashlib.sha256(raw.encode()).hexdigest()


def token_hash(raw):
    return hashlib.sha256(raw.encode()).hexdigest()


def too_many_failures(c, key, now):
    n = c.execute("SELECT COUNT(*) FROM attempts WHERE key=? AND ts>?", (key, now - WINDOW)).fetchone()[0]
    return n >= MAX_FAILS


def record_failure(c, key, now):
    c.execute("INSERT INTO attempts(key,ts) VALUES(?,?)", (key, now))
    c.execute("DELETE FROM attempts WHERE ts<?", (now - 2 * WINDOW,))


def clear_failures(c, key):
    c.execute("DELETE FROM attempts WHERE key=?", (key,))
