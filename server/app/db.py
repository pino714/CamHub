"""SQLite 存储层：摄像头、事件、设置。"""
import sqlite3
import threading
import time
from pathlib import Path

CAMERA_FIELDS = ("name", "rtsp_url", "sub_rtsp_url", "onvif_url", "enabled", "record",
                 "motion_enabled", "sensitivity", "ptz_inverted")


class Database:
    def __init__(self, path: str):
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._lock = threading.RLock()
        self._conn = sqlite3.connect(path, check_same_thread=False)
        self._conn.row_factory = sqlite3.Row
        self._conn.execute("PRAGMA journal_mode=WAL")
        self._init_schema()

    def _init_schema(self):
        with self._lock:
            self._conn.executescript(
                """
                CREATE TABLE IF NOT EXISTS cameras (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    rtsp_url TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    record INTEGER NOT NULL DEFAULT 1,
                    motion_enabled INTEGER NOT NULL DEFAULT 1,
                    sensitivity REAL NOT NULL DEFAULT 5.0,
                    created_at REAL NOT NULL
                );
                CREATE TABLE IF NOT EXISTS events (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    camera_id INTEGER NOT NULL,
                    started_at REAL NOT NULL,
                    ended_at REAL,
                    peak_score REAL NOT NULL DEFAULT 0,
                    snapshot TEXT
                );
                CREATE TABLE IF NOT EXISTS settings (
                    key TEXT PRIMARY KEY,
                    value TEXT
                );
                CREATE TABLE IF NOT EXISTS users (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    username TEXT NOT NULL,
                    password_hash TEXT NOT NULL,
                    password_salt TEXT NOT NULL,
                    permissions TEXT NOT NULL DEFAULT '',
                    camera_ids TEXT NOT NULL DEFAULT '*',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at REAL NOT NULL,
                    last_login REAL NOT NULL DEFAULT 0
                );
                CREATE UNIQUE INDEX IF NOT EXISTS idx_users_name ON users(username COLLATE NOCASE);
                CREATE TABLE IF NOT EXISTS auth_tokens (
                    token_hash TEXT PRIMARY KEY,
                    kind TEXT NOT NULL,
                    expires_at REAL NOT NULL
                );
                CREATE INDEX IF NOT EXISTS idx_auth_tokens_kind ON auth_tokens(kind);
                CREATE TABLE IF NOT EXISTS audit_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts REAL NOT NULL,
                    actor TEXT NOT NULL DEFAULT 'admin',
                    action TEXT NOT NULL,
                    detail TEXT,
                    ip TEXT,
                    ua TEXT,
                    ok INTEGER NOT NULL DEFAULT 1
                );
                CREATE INDEX IF NOT EXISTS idx_audit_ts ON audit_log(ts DESC);
                CREATE TABLE IF NOT EXISTS notifications (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    ts REAL NOT NULL,
                    kind TEXT NOT NULL,
                    camera_id INTEGER,
                    camera_name TEXT NOT NULL DEFAULT '',
                    event_id INTEGER NOT NULL DEFAULT 0,
                    title TEXT NOT NULL,
                    body TEXT NOT NULL DEFAULT '',
                    snapshot_url TEXT NOT NULL DEFAULT ''
                );
                CREATE INDEX IF NOT EXISTS idx_notifications_ts ON notifications(ts DESC);
                CREATE TABLE IF NOT EXISTS recording_meta (
                    file TEXT PRIMARY KEY,
                    duration REAL NOT NULL DEFAULT 0,
                    created_at REAL NOT NULL DEFAULT 0
                );
                """
            )
            # 兼容旧库：给 auth_tokens 补齐会话元信息字段
            cols = {row[1] for row in self._conn.execute("PRAGMA table_info(auth_tokens)").fetchall()}
            for name, ddl in (
                ("created_at", "REAL NOT NULL DEFAULT 0"),
                ("last_seen", "REAL NOT NULL DEFAULT 0"),
                ("ip", "TEXT NOT NULL DEFAULT ''"),
                ("ua", "TEXT NOT NULL DEFAULT ''"),
                ("label", "TEXT NOT NULL DEFAULT ''"),
                ("username", "TEXT NOT NULL DEFAULT 'admin'"),
            ):
                if name not in cols:
                    self._conn.execute(f"ALTER TABLE auth_tokens ADD COLUMN {name} {ddl}")
            # 兼容旧库：cameras 增加子码流地址、手动 ONVIF 设备服务地址、倒装安装（云台反向）
            ccols = {row[1] for row in self._conn.execute("PRAGMA table_info(cameras)").fetchall()}
            for cname, cddl in (
                ("sub_rtsp_url", "TEXT NOT NULL DEFAULT ''"),
                ("onvif_url", "TEXT NOT NULL DEFAULT ''"),
                ("ptz_inverted", "INTEGER NOT NULL DEFAULT 0"),
            ):
                if cname not in ccols:
                    self._conn.execute(f"ALTER TABLE cameras ADD COLUMN {cname} {cddl}")
            # 兼容旧库：users 增加摄像头范围字段（'*'=全部，''=无，其余为逗号分隔 ID）
            ucols = {row[1] for row in self._conn.execute("PRAGMA table_info(users)").fetchall()}
            if "camera_ids" not in ucols:
                self._conn.execute("ALTER TABLE users ADD COLUMN camera_ids TEXT NOT NULL DEFAULT '*'")
            # 兼容单管理员旧库：把 settings 里的 admin 密码迁移为 admin 账户
            try:
                has_admin = self._conn.execute(
                    "SELECT 1 FROM users WHERE username='admin' COLLATE NOCASE"
                ).fetchone()
                if not has_admin:
                    h = self._conn.execute("SELECT value FROM settings WHERE key='admin_pw_hash'").fetchone()
                    sl = self._conn.execute("SELECT value FROM settings WHERE key='admin_pw_salt'").fetchone()
                    if h and sl and h[0] and sl[0]:
                        self._conn.execute(
                            "INSERT INTO users (username, password_hash, password_salt, permissions, enabled, created_at)"
                            " VALUES ('admin',?,?,?,1,?)",
                            (h[0], sl[0], "live,playback,ptz,cameras,settings,users", time.time()),
                        )
            except Exception:
                pass
            self._conn.commit()

    # ---------- 账户（多用户 + 权限） ----------
    def list_users(self):
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM users ORDER BY id"
            ).fetchall()
        return [dict(r) for r in rows]

    def get_user_by_name(self, username: str):
        u = (username or "").strip()
        if not u:
            return None
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM users WHERE username=? COLLATE NOCASE", (u,)
            ).fetchone()
        return dict(row) if row else None

    def get_user(self, uid: int):
        with self._lock:
            row = self._conn.execute("SELECT * FROM users WHERE id=?", (uid,)).fetchone()
        return dict(row) if row else None

    def add_user(self, username: str, password_hash: str, password_salt: str,
                 permissions: str = "", enabled: bool = True, camera_ids: str = "*"):
        with self._lock:
            cur = self._conn.execute(
                "INSERT INTO users (username, password_hash, password_salt, permissions, camera_ids, enabled, created_at)"
                " VALUES (?,?,?,?,?,?,?)",
                (username.strip(), password_hash, password_salt, permissions, camera_ids, int(bool(enabled)), time.time()),
            )
            self._conn.commit()
            uid = cur.lastrowid
        return self.get_user(uid)

    def update_user(self, uid: int, fields: dict):
        allowed = ("password_hash", "password_salt", "permissions", "camera_ids", "enabled")
        keys = [k for k in fields if k in allowed]
        if not keys:
            return self.get_user(uid)
        vals = []
        for k in keys:
            v = fields[k]
            if k == "enabled":
                v = int(bool(v))
            vals.append(v)
        sql = "UPDATE users SET " + ", ".join(f"{k}=?" for k in keys) + " WHERE id=?"
        with self._lock:
            self._conn.execute(sql, (*vals, uid))
            self._conn.commit()
        return self.get_user(uid)

    def delete_user(self, uid: int):
        with self._lock:
            self._conn.execute("DELETE FROM users WHERE id=?", (uid,))
            self._conn.commit()

    def touch_user_login(self, uid: int):
        with self._lock:
            self._conn.execute("UPDATE users SET last_login=? WHERE id=?", (time.time(), uid))
            self._conn.commit()

    # ---------- cameras ----------
    def list_cameras(self):
        with self._lock:
            rows = self._conn.execute("SELECT * FROM cameras ORDER BY id").fetchall()
        return [dict(r) for r in rows]

    def get_camera(self, cid: int):
        with self._lock:
            row = self._conn.execute("SELECT * FROM cameras WHERE id=?", (cid,)).fetchone()
        return dict(row) if row else None

    def add_camera(self, name, rtsp_url, enabled=True, record=True, motion_enabled=True, sensitivity=5.0,
                   sub_rtsp_url="", onvif_url="", ptz_inverted=False):
        with self._lock:
            cur = self._conn.execute(
                "INSERT INTO cameras (name, rtsp_url, sub_rtsp_url, onvif_url, enabled, record, motion_enabled,"
                " sensitivity, ptz_inverted, created_at) VALUES (?,?,?,?,?,?,?,?,?,?)",
                (name, rtsp_url, sub_rtsp_url or "", onvif_url or "", int(enabled), int(record),
                 int(motion_enabled), float(sensitivity), int(bool(ptz_inverted)), time.time()),
            )
            self._conn.commit()
            cid = cur.lastrowid
        return self.get_camera(cid)

    def update_camera(self, cid: int, fields: dict):
        keys = [k for k in fields if k in CAMERA_FIELDS]
        if not keys:
            return self.get_camera(cid)
        vals = []
        for k in keys:
            v = fields[k]
            if k in ("enabled", "record", "motion_enabled", "ptz_inverted"):
                v = int(bool(v))
            elif k == "sensitivity":
                v = float(v)
            vals.append(v)
        sql = "UPDATE cameras SET " + ", ".join(f"{k}=?" for k in keys) + " WHERE id=?"
        with self._lock:
            self._conn.execute(sql, (*vals, cid))
            self._conn.commit()
        return self.get_camera(cid)

    def delete_camera(self, cid: int):
        with self._lock:
            self._conn.execute("DELETE FROM cameras WHERE id=?", (cid,))
            self._conn.execute("DELETE FROM events WHERE camera_id=?", (cid,))
            self._conn.commit()

    # ---------- events ----------
    def start_event(self, camera_id: int, ts: float):
        with self._lock:
            cur = self._conn.execute(
                "INSERT INTO events (camera_id, started_at, peak_score) VALUES (?,?,0)", (camera_id, ts)
            )
            self._conn.commit()
            return cur.lastrowid

    def set_event_snapshot(self, event_id: int, snapshot: str):
        with self._lock:
            self._conn.execute("UPDATE events SET snapshot=? WHERE id=?", (snapshot, event_id))
            self._conn.commit()

    def end_event(self, event_id: int, ended_at: float, peak_score: float):
        with self._lock:
            self._conn.execute(
                "UPDATE events SET ended_at=?, peak_score=? WHERE id=?", (ended_at, peak_score, event_id)
            )
            self._conn.commit()

    def list_events(self, camera_id=None, limit=100):
        sql = (
            "SELECT e.*, c.name AS camera_name FROM events e"
            " LEFT JOIN cameras c ON c.id = e.camera_id"
        )
        args = []
        if camera_id:
            sql += " WHERE e.camera_id=?"
            args.append(camera_id)
        sql += " ORDER BY e.started_at DESC LIMIT ?"
        args.append(limit)
        with self._lock:
            rows = self._conn.execute(sql, args).fetchall()
        return [dict(r) for r in rows]

    def get_event(self, event_id: int):
        with self._lock:
            row = self._conn.execute(
                "SELECT e.*, c.name AS camera_name FROM events e"
                " LEFT JOIN cameras c ON c.id = e.camera_id WHERE e.id=?",
                (event_id,),
            ).fetchone()
        return dict(row) if row else None

    # ---------- 通知 ----------
    def add_notification(self, kind: str, title: str, body: str = "", camera_id=None,
                         camera_name: str = "", event_id: int = 0, snapshot_url: str = ""):
        with self._lock:
            cur = self._conn.execute(
                "INSERT INTO notifications (ts, kind, camera_id, camera_name, event_id, title, body, snapshot_url)"
                " VALUES (?,?,?,?,?,?,?,?)",
                (time.time(), kind, camera_id, camera_name or "", int(event_id or 0), title, body or "", snapshot_url or ""),
            )
            nid = cur.lastrowid
            # 只保留最近 2000 条，避免长期运行把数据库撑大
            self._conn.execute(
                "DELETE FROM notifications WHERE id <= (SELECT COALESCE(MAX(id), 0) - 2000 FROM notifications)"
            )
            self._conn.commit()
            return nid

    def list_notifications(self, after_id: int = 0, limit: int = 50):
        with self._lock:
            rows = self._conn.execute(
                "SELECT * FROM notifications WHERE id > ? ORDER BY id ASC LIMIT ?",
                (int(after_id), int(limit)),
            ).fetchall()
        return [dict(r) for r in rows]

    def latest_notification_id(self) -> int:
        with self._lock:
            row = self._conn.execute("SELECT COALESCE(MAX(id), 0) FROM notifications").fetchone()
        return int(row[0] or 0)

    def clear_notifications(self):
        with self._lock:
            self._conn.execute("DELETE FROM notifications")
            self._conn.commit()

    # ---------- settings ----------
    def get_setting(self, key: str, default=None):
        with self._lock:
            row = self._conn.execute("SELECT value FROM settings WHERE key=?", (key,)).fetchone()
        if row is None or row["value"] is None:
            return default
        return row["value"]

    def set_setting(self, key: str, value):
        with self._lock:
            self._conn.execute(
                "INSERT INTO settings (key, value) VALUES (?, ?)"
                " ON CONFLICT(key) DO UPDATE SET value=excluded.value",
                (key, str(value)),
            )
            self._conn.commit()

    # ---------- 录像时长元数据（仅移动侦测拼接片段等变长录像） ----------
    def set_recording_meta(self, filename: str, duration: float):
        with self._lock:
            self._conn.execute(
                "INSERT INTO recording_meta (file, duration, created_at) VALUES (?,?,?)"
                " ON CONFLICT(file) DO UPDATE SET duration=excluded.duration, created_at=excluded.created_at",
                (filename, float(duration), time.time()),
            )
            self._conn.commit()

    def get_recording_meta(self, filename: str):
        with self._lock:
            row = self._conn.execute(
                "SELECT duration FROM recording_meta WHERE file=?", (filename,)
            ).fetchone()
        return float(row["duration"]) if row and row["duration"] else None

    # ---------- auth tokens（登录会话 / 回放令牌，持久化以支持容器重启后保持登录） ----------
    def save_token(self, kind: str, token_hash: str, expires_at: float,
                   ip: str = "", ua: str = "", label: str = "", username: str = "admin"):
        with self._lock:
            now = time.time()
            self._conn.execute("DELETE FROM auth_tokens WHERE expires_at < ?", (now,))
            self._conn.execute(
                "INSERT INTO auth_tokens (token_hash, kind, expires_at, created_at, last_seen, ip, ua, label, username)"
                " VALUES (?,?,?,?,?,?,?,?,?)"
                " ON CONFLICT(token_hash) DO UPDATE SET kind=excluded.kind, expires_at=excluded.expires_at,"
                " last_seen=excluded.last_seen, ip=excluded.ip, ua=excluded.ua, label=excluded.label,"
                " username=excluded.username",
                (token_hash, kind, expires_at, now, now, ip or "", (ua or "")[:300], (label or "")[:80],
                 username or "admin"),
            )
            self._conn.commit()

    def delete_tokens_for_user(self, username: str):
        with self._lock:
            cur = self._conn.execute(
                "DELETE FROM auth_tokens WHERE username=? COLLATE NOCASE", ((username or "").strip(),)
            )
            self._conn.commit()
            return cur.rowcount or 0

    def list_tokens(self, kind: str):
        now = time.time()
        with self._lock:
            self._conn.execute("DELETE FROM auth_tokens WHERE expires_at < ?", (now,))
            self._conn.commit()
            rows = self._conn.execute(
                "SELECT * FROM auth_tokens WHERE kind=? ORDER BY last_seen DESC, created_at DESC", (kind,)
            ).fetchall()
        return [dict(r) for r in rows]

    def touch_token(self, kind: str, token_hash: str, min_interval: float = 60.0):
        now = time.time()
        with self._lock:
            row = self._conn.execute(
                "SELECT last_seen FROM auth_tokens WHERE token_hash=? AND kind=?", (token_hash, kind)
            ).fetchone()
            if row is None:
                return
            if now - float(row["last_seen"] or 0) >= min_interval:
                self._conn.execute(
                    "UPDATE auth_tokens SET last_seen=? WHERE token_hash=? AND kind=?", (now, token_hash, kind)
                )
                self._conn.commit()

    def revoke_token_prefix(self, kind: str, sid: str) -> int:
        sid = (sid or "").strip()
        if not sid:
            return 0
        with self._lock:
            cur = self._conn.execute(
                "DELETE FROM auth_tokens WHERE kind=? AND token_hash LIKE ?", (kind, sid + "%")
            )
            self._conn.commit()
            return cur.rowcount or 0

    def revoke_other_tokens(self, kind: str, keep_hash: str) -> int:
        with self._lock:
            cur = self._conn.execute(
                "DELETE FROM auth_tokens WHERE kind=? AND token_hash<>?", (kind, keep_hash)
            )
            self._conn.commit()
            return cur.rowcount or 0

    # ---------- 操作审计日志 ----------
    def add_audit(self, action: str, detail: str = "", ip: str = "", ua: str = "", ok: bool = True,
                  actor: str = "admin"):
        now = time.time()
        with self._lock:
            self._conn.execute(
                "INSERT INTO audit_log (ts, actor, action, detail, ip, ua, ok) VALUES (?,?,?,?,?,?,?)",
                (now, (actor or "admin")[:64], action[:64], (detail or "")[:500], (ip or "")[:64],
                 (ua or "")[:300], int(bool(ok))),
            )
            # 控制日志体积：最多保留最近 10000 条
            self._conn.execute(
                "DELETE FROM audit_log WHERE id < (SELECT COALESCE(MAX(id), 0) - 10000 FROM audit_log)"
            )
            self._conn.commit()

    def list_audit(self, limit: int = 100, action: str = "", q: str = ""):
        limit = max(1, min(1000, int(limit)))
        sql = "SELECT * FROM audit_log WHERE 1=1"
        args = []
        if action:
            sql += " AND action=?"
            args.append(action)
        if q:
            sql += " AND (detail LIKE ? OR ip LIKE ? OR ua LIKE ? OR action LIKE ? OR actor LIKE ?)"
            like = "%" + q + "%"
            args.extend([like, like, like, like, like])
        sql += " ORDER BY ts DESC, id DESC LIMIT ?"
        args.append(limit)
        with self._lock:
            rows = self._conn.execute(sql, args).fetchall()
        return [dict(r) for r in rows]

    def get_token(self, kind: str, token_hash: str):
        with self._lock:
            row = self._conn.execute(
                "SELECT * FROM auth_tokens WHERE token_hash=? AND kind=?",
                (token_hash, kind),
            ).fetchone()
            if row is None:
                return None
            exp = float(row["expires_at"])
            if exp < time.time():
                self._conn.execute("DELETE FROM auth_tokens WHERE token_hash=?", (token_hash,))
                self._conn.commit()
                return None
            return dict(row)

    def get_token_expiry(self, kind: str, token_hash: str):
        row = self.get_token(kind, token_hash)
        return float(row["expires_at"]) if row else None

    def delete_token(self, kind: str, token_hash: str):
        with self._lock:
            self._conn.execute(
                "DELETE FROM auth_tokens WHERE token_hash=? AND kind=?", (token_hash, kind)
            )
            self._conn.commit()

    def clear_tokens(self, kind: str | None = None):
        with self._lock:
            if kind:
                self._conn.execute("DELETE FROM auth_tokens WHERE kind=?", (kind,))
            else:
                self._conn.execute("DELETE FROM auth_tokens")
            self._conn.commit()
