"""CamHub 后端：REST API + 单页前端。"""
import asyncio
import base64
import hashlib
import hmac
import io
import ipaddress
import json
import os
import re
import secrets
import shutil
import subprocess
import tempfile
import threading
import time
from contextlib import asynccontextmanager
from pathlib import Path
from urllib.parse import quote, urlparse

from starlette.background import BackgroundTask

from fastapi import FastAPI, HTTPException, Request, Response
from fastapi.responses import FileResponse, JSONResponse, StreamingResponse
from PIL import Image
from pydantic import BaseModel, Field

from .db import Database
from .manager import (
    CameraManager,
    CONFIG_DIR,
    PREVIEW_DIR,
    RECORDINGS_DIR,
    SNAPSHOT_DIR,
    LOG_DIR,
    NOTIFY_TYPES,
    NOTIFY_SENSITIVITY,
    LEGACY_SEGMENT_SECONDS,
    mask_url,
)
from .onvif import (discover_onvif, normalize_onvif_url, ptz_move, ptz_get_position,
                    ptz_goto_position, ptz_home, ptz_tilt_bottom)
from .tplink import (lens_mask as tplink_lens_mask, lens_mask_state as tplink_lens_mask_state,
                     TplinkError, TplinkUnavailable, TplinkUnsupported)

APP_VERSION = "1.13.0"
STATIC_DIR = Path(__file__).parent / "static"
DB_PATH = str(CONFIG_DIR / "camhub.db")
WEB_USER = os.environ.get("WEB_USER", "").strip()
WEB_PASS = os.environ.get("WEB_PASS", "").strip()

db = Database(DB_PATH)
manager = CameraManager(db)


@asynccontextmanager
async def lifespan(_app: FastAPI):
    manager.start()
    yield
    manager.stop()


app = FastAPI(title="CamHub", version=APP_VERSION, lifespan=lifespan,
              docs_url=None, redoc_url=None, openapi_url=None)


# ---------------- optional HTTP Basic auth ----------------
@app.middleware("http")
async def basic_auth(request: Request, call_next):
    if WEB_USER and request.url.path != "/api/health":
        auth = request.headers.get("authorization", "")
        ok = False
        if auth.startswith("Basic "):
            try:
                raw = base64.b64decode(auth[6:]).decode("utf-8", "ignore")
                u, _, p = raw.partition(":")
                ok = secrets.compare_digest(u, WEB_USER) and secrets.compare_digest(p, WEB_PASS)
            except Exception:  # noqa: BLE001
                ok = False
        if not ok:
            return Response(status_code=401, headers={"WWW-Authenticate": 'Basic realm="CamHub"'})
    return await call_next(request)


# ---------------- 登录认证（多账户 + 权限） ----------------
COOKIE_NAME = "camhub_session"
SESSION_TTL = 30 * 24 * 3600
PBKDF2_ROUNDS = 240_000
ADMIN_USER = "admin"
PERM_LABELS = {
    "live": "查看实时预览",
    "playback": "查看录像回放",
    "ptz": "云台控制",
    "cameras": "摄像头管理",
    "settings": "系统设置与审计",
    "users": "账户管理",
}
ALL_PERMS = list(PERM_LABELS.keys())
ALL_PERMS_CSV = ",".join(ALL_PERMS)

COOKIE_SECURE = os.environ.get("COOKIE_SECURE", "0").strip().lower() in ("1", "true", "yes", "on")
# 反向代理场景：只有来自这些地址的 X-Forwarded-For 才会被信任（逗号分隔 IP/CIDR，如 192.168.1.0/24,172.17.0.0/16）
_trusted_proxy_nets = []
for _item in os.environ.get("TRUSTED_PROXIES", "").replace(";", ",").split(","):
    _item = _item.strip()
    if not _item:
        continue
    try:
        _trusted_proxy_nets.append(ipaddress.ip_network(_item, strict=False))
    except ValueError:
        pass


def _token_hash(tok: str) -> str:
    return hashlib.sha256(tok.encode("utf-8")).hexdigest()


# ---- 登录/解锁失败限流（同一来源 IP：1 分钟内失败 5 次，锁定 5 分钟） ----
_rate_lock = threading.Lock()
_rate_state: dict[str, dict] = {}
RATE_MAX_FAILS = 5
RATE_WINDOW = 60.0
RATE_BLOCK_SECONDS = 300.0


def _rate_blocked(key: str) -> int:
    now = time.time()
    with _rate_lock:
        st = _rate_state.get(key)
        if not st:
            return 0
        if st.get("blocked_until", 0) > now:
            return int(st["blocked_until"] - now) + 1
        if st.get("blocked_until"):
            _rate_state.pop(key, None)
            return 0
        fails = [t for t in st.get("fails", []) if now - t < RATE_WINDOW]
        if not fails:
            _rate_state.pop(key, None)
            return 0
        st["fails"] = fails
        return 0


def _rate_fail(key: str):
    now = time.time()
    with _rate_lock:
        st = _rate_state.setdefault(key, {"fails": [], "blocked_until": 0.0})
        st["fails"] = [t for t in st.get("fails", []) if now - t < RATE_WINDOW]
        st["fails"].append(now)
        if len(st["fails"]) >= RATE_MAX_FAILS:
            st["blocked_until"] = now + RATE_BLOCK_SECONDS
            st["fails"] = []


def _rate_success(key: str):
    with _rate_lock:
        _rate_state.pop(key, None)


def _pw_hash(password: str, salt: bytes) -> str:
    return hashlib.pbkdf2_hmac("sha256", password.encode("utf-8"), salt, PBKDF2_ROUNDS).hex()


def _parse_perms(raw) -> list[str]:
    out: list[str] = []
    for p in str(raw or "").replace(";", ",").split(","):
        p = p.strip()
        if p in PERM_LABELS and p not in out:
            out.append(p)
    return out


def _user_perms(user: dict | None) -> list[str]:
    return _parse_perms(user.get("permissions") if user else "")


def _user_cam_scope(user: dict | None):
    """返回账户可访问的摄像头 ID 集合；None 表示全部摄像头（管理员或 '*'）。"""
    if not user:
        return set()
    if (user.get("username") or "").lower() == ADMIN_USER.lower():
        return None
    raw = str(user.get("camera_ids") if user.get("camera_ids") is not None else "*").strip()
    if raw == "*":
        return None
    if not raw:
        return set()
    out = set()
    for part in raw.split(","):
        part = part.strip()
        if part.isdigit():
            out.add(int(part))
    return out


def _cam_allowed(user: dict | None, cid: int) -> bool:
    scope = _user_cam_scope(user)
    return scope is None or int(cid) in scope


def _require_cam(user: dict | None, cid: int):
    if not _cam_allowed(user, cid):
        raise HTTPException(403, "当前账户没有该摄像头的访问权限")


def _scope_public(user: dict | None) -> dict:
    scope = _user_cam_scope(user)
    if scope is None:
        return {"all_cameras": True, "camera_ids": []}
    return {"all_cameras": False, "camera_ids": sorted(scope)}


def _scope_csv(all_cameras, camera_ids, existing_ids: set[int]) -> str:
    if all_cameras:
        return "*"
    if not camera_ids:
        return ""
    clean = sorted({int(x) for x in camera_ids if int(x) in existing_ids})
    return ",".join(str(x) for x in clean)


def _auth_configured() -> bool:
    try:
        return db.get_user_by_name(ADMIN_USER) is not None
    except Exception:  # noqa: BLE001
        return False


def _verify_user_password(user: dict | None, password: str) -> bool:
    if not user:
        return False
    h = user.get("password_hash") or ""
    sl = user.get("password_salt") or ""
    if not h or not sl:
        return False
    try:
        calc = _pw_hash(password, bytes.fromhex(sl))
    except ValueError:
        return False
    return hmac.compare_digest(calc, h)


def _ua_label(ua: str) -> str:
    u = (ua or "").lower()
    if "camhub-android" in u or "okhttp" in u or "dalvik" in u:
        return "CamHub 安卓 App"
    if "iphone" in u:
        return "iPhone 浏览器"
    if "ipad" in u:
        return "iPad 浏览器"
    if "android" in u:
        return "安卓浏览器"
    if "windows" in u:
        return "Windows 浏览器"
    if "macintosh" in u or "mac os" in u:
        return "Mac 浏览器"
    return "浏览器/客户端"


def _audit(request: Request | None, action: str, detail: str = "", ok: bool = True):
    try:
        ip = _client_ip(request) if request is not None else ""
        ua = request.headers.get("user-agent", "") if request is not None else ""
        actor = "admin"
        if request is not None:
            try:
                actor = getattr(request.state, "actor", "") or ""
                if not actor:
                    u = getattr(request.state, "user", None)
                    actor = (u or {}).get("username") or "admin"
            except Exception:  # noqa: BLE001
                actor = "admin"
        db.add_audit(action, detail, ip, ua, ok, actor=actor)
    except Exception:  # noqa: BLE001
        pass


def _new_session(request: Request | None = None, username: str = ADMIN_USER) -> str:
    tok = secrets.token_urlsafe(32)
    ua = request.headers.get("user-agent", "") if request is not None else ""
    db.save_token("session", _token_hash(tok), time.time() + SESSION_TTL,
                  ip=_client_ip(request) if request is not None else "", ua=ua, label=_ua_label(ua),
                  username=username or ADMIN_USER)
    return tok


def _session_hash(request: Request) -> str:
    tok = request.cookies.get(COOKIE_NAME)
    return _token_hash(tok) if tok else ""


def _session_user(request: Request) -> dict | None:
    tok = request.cookies.get(COOKIE_NAME)
    if not tok:
        return None
    row = db.get_token("session", _token_hash(tok))
    if not row:
        return None
    user = db.get_user_by_name(row.get("username") or ADMIN_USER)
    if not user or not int(user.get("enabled") or 0):
        return None
    return user


def _session_valid(request: Request) -> bool:
    return _session_user(request) is not None


def _public_user(user: dict | None) -> dict:
    if not user:
        return {"user": ADMIN_USER, "permissions": [], "all_cameras": True, "camera_ids": []}
    out = {"user": user.get("username") or ADMIN_USER, "permissions": _user_perms(user)}
    out.update(_scope_public(user))
    return out


# ---------------- 回放密码（独立于登录密码，打开回放前需验证） ----------------
PLAY_COOKIE_NAME = "camhub_play"
PLAY_TOKEN_TTL = 12 * 3600
PLAY_HEADER = "x-playback-token"



def _play_pw_configured() -> bool:
    return bool(db.get_setting("play_pw_hash")) and bool(db.get_setting("play_pw_salt"))


def _verify_play_password(password: str) -> bool:
    h = db.get_setting("play_pw_hash")
    s = db.get_setting("play_pw_salt")
    if not h or not s:
        return False
    try:
        calc = _pw_hash(password, bytes.fromhex(s))
    except ValueError:
        return False
    return hmac.compare_digest(calc, h)


def _new_play_token(request: Request | None = None, username: str = ADMIN_USER) -> str:
    tok = secrets.token_urlsafe(32)
    ua = request.headers.get("user-agent", "") if request is not None else ""
    db.save_token("play", _token_hash(tok), time.time() + PLAY_TOKEN_TTL,
                  ip=_client_ip(request) if request is not None else "", ua=ua, label=_ua_label(ua),
                  username=username or ADMIN_USER)
    return tok


def _play_token_valid(tok: str | None, username: str | None = None) -> bool:
    if not tok:
        return False
    row = db.get_token("play", _token_hash(tok))
    if not row:
        return False
    if username and (row.get("username") or "").lower() != username.lower():
        return False
    return True


def _request_play_token(request: Request) -> str:
    return (request.headers.get(PLAY_HEADER) or request.cookies.get(PLAY_COOKIE_NAME) or "").strip()


def _play_unlocked(request: Request, username: str | None = None) -> bool:
    if username is None:
        u = getattr(request.state, "user", None) if hasattr(request, "state") else None
        username = (u or {}).get("username")
    return _play_token_valid(_request_play_token(request), username)


def _clear_play_tokens():
    db.clear_tokens("play")


def _client_ip(request: Request) -> str:
    peer = request.client.host if request.client else ""
    if _trusted_proxy_nets:
        try:
            peer_ip = ipaddress.ip_address(peer.strip())
            trusted = any(peer_ip in net for net in _trusted_proxy_nets)
        except ValueError:
            trusted = False
        if trusted:
            xff = request.headers.get("x-forwarded-for", "")
            if xff:
                for part in xff.split(","):
                    part = part.strip()
                    try:
                        ipaddress.ip_address(part)
                        return part
                    except ValueError:
                        continue
    return peer


def _is_internal_ip(host: str) -> bool:
    """内网判断：回环 / 私有地址 / 链路本地 / 100.64.0.0/10（运营商级 NAT 内网）。"""
    try:
        ip = ipaddress.ip_address((host or "").strip())
    except ValueError:
        return False
    if isinstance(ip, ipaddress.IPv6Address) and ip.ipv4_mapped is not None:
        ip = ip.ipv4_mapped
    if ip.is_loopback or ip.is_private or ip.is_link_local or ip.is_unspecified:
        return True
    if ip.version == 4 and ip in ipaddress.ip_network("100.64.0.0/10"):
        return True
    return False


def _request_internal(request: Request) -> bool:
    return _is_internal_ip(_client_ip(request))


PUBLIC_API_PATHS = {"/api/health", "/api/auth/status", "/api/auth/login", "/api/auth/setup"}


@app.middleware("http")
async def auth_gate(request: Request, call_next):
    path = request.url.path
    if not path.startswith("/api/") or path in PUBLIC_API_PATHS:
        return await call_next(request)
    user = _session_user(request)
    if user is None:
        return JSONResponse({"detail": "未登录或登录已过期，请重新登录"}, status_code=401)
    request.state.user = user
    perms = set(_user_perms(user))
    username = user.get("username") or ADMIN_USER
    db.touch_token("session", _session_hash(request))

    method = request.method.upper()
    need = None
    any_of = None
    if path.startswith("/api/users"):
        need = "users"
    elif path in ("/api/auth/sessions", "/api/auth/sessions/revoke", "/api/audit"):
        need = "settings"
    elif path.startswith("/api/settings") or path == "/api/notify/test":
        need = "settings"
    elif path.startswith("/api/notifications"):
        any_of = {"live", "playback"}
    elif path == "/api/playback/set-password":
        need = "settings"
    elif path == "/api/playback/unlock":
        need = "playback"
    elif path.startswith("/api/events"):
        any_of = {"live", "playback"}
    elif path.startswith("/api/recordings"):
        need = "playback"
    elif path == "/api/discover":
        need = "cameras"
    elif path.startswith("/api/cameras"):
        if path.endswith("/ptz") or path.endswith("/privacy-mask"):
            need = "ptz"
        elif method in ("POST", "PUT", "DELETE") or path.endswith("/log"):
            need = "cameras"
        elif path.endswith("/frame.jpg") or path.endswith("/preview.jpg") \
                or path.endswith("/stream.mjpg") or path.endswith("/live/fmp4"):
            need = "live"
    if need and need not in perms:
        return JSONResponse({"detail": f"当前账户没有「{PERM_LABELS.get(need, need)}」权限"}, status_code=403)
    if any_of and not (any_of & perms):
        labels = " / ".join(PERM_LABELS.get(p, p) for p in ("live", "playback") if p in any_of)
        return JSONResponse({"detail": f"当前账户没有「{labels}」权限"}, status_code=403)

    # 录像回放相关接口需要先验证「回放密码」（令牌与账户绑定）
    if path == "/api/recordings" or path.startswith("/api/recordings/"):
        if not _play_pw_configured():
            return JSONResponse({"detail": "尚未设置回放密码，请先在网页「设置」中设置回放密码"}, status_code=403)
        if not _play_unlocked(request, username):
            return JSONResponse({"detail": "回放已锁定，请输入回放密码"}, status_code=403)
    return await call_next(request)


# ---------------- 安全响应头 / 跨站请求防护 / 请求体大小限制（最外层中间件） ----------------
SECURITY_HEADERS = {
    "X-Content-Type-Options": "nosniff",
    "X-Frame-Options": "DENY",
    "Referrer-Policy": "no-referrer",
    "Permissions-Policy": "camera=(), microphone=(), geolocation=(), payment=(), usb=()",
    "Cross-Origin-Opener-Policy": "same-origin",
    "Content-Security-Policy": (
        "default-src 'self'; "
        "script-src 'self' 'unsafe-inline'; "
        "style-src 'self' 'unsafe-inline'; "
        "img-src 'self' data: blob:; "
        "media-src 'self' blob:; "
        "font-src 'self' data:; "
        "connect-src 'self'; "
        "worker-src 'self' blob:; "
        "object-src 'none'; base-uri 'self'; frame-ancestors 'none'; form-action 'self'"
    ),
}
MAX_JSON_BODY_BYTES = 2 * 1024 * 1024
_UNSAFE_METHODS = {"POST", "PUT", "PATCH", "DELETE"}


def _same_origin(request: Request) -> bool:
    """校验浏览器的 Origin / Sec-Fetch-Site，拦截跨站写请求（防 CSRF）。"""
    if request.method not in _UNSAFE_METHODS:
        return True
    sfs = (request.headers.get("sec-fetch-site") or "").strip().lower()
    if sfs == "cross-site":
        return False
    origin = request.headers.get("origin")
    if origin is None:
        return True  # 非浏览器客户端（安卓 App / curl）不带 Origin
    if origin == "null":
        return False
    try:
        op = urlparse(origin)
    except Exception:  # noqa: BLE001
        return False
    if op.scheme not in ("http", "https"):
        return False
    host = (request.headers.get("host") or "").strip().lower()
    if not host:
        return False
    origin_netloc = op.netloc.lower()
    if origin_netloc == host:
        return True
    # 浏览器可能省略默认端口，做一次默认端口归一化比较
    default_port = "443" if op.scheme == "https" else "80"
    o_host, o_port = (op.hostname or "").lower(), str(op.port or default_port)
    h_host, _, h_port = host.partition(":")
    h_port = h_port or default_port
    return o_host == h_host and o_port == h_port


@app.middleware("http")
async def security_middleware(request: Request, call_next):
    if not _same_origin(request):
        return JSONResponse({"detail": "已拦截跨站请求"}, status_code=403)
    cl = request.headers.get("content-length")
    if cl:
        try:
            if int(cl) > MAX_JSON_BODY_BYTES:
                return JSONResponse({"detail": "请求体过大"}, status_code=413)
        except ValueError:
            return JSONResponse({"detail": "无效的 Content-Length"}, status_code=400)
    response = await call_next(request)
    for k, v in SECURITY_HEADERS.items():
        response.headers.setdefault(k, v)
    # API 响应默认禁止缓存，避免代理/浏览器残留敏感数据
    if request.url.path.startswith("/api/") and "cache-control" not in response.headers:
        response.headers["Cache-Control"] = "no-store"
    # 仅在 HTTPS 访问时下发 HSTS，避免局域网 HTTP 被浏览器强制跳转
    proto = (request.headers.get("x-forwarded-proto") or request.url.scheme or "").lower()
    if COOKIE_SECURE or proto == "https":
        response.headers.setdefault("Strict-Transport-Security", "max-age=15552000; includeSubDomains")
    return response


# ---------------- schemas ----------------
class CameraIn(BaseModel):
    name: str = Field(min_length=1, max_length=64)
    rtsp_url: str = Field(min_length=5, max_length=1024)
    sub_rtsp_url: str | None = Field(default="", max_length=1024)
    onvif_url: str | None = Field(default="", max_length=512)
    enabled: bool = True
    record: bool = True
    motion_enabled: bool = True
    sensitivity: float = Field(default=5.0, ge=1.0, le=10.0)
    ptz_inverted: bool = False


class CameraUpdate(BaseModel):
    name: str | None = Field(default=None, min_length=1, max_length=64)
    rtsp_url: str | None = Field(default=None, min_length=5, max_length=1024)
    sub_rtsp_url: str | None = Field(default=None, max_length=1024)
    onvif_url: str | None = Field(default=None, max_length=512)
    enabled: bool | None = None
    record: bool | None = None
    motion_enabled: bool | None = None
    sensitivity: float | None = Field(default=None, ge=1.0, le=10.0)
    ptz_inverted: bool | None = None


class SettingsIn(BaseModel):
    limit_gb: float | None = Field(default=None, ge=0.0, le=1000000.0)
    record_mode: str | None = Field(default=None, max_length=16)
    segment_minutes: int | None = Field(default=None, ge=1, le=30)
    motion_pre_seconds: int | None = Field(default=None, ge=0, le=1800)
    motion_post_seconds: int | None = Field(default=None, ge=0, le=1800)
    app_notify_enabled: bool | None = None
    notify_types: list[str] | None = Field(default=None, max_length=8)
    notify_sensitivity: str | None = Field(default=None, max_length=16)
    quiet_enabled: bool | None = None
    quiet_start: str | None = Field(default=None, max_length=5)
    quiet_end: str | None = Field(default=None, max_length=5)


class DiscoverIn(BaseModel):
    username: str = Field(default="", max_length=128)
    password: str = Field(default="", max_length=128)
    timeout: float = Field(default=4.0, ge=1.0, le=15.0)


class PtzIn(BaseModel):
    direction: str = Field(min_length=1, max_length=16)
    speed: float = Field(default=0.3, ge=0.05, le=1.0)
    duration: float = Field(default=0.5, ge=0.1, le=3.0)


class PrivacyMaskIn(BaseModel):
    enabled: bool = True
    inverted: bool | None = None


class LoginIn(BaseModel):
    username: str = Field(default=ADMIN_USER, max_length=64)
    password: str = Field(min_length=1, max_length=128)


class SetupIn(BaseModel):
    password: str = Field(min_length=1, max_length=128)


class ChangePwIn(BaseModel):
    old_password: str = Field(min_length=1, max_length=128)
    new_password: str = Field(min_length=1, max_length=128)


class PlayUnlockIn(BaseModel):
    password: str = Field(min_length=1, max_length=128)


class PlaySetPwIn(BaseModel):
    old_password: str = Field(default="", max_length=128)
    new_password: str = Field(min_length=1, max_length=128)


def _check_url(url: str):
    if not re.match(r"^(rtsps?|https?)://", url.strip(), re.I):
        raise HTTPException(400, "RTSP 地址必须以 rtsp:// 或 rtsps:// 开头")


def _normalize_camera_urls(fields: dict):
    """校验并规范化可选地址字段：sub_rtsp_url（子码流 RTSP，留空表示清除）与 onvif_url（ONVIF 设备服务地址）。"""
    if "sub_rtsp_url" in fields:
        v = (fields["sub_rtsp_url"] or "").strip()
        if v and not re.match(r"^rtsps?://", v, re.I):
            raise HTTPException(400, "子码流地址必须以 rtsp:// 或 rtsps:// 开头")
        fields["sub_rtsp_url"] = v
    if "onvif_url" in fields:
        v = (fields["onvif_url"] or "").strip()
        try:
            fields["onvif_url"] = normalize_onvif_url(v) if v else ""
        except ValueError as exc:
            raise HTTPException(400, str(exc)) from exc


# ---------------- pages & health ----------------
@app.get("/api/health")
def health():
    return {"ok": True, "version": APP_VERSION}


@app.get("/")
def index():
    return FileResponse(STATIC_DIR / "index.html", media_type="text/html; charset=utf-8",
                        headers={"Cache-Control": "no-store"})


@app.get("/icon.png")
def icon():
    """CamHub Logo（也用作 Docker 容器图标 / 页面 favicon，无需登录）"""
    return FileResponse(STATIC_DIR / "icon.png", media_type="image/png",
                        headers={"Cache-Control": "public, max-age=86400"})


@app.get("/favicon.ico")
def favicon():
    return FileResponse(STATIC_DIR / "icon.png", media_type="image/png")


# ---------------- 登录 / 密码管理 ----------------
def _set_session_cookie(resp: Response, token: str):
    resp.set_cookie(COOKIE_NAME, token, max_age=SESSION_TTL, httponly=True, samesite="lax",
                    secure=COOKIE_SECURE, path="/")


@app.get("/api/auth/status")
def auth_status(request: Request):
    user = _session_user(request)
    return {
        "configured": _auth_configured(),
        "authed": user is not None,
        "internal": _request_internal(request),
        "user": user.get("username") if user else ADMIN_USER,
        "permissions": _user_perms(user) if user else [],
        "all_cameras": (_scope_public(user)["all_cameras"] if user else True),
        "camera_ids": (_scope_public(user)["camera_ids"] if user else []),
    }


@app.get("/api/auth/me")
def auth_me(request: Request):
    user = request.state.user
    out = {
        "user": user.get("username") or ADMIN_USER,
        "permissions": _user_perms(user),
        "permission_defs": [{"key": k, "label": v} for k, v in PERM_LABELS.items()],
    }
    out.update(_scope_public(user))
    return out


@app.post("/api/auth/setup")
def auth_setup(body: SetupIn, request: Request):
    """首次设置管理员账户 admin 的密码，仅允许内网访问。"""
    if not _request_internal(request):
        raise HTTPException(403, "仅允许在内网设置密码，请连接到局域网后再试")
    if _auth_configured():
        raise HTTPException(400, "密码已设置，请直接登录")
    pw = body.password
    if len(pw) < 8:
        raise HTTPException(400, "密码至少需要 8 位")
    salt = secrets.token_bytes(16)
    db.add_user(ADMIN_USER, _pw_hash(pw, salt), salt.hex(), ALL_PERMS_CSV, True)
    request.state.actor = ADMIN_USER
    resp = JSONResponse({"ok": True, "user": ADMIN_USER, "permissions": ALL_PERMS})
    _set_session_cookie(resp, _new_session(request, ADMIN_USER))
    _audit(request, "初始化密码", "首次设置管理员账户密码")
    return resp


@app.post("/api/auth/login")
def auth_login(body: LoginIn, request: Request):
    username = body.username.strip()
    key = "login:" + _client_ip(request)
    wait = _rate_blocked(key)
    if wait:
        raise HTTPException(429, f"登录失败次数过多，请 {wait} 秒后再试")
    if not _auth_configured():
        raise HTTPException(400, "尚未设置登录密码，请先在内网打开本页面完成初始化")
    request.state.actor = username[:64] or "admin"
    user = db.get_user_by_name(username)
    if (not user or not int(user.get("enabled") or 0)
            or not _verify_user_password(user, body.password)):
        time.sleep(0.4)
        _rate_fail(key)
        _audit(request, "登录失败", f"用户名：{username[:64]}", ok=False)
        raise HTTPException(401, "用户名或密码错误")
    _rate_success(key)
    db.touch_user_login(user["id"])
    request.state.actor = user["username"]
    resp = JSONResponse({"ok": True, "user": user["username"], "permissions": _user_perms(user)})
    _set_session_cookie(resp, _new_session(request, user["username"]))
    _audit(request, "登录成功", _ua_label(request.headers.get("user-agent", "")))
    return resp


@app.post("/api/auth/logout")
def auth_logout(request: Request):
    tok = request.cookies.get(COOKIE_NAME)
    if tok:
        db.delete_token("session", _token_hash(tok))
    ptok = _request_play_token(request)
    if ptok:
        db.delete_token("play", _token_hash(ptok))
    if tok:
        _audit(request, "退出登录", "")
    resp = JSONResponse({"ok": True})
    resp.delete_cookie(COOKIE_NAME, path="/")
    resp.delete_cookie(PLAY_COOKIE_NAME, path="/")
    return resp


@app.post("/api/auth/change-password")
def auth_change_password(body: ChangePwIn, request: Request):
    """修改当前账户自己的密码，仅允许内网访问。"""
    if not _request_internal(request):
        raise HTTPException(403, "仅允许在内网修改密码，请连接到局域网后再试")
    user = request.state.user
    if not _verify_user_password(user, body.old_password):
        raise HTTPException(400, "原密码不正确")
    if len(body.new_password) < 8:
        raise HTTPException(400, "新密码至少需要 8 位")
    if body.new_password == body.old_password:
        raise HTTPException(400, "新密码不能与原密码相同")
    salt = secrets.token_bytes(16)
    db.update_user(user["id"], {"password_hash": _pw_hash(body.new_password, salt),
                                "password_salt": salt.hex()})
    # 只注销该账户的旧登录（含回放令牌），并给当前浏览器发新会话
    db.delete_tokens_for_user(user["username"])
    resp = JSONResponse({"ok": True})
    _set_session_cookie(resp, _new_session(request, user["username"]))
    _audit(request, "修改密码", f"账户 {user['username']} 修改登录密码，已注销其旧会话")
    return resp


# ---------------- 回放密码：解锁 / 锁定 / 设置与修改（仅内网） ----------------
@app.get("/api/playback/status")
def playback_status(request: Request):
    user = request.state.user
    return {
        "configured": _play_pw_configured(),
        "unlocked": _play_unlocked(request, user.get("username")),
        "allowed": "playback" in _user_perms(user),
        "internal": _request_internal(request),
    }


@app.post("/api/playback/unlock")
def playback_unlock(body: PlayUnlockIn, request: Request):
    key = "play:" + _client_ip(request)
    wait = _rate_blocked(key)
    if wait:
        raise HTTPException(429, f"回放密码错误次数过多，请 {wait} 秒后再试")
    if not _play_pw_configured():
        raise HTTPException(400, "尚未设置回放密码，请先在网页「设置」中设置回放密码")
    if not _verify_play_password(body.password):
        time.sleep(0.4)
        _rate_fail(key)
        _audit(request, "回放密码验证失败", "", ok=False)
        raise HTTPException(401, "回放密码错误")
    _rate_success(key)
    user = request.state.user
    tok = _new_play_token(request, user.get("username") or ADMIN_USER)
    _audit(request, "解锁回放", _ua_label(request.headers.get("user-agent", "")))
    resp = JSONResponse({"ok": True, "token": tok, "ttl": PLAY_TOKEN_TTL})
    resp.set_cookie(PLAY_COOKIE_NAME, tok, max_age=PLAY_TOKEN_TTL, httponly=True, samesite="lax",
                    secure=COOKIE_SECURE, path="/")
    return resp


@app.post("/api/playback/lock")
def playback_lock(request: Request):
    tok = _request_play_token(request)
    if tok:
        db.delete_token("play", _token_hash(tok))
        _audit(request, "锁定回放", "")
    resp = JSONResponse({"ok": True})
    resp.delete_cookie(PLAY_COOKIE_NAME, path="/")
    return resp


@app.post("/api/playback/set-password")
def playback_set_password(body: PlaySetPwIn, request: Request):
    """设置 / 修改回放密码，仅允许内网访问。"""
    if not _request_internal(request):
        raise HTTPException(403, "仅允许在内网设置或修改回放密码，请连接到局域网后再试")
    if len(body.new_password) < 8:
        raise HTTPException(400, "回放密码至少需要 8 位")
    if _play_pw_configured():
        if not body.old_password:
            raise HTTPException(400, "请输入原回放密码")
        if not _verify_play_password(body.old_password):
            time.sleep(0.3)
            raise HTTPException(400, "原回放密码不正确")
        if body.new_password == body.old_password:
            raise HTTPException(400, "新回放密码不能与原密码相同")
    salt = secrets.token_bytes(16)
    db.set_setting("play_pw_salt", salt.hex())
    db.set_setting("play_pw_hash", _pw_hash(body.new_password, salt))
    # 修改后所有已解锁的回放令牌立即失效，需要重新输入新密码
    _clear_play_tokens()
    _audit(request, "修改回放密码", "所有回放令牌已失效")
    return {"ok": True, "configured": True}


# ---------------- 登录会话管理与操作审计 ----------------
class SessionRevokeIn(BaseModel):
    id: str | None = Field(default=None, max_length=64)
    others: bool = False


@app.get("/api/auth/sessions")
def auth_sessions(request: Request):
    cur = _session_hash(request)
    out = []
    for r in db.list_tokens("session"):
        h = r.get("token_hash") or ""
        created = float(r.get("created_at") or 0)
        last = float(r.get("last_seen") or 0)
        out.append({
            "id": h[:16],
            "user": r.get("username") or ADMIN_USER,
            "current": bool(cur and h == cur),
            "created_at": created,
            "last_seen": last,
            "expires_at": float(r.get("expires_at") or 0),
            "ip": r.get("ip") or "",
            "label": r.get("label") or _ua_label(r.get("ua") or ""),
            "ua": r.get("ua") or "",
        })
    return {"sessions": out}


@app.post("/api/auth/sessions/revoke")
def auth_revoke_session(body: SessionRevokeIn, request: Request):
    cur = _session_hash(request)
    if body.others:
        n = db.revoke_other_tokens("session", cur)
        _audit(request, "下线其他设备", f"共 {n} 个会话")
    elif body.id:
        n = db.revoke_token_prefix("session", body.id.strip())
        _audit(request, "下线设备", f"会话 {body.id[:16]}，共 {n} 个")
        if cur and cur.startswith(body.id.strip()):
            resp = JSONResponse({"ok": True, "revoked": n, "current": True})
            resp.delete_cookie(COOKIE_NAME, path="/")
            return resp
    else:
        raise HTTPException(400, "请指定要下线的会话")
    return {"ok": True, "revoked": n, "current": False}


@app.get("/api/audit")
def list_audit(limit: int = 100, action: str = "", q: str = ""):
    logs = db.list_audit(limit=limit, action=action.strip(), q=q.strip())
    for x in logs:
        x["ok"] = bool(x.get("ok"))
        x["label"] = _ua_label(x.get("ua") or "")
    return {"logs": logs}


# ---------------- 账户管理（多用户 + 权限） ----------------
class UserCreateIn(BaseModel):
    username: str = Field(min_length=2, max_length=32)
    password: str = Field(min_length=8, max_length=128)
    permissions: list[str] = Field(default_factory=list)
    all_cameras: bool | None = None
    camera_ids: list[int] | None = None
    enabled: bool = True


class UserUpdateIn(BaseModel):
    password: str | None = Field(default=None, max_length=128)
    permissions: list[str] | None = None
    all_cameras: bool | None = None
    camera_ids: list[int] | None = None
    enabled: bool | None = None


_USERNAME_RE = re.compile(r"^\S{2,32}$")


def _clean_username(raw: str) -> str:
    u = (raw or "").strip()
    if not _USERNAME_RE.match(u):
        raise HTTPException(400, "用户名需为 2-32 位且不能包含空格")
    return u


def _clean_perms(raw) -> list[str]:
    if not isinstance(raw, list):
        raise HTTPException(400, "权限列表格式不正确")
    out: list[str] = []
    for p in raw:
        key = str(p).strip()
        if key not in PERM_LABELS:
            raise HTTPException(400, f"未知权限：{key}")
        if key not in out:
            out.append(key)
    return out


def _user_public(u: dict, current_name: str = "") -> dict:
    out = {
        "id": u.get("id"),
        "username": u.get("username") or "",
        "permissions": _user_perms(u),
        "enabled": bool(u.get("enabled")),
        "created_at": float(u.get("created_at") or 0),
        "last_login": float(u.get("last_login") or 0),
        "self": bool(current_name and (u.get("username") or "").lower() == current_name.lower()),
        "protected": (u.get("username") or "").lower() == ADMIN_USER.lower(),
    }
    out.update(_scope_public(u))
    return out


@app.get("/api/users")
def list_users(request: Request):
    cur = request.state.user.get("username") or ""
    users = [_user_public(u, cur) for u in db.list_users()]
    return {
        "users": users,
        "permission_defs": [{"key": k, "label": v} for k, v in PERM_LABELS.items()],
        "cameras": [{"id": c["id"], "name": c["name"]} for c in db.list_cameras()],
    }


@app.post("/api/users")
def create_user(body: UserCreateIn, request: Request):
    username = _clean_username(body.username)
    if db.get_user_by_name(username):
        raise HTTPException(400, "用户名已存在")
    if len(body.password) < 8:
        raise HTTPException(400, "密码至少需要 8 位")
    perms = _clean_perms(body.permissions)
    existing = {c["id"] for c in db.list_cameras()}
    if body.all_cameras is None and body.camera_ids is None:
        scope_csv = "*"
    else:
        scope_csv = _scope_csv(bool(body.all_cameras), body.camera_ids, existing)
    salt = secrets.token_bytes(16)
    u = db.add_user(username, _pw_hash(body.password, salt), salt.hex(), ",".join(perms), bool(body.enabled), scope_csv)
    _audit(request, "新增账户", f"{username}，权限：{','.join(perms) or '无'}，摄像头：{_scope_text(scope_csv)}")
    return _user_public(u, request.state.user.get("username") or "")


@app.put("/api/users/{uid}")
def update_user(uid: int, body: UserUpdateIn, request: Request):
    target = db.get_user(uid)
    if not target:
        raise HTTPException(404, "账户不存在")
    cur_name = request.state.user.get("username") or ""
    tname = target.get("username") or ""
    is_admin = tname.lower() == ADMIN_USER.lower()
    is_self = tname.lower() == cur_name.lower()

    if body.enabled is False and (is_admin or is_self):
        raise HTTPException(400, "管理员账户和当前登录账户不能停用")
    perms = None
    if body.permissions is not None:
        perms = _clean_perms(body.permissions)
        if is_admin and "users" not in perms:
            raise HTTPException(400, "管理员账户必须保留「账户管理」权限")
        if is_self and "users" not in perms:
            raise HTTPException(400, "不能移除当前账户自己的「账户管理」权限")

    existing = {c["id"] for c in db.list_cameras()}
    scope_csv = None
    if not is_admin and (body.all_cameras is not None or body.camera_ids is not None):
        if body.all_cameras is True:
            scope_csv = "*"
        elif body.all_cameras is False and body.camera_ids is None:
            scope_csv = ""
        else:
            scope_csv = _scope_csv(False, body.camera_ids, existing)

    fields: dict = {}
    revoke = False
    if body.password is not None and body.password != "":
        if is_self:
            raise HTTPException(400, "修改当前登录账户的密码请使用「修改密码」")
        if len(body.password) < 8:
            raise HTTPException(400, "新密码至少需要 8 位")
        salt = secrets.token_bytes(16)
        fields["password_hash"] = _pw_hash(body.password, salt)
        fields["password_salt"] = salt.hex()
        revoke = True
    if perms is not None:
        fields["permissions"] = ",".join(perms)
    if scope_csv is not None:
        fields["camera_ids"] = scope_csv
    if body.enabled is not None:
        fields["enabled"] = bool(body.enabled)
        if not body.enabled:
            revoke = True
    if not fields:
        raise HTTPException(400, "没有需要修改的内容")
    u = db.update_user(uid, fields)
    if revoke:
        db.delete_tokens_for_user(tname)
    parts = []
    if "permissions" in fields:
        parts.append("权限：" + (fields["permissions"] or "无"))
    if "camera_ids" in fields:
        parts.append("摄像头：" + _scope_text(fields["camera_ids"]))
    if "enabled" in fields:
        parts.append("启用" if fields["enabled"] else "停用")
    if "password_hash" in fields:
        parts.append("重置密码")
    if revoke:
        parts.append("旧会话已失效")
    _audit(request, "修改账户", f"{tname}：{'，'.join(parts)}")
    return _user_public(u, cur_name)


@app.delete("/api/users/{uid}")
def delete_user(uid: int, request: Request):
    target = db.get_user(uid)
    if not target:
        raise HTTPException(404, "账户不存在")
    tname = target.get("username") or ""
    cur_name = request.state.user.get("username") or ""
    if tname.lower() == ADMIN_USER.lower():
        raise HTTPException(400, "管理员账户不能删除")
    if tname.lower() == cur_name.lower():
        raise HTTPException(400, "不能删除当前登录账户")
    db.delete_tokens_for_user(tname)
    db.delete_user(uid)
    _audit(request, "删除账户", tname)
    return {"ok": True}


# ---------------- cameras ----------------
def _last_log_error(cid: int) -> str:
    p = LOG_DIR / f"cam{cid}.log"
    try:
        with open(p, "rb") as f:
            f.seek(0, 2)
            size = f.tell()
            f.seek(max(0, size - 6000))
            lines = f.read().decode("utf-8", "ignore").splitlines()
    except OSError:
        return ""
    keys = ("Error opening input", "method DESCRIBE failed", "failed:", "Invalid data found", "Connection refused")
    for ln in reversed(lines):
        if any(k in ln for k in keys):
            txt = re.sub(r"^\[[^\]]+\]\s*", "", ln.strip())
            txt = re.sub(r"^\[[^\]]+\]\s*", "", txt)  # 去掉 ffmpeg 的 [rtsp @ 0x...] 前缀再二次检查
            txt = re.sub(r"^\s*", "", txt)
            if txt.lower().startswith("start record"):
                continue
            return txt[:140]
    return ""


def _cam_with_status(cam: dict):
    cam = dict(cam)
    cam["rtsp_masked"] = mask_url(cam["rtsp_url"])
    cam["sub_rtsp_masked"] = mask_url(cam.get("sub_rtsp_url") or "")
    cam["onvif_masked"] = mask_url(cam.get("onvif_url") or "")
    # 安全收口：接口不再向前端返回带账号密码的明文 RTSP / ONVIF 地址
    cam.pop("rtsp_url", None)
    cam.pop("sub_rtsp_url", None)
    cam.pop("onvif_url", None)
    st = manager.camera_status(cam["id"])
    cam["status"] = st
    cam["has_preview"] = (PREVIEW_DIR / f"cam{cam['id']}.jpg").exists()
    # live = 正在运行且最近 12 秒内收到过帧，前端据此拉取连续 MJPEG 实时流
    last_frame = st.get("last_frame") or 0.0
    cam["live"] = bool(cam["enabled"] and st.get("running") and last_frame and (time.time() - last_frame) < 12)
    cam["last_error"] = "" if cam["live"] else _last_log_error(cam["id"])
    cam["privacy_masked"] = db.get_setting(_privacy_mask_key(cam["id"])) == "1"
    return cam


def _scope_text(csv: str) -> str:
    if csv == "*":
        return "全部"
    if not csv:
        return "无"
    return "ID " + csv


@app.get("/api/cameras")
def list_cameras(request: Request):
    user = request.state.user
    cams = [c for c in db.list_cameras() if _cam_allowed(user, c["id"])]
    return {"cameras": [_cam_with_status(c) for c in cams]}


@app.post("/api/cameras")
def create_camera(body: CameraIn, request: Request):
    _check_url(body.rtsp_url)
    extra = {"sub_rtsp_url": body.sub_rtsp_url or "", "onvif_url": body.onvif_url or ""}
    _normalize_camera_urls(extra)
    cam = db.add_camera(
        name=body.name.strip(), rtsp_url=body.rtsp_url.strip(), enabled=body.enabled,
        record=body.record, motion_enabled=body.motion_enabled, sensitivity=body.sensitivity,
        sub_rtsp_url=extra["sub_rtsp_url"], onvif_url=extra["onvif_url"],
        ptz_inverted=body.ptz_inverted,
    )
    manager.sync()
    _audit(request, "添加摄像头", f"#{cam['id']} {cam['name']}")
    return _cam_with_status(cam)


@app.put("/api/cameras/{cid}")
def update_camera(cid: int, body: CameraUpdate, request: Request):
    _require_cam(request.state.user, cid)
    cam = db.get_camera(cid)
    if not cam:
        raise HTTPException(404, "摄像头不存在")
    fields = {k: v for k, v in body.model_dump().items() if v is not None}
    if "rtsp_url" in fields:
        _check_url(fields["rtsp_url"])
        fields["rtsp_url"] = fields["rtsp_url"].strip()
    if "name" in fields:
        fields["name"] = fields["name"].strip()
    _normalize_camera_urls(fields)
    cam = db.update_camera(cid, fields)
    manager.sync()
    _audit(request, "修改摄像头", f"#{cid} {', '.join(sorted(fields.keys()))}")
    return _cam_with_status(cam)


@app.delete("/api/cameras/{cid}")
def delete_camera(cid: int, request: Request, delete_files: bool = False):
    _require_cam(request.state.user, cid)
    cam = db.get_camera(cid)
    if not cam:
        raise HTTPException(404, "摄像头不存在")
    manager.stop_worker(cid)
    db.delete_camera(cid)
    # 清理其他账户摄像头范围里对已删除摄像头的引用
    for u in db.list_users():
        raw = str(u.get("camera_ids") if u.get("camera_ids") is not None else "*").strip()
        if raw in ("*", ""):
            continue
        keep = [x.strip() for x in raw.split(",") if x.strip().isdigit() and int(x.strip()) != cid]
        new = ",".join(sorted(set(keep), key=int))
        if new != raw:
            db.update_user(u["id"], {"camera_ids": new})
    with _low_lock:
        _low_cache.pop(cid, None)
    manager.sync()
    if delete_files:
        shutil.rmtree(RECORDINGS_DIR / f"cam{cid}", ignore_errors=True)
        (PREVIEW_DIR / f"cam{cid}.jpg").unlink(missing_ok=True)
    _audit(request, "删除摄像头", f"#{cid} {cam.get('name', '')}，删除录像={bool(delete_files)}")
    return {"ok": True}


@app.get("/api/cameras/{cid}/preview.jpg")
def camera_preview(cid: int, request: Request):
    _require_cam(request.state.user, cid)
    p = PREVIEW_DIR / f"cam{cid}.jpg"
    if not p.exists():
        raise HTTPException(404, "暂无预览")
    return FileResponse(p, media_type="image/jpeg", headers={"Cache-Control": "no-store"})


@app.get("/api/cameras/{cid}/frame.jpg")
def camera_frame(cid: int, request: Request, q: str = ""):
    """九宫格预览取帧：返回最新一帧 JPEG；q=low 返回按需缩小的流畅预览帧。"""
    _require_cam(request.state.user, cid)
    w = manager.workers.get(cid)
    jpg = w.latest_jpeg() if w is not None else None
    if jpg is None:
        p = PREVIEW_DIR / f"cam{cid}.jpg"
        if p.exists():
            jpg = p.read_bytes()
        else:
            raise HTTPException(404, "暂无画面")
    if (q or "").lower() in ("low", "sd", "lo"):
        jpg = _low_frame(cid, w, jpg)
    return Response(content=jpg, media_type="image/jpeg", headers={"Cache-Control": "no-store"})


_low_cache: dict[int, tuple[int, bytes]] = {}
_low_lock = threading.Lock()
LOW_FRAME_WIDTH = int(os.environ.get("LOW_FRAME_WIDTH", "480"))
LOW_FRAME_QUALITY = int(os.environ.get("LOW_FRAME_QUALITY", "62"))


def _low_frame(cid: int, w, jpg: bytes) -> bytes:
    """把最新高清帧按需缩小为流畅预览 JPEG（按帧序号缓存，多个客户端/请求共享）。"""
    seq = int(getattr(w, "_frame_seq", 0) or 0)
    with _low_lock:
        hit = _low_cache.get(cid)
        if hit and seq and hit[0] == seq:
            return hit[1]
    try:
        im = Image.open(io.BytesIO(jpg))
        if im.width > LOW_FRAME_WIDTH:
            h = max(1, round(im.height * LOW_FRAME_WIDTH / im.width))
            im = im.resize((LOW_FRAME_WIDTH, h), Image.BILINEAR)
        bio = io.BytesIO()
        im.convert("RGB").save(bio, "JPEG", quality=LOW_FRAME_QUALITY)
        out = bio.getvalue()
    except Exception:  # noqa: BLE001
        out = jpg
    with _low_lock:
        _low_cache[cid] = (seq, out)
        if len(_low_cache) > 64:
            for k in list(_low_cache.keys())[:32]:
                if k != cid:
                    _low_cache.pop(k, None)
    return out


@app.get("/api/cameras/{cid}/stream.mjpg")
def camera_stream(cid: int, request: Request):
    """连续实时预览：multipart/x-mixed-replace MJPEG 流（共享后台 ffmpeg 的最新帧，不额外连接摄像头）。"""
    _require_cam(request.state.user, cid)
    w = manager.workers.get(cid)
    if w is None:
        cam = db.get_camera(cid)
        if not cam:
            raise HTTPException(404, "摄像头不存在")
        raise HTTPException(404, "摄像头未启用或正在启动")
    boundary = "camhubframe"
    idle_limit = 12.0

    def _gen():
        seq = -1
        idle_since = time.time()
        try:
            while manager.workers.get(cid) is w:
                seq2, jpg, _ts = w.get_frame(seq, timeout=2.0)
                if jpg is None:
                    if time.time() - idle_since > idle_limit:
                        break
                    continue
                idle_since = time.time()
                seq = seq2
                header = (
                    f"--{boundary}\r\n"
                    "Content-Type: image/jpeg\r\n"
                    f"Content-Length: {len(jpg)}\r\n\r\n"
                ).encode("ascii")
                yield header + jpg + b"\r\n"
        except (GeneratorExit, BrokenPipeError, ConnectionResetError, OSError):
            pass

    return StreamingResponse(
        _gen(),
        media_type=f"multipart/x-mixed-replace; boundary={boundary}",
        headers={
            "Cache-Control": "no-store, no-cache, must-revalidate, max-age=0",
            "Pragma": "no-cache",
            "X-Accel-Buffering": "no",
        },
    )


def _ptz_home_key(cid: int) -> str:
    return f"ptz_home_{cid}"


def _get_saved_home(cid: int):
    raw = db.get_setting(_ptz_home_key(cid))
    if not raw:
        return None
    try:
        pos = json.loads(raw)
        if isinstance(pos, dict) and "x" in pos and "y" in pos:
            return {"x": float(pos["x"]), "y": float(pos["y"]), "zoom": float(pos.get("zoom", 0.0))}
    except Exception:  # noqa: BLE001
        return None
    return None


@app.post("/api/cameras/{cid}/ptz")
async def camera_ptz(cid: int, body: PtzIn, request: Request):
    """云台控制：方向键 / 缩放 / 停止 / 恢复原位(home) / 把当前位置设为原位(set_home)。"""
    _require_cam(request.state.user, cid)
    cam = db.get_camera(cid)
    if not cam:
        raise HTTPException(404, "摄像头不存在")
    if body.direction not in ("stop",):
        _audit(request, "云台操作", f"#{cid} {cam.get('name', '')} {body.direction}")
    rtsp = cam["rtsp_url"]
    onvif_url = cam.get("onvif_url") or ""
    direction = body.direction
    # 一键恢复原位：回到该摄像头保存的初始视角（首次使用前自动记录当时的位置）
    if direction == "set_home":
        try:
            pos = await asyncio.to_thread(ptz_get_position, rtsp, onvif_url)
        except RuntimeError as exc:
            raise HTTPException(502, str(exc)) from exc
        if not pos:
            raise HTTPException(400, "该摄像头不支持读取云台位置，无法保存原位")
        db.set_setting(_ptz_home_key(cid), json.dumps(pos))
        return {"ok": True, "direction": "set_home", "saved": True, "position": pos}
    if direction == "home":
        home = _get_saved_home(cid)
        if not home:
            try:
                pos = await asyncio.to_thread(ptz_get_position, rtsp, onvif_url)
            except RuntimeError as exc:
                raise HTTPException(502, str(exc)) from exc
            if not pos:
                raise HTTPException(400, "该摄像头不支持读取云台位置，无法保存原位")
            db.set_setting(_ptz_home_key(cid), json.dumps(pos))
            return {"ok": True, "direction": "home", "mode": "initialized", "position": pos}
        try:
            await asyncio.to_thread(
                ptz_goto_position, rtsp, home["x"], home["y"], home.get("zoom", 0.0), 0.6, onvif_url
            )
            return {"ok": True, "direction": "home", "mode": "saved_home", "position": home}
        except RuntimeError as exc:
            raise HTTPException(502, str(exc)) from exc
    # 普通方向控制：首次操作前自动记录当前位置作为“原位”基准
    if direction != "stop" and not db.get_setting(_ptz_home_key(cid)):
        try:
            pos = await asyncio.to_thread(ptz_get_position, rtsp, onvif_url)
            if pos:
                db.set_setting(_ptz_home_key(cid), json.dumps(pos))
        except Exception:  # noqa: BLE001
            pass
    try:
        return await asyncio.to_thread(ptz_move, rtsp, direction, body.speed, body.duration, onvif_url)
    except RuntimeError as exc:
        raise HTTPException(502, str(exc)) from exc


def _privacy_mask_key(cid: int) -> str:
    return f"privacy_mask_{cid}"


def _privacy_mode_key(cid: int) -> str:
    return f"privacy_mode_{cid}"


def _privacy_restore_key(cid: int) -> str:
    return f"privacy_restore_{cid}"


def _load_privacy_restore(cid: int):
    raw = db.get_setting(_privacy_restore_key(cid))
    if not raw:
        return None
    try:
        pos = json.loads(raw)
        if isinstance(pos, dict) and "x" in pos and "y" in pos:
            return {"x": float(pos["x"]), "y": float(pos["y"]), "zoom": float(pos.get("zoom", 0.0))}
    except Exception:  # noqa: BLE001
        return None
    return None


def _pos_at_tilt_limit(pos) -> bool:
    """云台坐标是否已顶到上下限（用于避免把“已遮蔽”的极限位置当成原视角保存/恢复）。"""
    try:
        return pos is not None and abs(abs(float(pos.get("y", 0.0))) - 1.0) <= 0.02
    except Exception:  # noqa: BLE001
        return False


@app.post("/api/cameras/{cid}/privacy-mask")
async def camera_privacy_mask(cid: int, body: PrivacyMaskIn, request: Request):
    """镜头遮蔽：优先调用 TP-LINK 本地物理镜头遮蔽（真正转向底座）；不支持时回退 ONVIF 云台。"""
    _require_cam(request.state.user, cid)
    cam = db.get_camera(cid)
    if not cam:
        raise HTTPException(404, "摄像头不存在")
    rtsp = cam["rtsp_url"]
    onvif_url = cam.get("onvif_url") or ""
    inverted = bool(body.inverted) if body.inverted is not None else bool(cam.get("ptz_inverted"))
    masked = db.get_setting(_privacy_mask_key(cid)) == "1"
    mode = db.get_setting(_privacy_mode_key(cid)) or ""
    if body.enabled:
        if masked:
            return {"ok": True, "enabled": True, "already": True}
        # 先保存当前视角，解除遮蔽时恢复；已在上下限的位置不作为原视角保存
        pos = None
        try:
            pos = await asyncio.to_thread(ptz_get_position, rtsp, onvif_url)
        except Exception:  # noqa: BLE001
            pos = None
        if pos and not _pos_at_tilt_limit(pos):
            db.set_setting(_privacy_restore_key(cid), json.dumps(pos))
        elif _load_privacy_restore(cid) and _pos_at_tilt_limit(_load_privacy_restore(cid)):
            db.set_setting(_privacy_restore_key(cid), "")
        used_mode = ""
        res = None
        try:
            # 首选 TP-LINK 固件原生镜头遮蔽：镜头会物理转到遮光位（朝向底座），与安装方向无关
            res = await asyncio.to_thread(tplink_lens_mask, rtsp, True, onvif_url)
            used_mode = "lens_mask"
        except TplinkUnsupported:
            used_mode = ""
        except TplinkUnavailable:
            used_mode = ""
        except TplinkError as exc:
            raise HTTPException(502, f"镜头遮蔽失败：{exc}") from exc
        if not used_mode:
            # 非 TP-LINK 或固件不支持 lens_mask：回退 ONVIF 云台转动
            last_exc = None
            for attempt in range(2):
                try:
                    res = await asyncio.to_thread(ptz_tilt_bottom, rtsp, 0.8, 8.0, onvif_url, inverted)
                    used_mode = "onvif"
                    last_exc = None
                    break
                except RuntimeError as exc:
                    last_exc = exc
                    if attempt == 0:
                        await asyncio.sleep(0.4)
            if last_exc is not None:
                raise HTTPException(502, f"镜头遮蔽失败：{last_exc}") from last_exc
        db.set_setting(_privacy_mask_key(cid), "1")
        db.set_setting(_privacy_mode_key(cid), used_mode)
        if used_mode == "lens_mask":
            _audit(request, "镜头遮蔽", f"#{cid} {cam.get('name', '')} 开启（TP-LINK 物理镜头遮蔽）")
            return {"ok": True, "enabled": True, "position": pos, "mode": "lens_mask", "move": res}
        _audit(request, "镜头遮蔽",
               f"#{cid} {cam.get('name', '')} 开启（镜头转向{'顶部' if inverted else '底部'}）")
        return {"ok": True, "enabled": True, "position": pos, "mode": "onvif", "move": res}
    if not masked:
        return {"ok": True, "enabled": False, "already": True}
    pos = _load_privacy_restore(cid)
    if _pos_at_tilt_limit(pos):
        pos = None
    home = _get_saved_home(cid)
    if _pos_at_tilt_limit(home):
        home = None
    lens_off = False
    if mode == "lens_mask":
        try:
            await asyncio.to_thread(tplink_lens_mask, rtsp, False, onvif_url)
            lens_off = True
        except (TplinkError, TplinkUnavailable, TplinkUnsupported) as exc:
            raise HTTPException(502, f"解除镜头遮蔽失败：{exc}") from exc
        # 物理遮光片移开时镜头会先自复位，等电机稳定后再判断/补齐原视角
        await asyncio.sleep(1.2)
    target = pos or home or (None if lens_off else {"x": 0.0, "y": 0.0, "zoom": 0.0})
    restore_error = ""
    if target:
        cur = None
        try:
            cur = await asyncio.to_thread(ptz_get_position, rtsp, onvif_url)
        except Exception:  # noqa: BLE001
            cur = None

        def _near(a, b):
            try:
                return (a is not None and b is not None
                        and abs(float(a["x"]) - float(b["x"])) <= 0.03
                        and abs(float(a["y"]) - float(b["y"])) <= 0.03)
            except Exception:  # noqa: BLE001
                return False

        if not _near(cur, target):
            last_exc = None
            tries = 3 if lens_off else 1
            for attempt in range(tries):
                try:
                    await asyncio.to_thread(
                        ptz_goto_position, rtsp, target["x"], target["y"],
                        target.get("zoom", 0.0), 0.8, onvif_url
                    )
                    last_exc = None
                    break
                except RuntimeError as exc:
                    last_exc = exc
                    if attempt + 1 < tries:
                        await asyncio.sleep(0.9)
            if last_exc is not None:
                if not lens_off:
                    raise HTTPException(502, f"解除镜头遮蔽失败：{last_exc}") from last_exc
                restore_error = str(last_exc)
    db.set_setting(_privacy_mask_key(cid), "0")
    db.set_setting(_privacy_restore_key(cid), "")
    db.set_setting(_privacy_mode_key(cid), "")
    _audit(request, "镜头遮蔽", f"#{cid} {cam.get('name', '')} 关闭（恢复原视角）")
    out = {"ok": True, "enabled": False, "restored": bool(pos or home), "mode": mode or "onvif"}
    if restore_error:
        out["restore_error"] = restore_error
    return out


@app.get("/api/cameras/{cid}/live/fmp4")
async def camera_live_fmp4(cid: int, request: Request):
    """低延迟实时流：HTTP 分块流持续输出 fMP4（H.264+AAC），浏览器端用 MSE 播放并支持音频。"""
    _require_cam(request.state.user, cid)
    cam = db.get_camera(cid)
    if not cam or not cam.get("enabled", 1):
        raise HTTPException(404, "摄像头不存在或已停用")
    if manager.workers.get(cid) is None:
        raise HTTPException(404, "摄像头未启用或正在启动")
    sub = manager.live.subscribe(cid)

    async def _gen():
        try:
            while True:
                if await request.is_disconnected():
                    break
                try:
                    item = await asyncio.wait_for(sub.queue.get(), timeout=2.0)
                except asyncio.TimeoutError:
                    continue
                if item is None:
                    break
                yield item
        except (asyncio.CancelledError, GeneratorExit):
            pass
        finally:
            manager.live.unsubscribe(sub)

    return StreamingResponse(
        _gen(),
        media_type="video/mp4",
        headers={
            "Cache-Control": "no-store, no-cache, must-revalidate, max-age=0",
            "Pragma": "no-cache",
            "X-Accel-Buffering": "no",
        },
    )


@app.get("/api/cameras/{cid}/log")
def camera_log(cid: int, request: Request):
    _require_cam(request.state.user, cid)
    p = LOG_DIR / f"cam{cid}.log"
    if not p.exists():
        return {"log": ""}
    try:
        with open(p, "r", encoding="utf-8", errors="ignore") as f:
            lines = f.readlines()[-120:]
        return {"log": "".join(lines)}
    except OSError:
        return {"log": ""}


# ---------------- events ----------------
@app.get("/api/events")
def list_events(request: Request, camera_id: int | None = None, limit: int = 100):
    user = request.state.user
    if camera_id is not None:
        _require_cam(user, camera_id)
    limit = max(1, min(500, limit))
    evs = db.list_events(camera_id=camera_id, limit=limit)
    scope = _user_cam_scope(user)
    if scope is not None:
        evs = [e for e in evs if e.get("camera_id") in scope]
    now = time.time()
    for e in evs:
        e["ongoing"] = e["ended_at"] is None
        e["snapshot_url"] = f"/api/events/{e['id']}/snapshot.jpg" if e.get("snapshot") else None
        e["duration"] = (e["ended_at"] or now) - e["started_at"]
    return {"events": evs}


@app.get("/api/events/{eid}/snapshot.jpg")
def event_snapshot(eid: int, request: Request):
    ev = db.get_event(eid)
    if not ev or not ev.get("snapshot"):
        raise HTTPException(404, "无快照")
    _require_cam(request.state.user, int(ev.get("camera_id") or 0))
    p = SNAPSHOT_DIR / ev["snapshot"]
    if not p.exists():
        raise HTTPException(404, "快照文件不存在")
    return FileResponse(p, media_type="image/jpeg", headers={"Cache-Control": "no-store"})


# ---------------- recordings ----------------
_REC_RE = re.compile(r"^cam(\d+)_(\d{8})_(\d{6})\.mp4$")


@app.get("/api/recordings")
def list_recordings(camera_id: int, request: Request, date: str | None = None, limit: int = 500):
    _require_cam(request.state.user, camera_id)
    if date and not re.match(r"^\d{8}$", date):
        raise HTTPException(400, "日期格式应为 YYYYMMDD")
    limit = max(1, min(2000, limit))
    items = manager.list_recordings(camera_id, date, limit)
    for it in items:
        it["url"] = f"/api/recordings/file/{camera_id}/{quote(it['file'])}"
    return {"recordings": items}


@app.get("/api/recordings/dates")
def recording_dates(camera_id: int, request: Request):
    _require_cam(request.state.user, camera_id)
    return {"dates": manager.list_dates(camera_id)}


@app.get("/api/recordings/file/{camera_id}/{filename}")
def recording_file(camera_id: int, filename: str, request: Request):
    _require_cam(request.state.user, camera_id)
    m = _REC_RE.match(filename)
    if not m or int(m.group(1)) != camera_id:
        raise HTTPException(400, "非法文件名")
    base = RECORDINGS_DIR / f"cam{camera_id}" / filename
    enc_path = base.with_name(base.name + ".enc")
    path = enc_path if enc_path.is_file() else base
    if not path.is_file():
        raise HTTPException(404, "录像不存在")
    encrypted = path is enc_path
    # 密文文件 = 16 字节 IV 头 + 与明文等长的密文
    size = path.stat().st_size - (16 if encrypted else 0)
    if size <= 0:
        raise HTTPException(404, "录像为空")
    start, end = 0, size - 1
    status = 200
    headers = {
        "Accept-Ranges": "bytes",
        "Content-Length": str(size),
        "Cache-Control": "no-store",
    }
    rng = request.headers.get("range")
    if rng and rng.startswith("bytes="):
        part = rng[6:].split(",")[0].strip()
        s, _, e = part.partition("-")
        try:
            if s == "":
                start = max(0, size - int(e))
                end = size - 1
            else:
                start = int(s)
                end = int(e) if e else size - 1
        except ValueError:
            start, end = 0, size - 1
        if start > end or start >= size or start < 0:
            return Response(status_code=416, headers={"Content-Range": f"bytes */{size}"})
        end = min(end, size - 1)
        status = 206
        headers["Content-Range"] = f"bytes {start}-{end}/{size}"
        headers["Content-Length"] = str(end - start + 1)

    if encrypted:
        def _iter():
            try:
                yield from manager.crypto.decrypt_range(path, start, end - start + 1)
            except Exception:  # noqa: BLE001
                return
    else:
        def _iter():
            with open(path, "rb") as f:
                f.seek(start)
                remaining = end - start + 1
                while remaining > 0:
                    chunk = f.read(min(1024 * 1024, remaining))
                    if not chunk:
                        break
                    remaining -= len(chunk)
                    yield chunk

    return StreamingResponse(_iter(), status_code=status, media_type="video/mp4", headers=headers)


@app.get("/api/recordings/timeline")
def recording_timeline(camera_id: int, date: str, request: Request):
    """返回某摄像头某天的 24 小时时间轴数据：录像片段区间 + 移动侦测事件标记。"""
    _require_cam(request.state.user, camera_id)
    if not re.match(r"^\d{8}$", date):
        raise HTTPException(400, "日期格式应为 YYYYMMDD")
    recs = manager.list_recordings(camera_id, date, 2000)
    recs = sorted(recs, key=lambda r: r.get("time", ""))
    rc = manager.recording_config()
    seg_len = rc["segment_seconds"]

    def _sec(t: str) -> int:
        try:
            return int(t[0:2]) * 3600 + int(t[2:4]) * 60 + int(t[4:6])
        except Exception:  # noqa: BLE001
            return 0

    segments = []
    for i, r in enumerate(recs):
        start = _sec(r["time"])
        # 新片段用实际时长；旧版完整录像缺元数据，按历史固定 300 秒兜底，避免改设置后旧时间轴被缩短
        dur = float(r.get("duration") or LEGACY_SEGMENT_SECONDS)
        end = min(86400, start + max(1, int(round(dur))))
        if i + 1 < len(recs):
            nxt = _sec(recs[i + 1]["time"])
            if nxt > start:
                end = min(end, nxt)
        if end <= start:
            end = min(86400, start + 1)
        segments.append({
            "file": r["file"],
            "time": r["time"],
            "start_sec": start,
            "end_sec": end,
            "duration": round(dur, 2),
            "size": r.get("size", 0),
            "encrypted": bool(r.get("encrypted")),
            "url": f"/api/recordings/file/{camera_id}/{quote(r['file'])}",
        })

    events = []
    for e in db.list_events(camera_id=camera_id, limit=2000):
        started = e.get("started_at") or 0
        lt = time.localtime(started)
        if time.strftime("%Y%m%d", lt) != date:
            continue
        st = lt.tm_hour * 3600 + lt.tm_min * 60 + lt.tm_sec
        dur = max(1.0, float(e.get("duration") or ((e.get("ended_at") or time.time()) - started)))
        events.append({
            "id": e["id"],
            "start_sec": st,
            "end_sec": min(86400, st + dur),
            "peak_score": e.get("peak_score") or 0,
            "ongoing": e.get("ended_at") is None,
            "snapshot_url": f"/api/events/{e['id']}/snapshot.jpg" if e.get("snapshot") else None,
        })
    return {"date": date, "camera_id": camera_id, "segment_seconds": seg_len,
            "segments": segments, "events": events}


@app.get("/api/recordings/export")
def recording_export(camera_id: int, date: str, start: int, end: int, request: Request):
    """按时间段导出录像：把该时间段内重叠的加密片段解密后无损拼接成一个 MP4 下载。"""
    _require_cam(request.state.user, camera_id)
    if not re.match(r"^\d{8}$", date):
        raise HTTPException(400, "日期格式应为 YYYYMMDD")
    if start < 0 or end > 86400 or end <= start:
        raise HTTPException(400, "时间段不合法")
    if end - start > 6 * 3600:
        raise HTTPException(400, "单次导出最长支持 6 小时")
    rc = manager.recording_config()
    seg_len = rc["segment_seconds"]
    recs = sorted(manager.list_recordings(camera_id, date, 2000), key=lambda r: r.get("time", ""))
    selected = []
    for i, r in enumerate(recs):
        t = r.get("time", "")
        try:
            rs = float(int(t[0:2]) * 3600 + int(t[2:4]) * 60 + int(t[4:6]))
        except Exception:  # noqa: BLE001
            continue
        dur = max(0.5, float(r.get("duration") or LEGACY_SEGMENT_SECONDS))
        re_ = min(86400.0, rs + dur)
        if i + 1 < len(recs):
            nt = recs[i + 1].get("time", "")
            try:
                nxt = float(int(nt[0:2]) * 3600 + int(nt[2:4]) * 60 + int(nt[4:6]))
            except Exception:
                nxt = 0.0
            if nxt > rs:
                re_ = min(re_, nxt)
        if re_ > start and rs < end:
            selected.append((r, rs, re_))
    if not selected:
        raise HTTPException(404, "所选时间段内没有录像")
    if len(selected) > 300:
        raise HTTPException(400, "所选时间段内片段过多，请缩短导出范围")

    tmpdir = Path(tempfile.mkdtemp(prefix="camhub_export_"))
    try:
        concat_lines = []
        for idx, (r, rs, re_) in enumerate(selected):
            ov_s = max(float(start), rs)
            ov_e = min(float(end), re_)
            if ov_e <= ov_s:
                continue
            base = RECORDINGS_DIR / f"cam{camera_id}" / r["file"]
            enc = base.with_name(base.name + ".enc")
            src = enc if enc.is_file() else base
            if not src.is_file():
                continue
            raw = tmpdir / f"raw_{idx:04d}.mp4"
            if src is enc:
                size = src.stat().st_size - 16
                if size <= 0:
                    continue
                with open(raw, "wb") as f:
                    for chunk in manager.crypto.decrypt_range(src, 0, size):
                        f.write(chunk)
            else:
                shutil.copyfile(src, raw)
            # 运动侦测片段之间存在时间空档，必须逐段按实际时长裁剪后再拼接
            if ov_s <= rs + 0.05 and ov_e >= re_ - 0.05:
                piece = raw
            else:
                piece = tmpdir / f"trim_{idx:04d}.mp4"
                off = max(0.0, ov_s - rs)
                dur = max(0.5, ov_e - ov_s)
                trim_cmd = [
                    "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
                    "-ss", f"{off:.3f}", "-t", f"{dur:.3f}",
                    "-i", str(raw), "-c", "copy", "-avoid_negative_ts", "make_zero",
                    "-movflags", "+faststart", str(piece),
                ]
                tp = subprocess.run(trim_cmd, capture_output=True, text=True, timeout=180)
                if tp.returncode != 0 or not piece.is_file() or piece.stat().st_size <= 0:
                    raise HTTPException(500, "导出裁剪失败：" + (tp.stderr or "").strip()[-200:])
            concat_lines.append(f"file '{piece.as_posix()}'")
        if not concat_lines:
            raise HTTPException(404, "所选时间段内没有可用录像")
        list_file = tmpdir / "concat.txt"
        list_file.write_text("\n".join(concat_lines) + "\n", encoding="utf-8")
        out = tmpdir / "export.mp4"
        cmd = [
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error",
            "-f", "concat", "-safe", "0", "-i", str(list_file),
            "-c", "copy", "-movflags", "+faststart", str(out),
        ]
        proc = subprocess.run(cmd, capture_output=True, text=True, timeout=300)
        if proc.returncode != 0 or not out.is_file() or out.stat().st_size <= 0:
            raise HTTPException(500, "导出拼接失败：" + (proc.stderr or "").strip()[-200:])
        filename = f"CamHub_cam{camera_id}_{date}_{start:06d}-{end:06d}.mp4"
        _audit(request, "导出录像", f"摄像头 #{camera_id} {date} {start}-{end}，{len(selected)} 段")
        return FileResponse(out, media_type="video/mp4", filename=filename,
                            background=BackgroundTask(shutil.rmtree, tmpdir, ignore_errors=True))
    except HTTPException:
        shutil.rmtree(tmpdir, ignore_errors=True)
        raise
    except Exception as e:  # noqa: BLE001
        shutil.rmtree(tmpdir, ignore_errors=True)
        raise HTTPException(500, f"导出失败：{e}") from e


# ---------------- settings & status ----------------
@app.get("/api/status")
def status():
    with manager._lock:  # noqa: SLF001
        st = dict(manager.stats)
    rc = manager.recording_config()
    return {
        "version": APP_VERSION,
        "used_bytes": st.get("used_bytes", 0),
        "files": st.get("files", 0),
        "enc_files": st.get("enc_files", 0),
        "plain_files": st.get("plain_files", 0),
        "free_bytes": st.get("free_bytes", 0),
        "total_bytes": st.get("total_bytes", 0),
        "limit_gb": manager.limit_gb(),
        "recordings_dir": str(RECORDINGS_DIR),
        "encryption": "AES-256-CTR",
        "record_mode": rc["mode"],
        "segment_minutes": rc["segment_minutes"],
        "segment_seconds": rc["segment_seconds"],
        "motion_pre_seconds": rc["pre_seconds"],
        "motion_post_seconds": rc["post_seconds"],
    }


@app.get("/api/settings")
def get_settings():
    cfg = manager.notify_settings()
    rc = manager.recording_config()
    out = {
        "limit_gb": manager.limit_gb(),
        "record_mode": rc["mode"],
        "segment_minutes": rc["segment_minutes"],
        "segment_seconds": rc["segment_seconds"],
        "motion_pre_seconds": rc["pre_seconds"],
        "motion_post_seconds": rc["post_seconds"],
        "app_notify_enabled": cfg["enabled"],
        "notify_types": cfg["types"],
        "notify_sensitivity": cfg["sensitivity"],
        "quiet_enabled": cfg["quiet_enabled"],
        "quiet_start": cfg["quiet_start"],
        "quiet_end": cfg["quiet_end"],
    }
    out.update(manager.app_notify_status())
    return out


def _valid_hhmm(v: str) -> bool:
    try:
        hh, mm = v.strip().split(":")
        return 0 <= int(hh) <= 23 and 0 <= int(mm) <= 59 and len(v.strip()) == 5
    except Exception:
        return False


@app.put("/api/settings")
def put_settings(body: SettingsIn, request: Request):
    changed = [k for k, v in body.model_dump().items() if v is not None]
    if body.limit_gb is not None:
        manager.set_limit_gb(body.limit_gb)
    if any(v is not None for v in (body.record_mode, body.segment_minutes,
                                   body.motion_pre_seconds, body.motion_post_seconds)):
        try:
            manager.set_recording_settings(
                mode=body.record_mode,
                segment_minutes=body.segment_minutes,
                pre_seconds=body.motion_pre_seconds,
                post_seconds=body.motion_post_seconds,
            )
        except ValueError as e:
            raise HTTPException(400, str(e)) from e
    if body.app_notify_enabled is not None:
        db.set_setting("app_notify_enabled", "1" if body.app_notify_enabled else "0")
    if body.notify_types is not None:
        types = [t.strip().lower() for t in body.notify_types if t.strip().lower() in NOTIFY_TYPES]
        # 去重并保持界面顺序
        types = [t for t in NOTIFY_TYPES if t in set(types)]
        db.set_setting("notify_types", ",".join(types))
    if body.notify_sensitivity is not None:
        sens = body.notify_sensitivity.strip().lower()
        if sens not in NOTIFY_SENSITIVITY:
            raise HTTPException(400, "通知敏感性只能是 low、medium 或 high")
        db.set_setting("notify_sensitivity", sens)
    if body.quiet_enabled is not None:
        db.set_setting("notify_quiet_enabled", "1" if body.quiet_enabled else "0")
    for field, key in (("quiet_start", "notify_quiet_start"), ("quiet_end", "notify_quiet_end")):
        v = getattr(body, field)
        if v is not None:
            v = v.strip()
            if not _valid_hhmm(v):
                raise HTTPException(400, "免打扰时间格式应为 HH:MM")
            db.set_setting(key, v)
    _audit(request, "修改设置", ", ".join(changed))
    return get_settings()


@app.get("/api/notifications")
def get_notifications(request: Request, after_id: int = 0, limit: int = 50):
    manager.note_app_poll()
    limit = max(1, min(100, int(limit or 50)))
    after_id = max(0, int(after_id or 0))
    raw = db.list_notifications(after_id, limit)
    user = request.state.user
    items = []
    next_after = after_id
    for n in raw:
        next_after = max(next_after, int(n["id"]))
        cid = n.get("camera_id")
        if cid and not _cam_allowed(user, int(cid)):
            continue
        items.append({
            "id": n["id"],
            "ts": int(n["ts"]),
            "kind": n["kind"],
            "camera_id": cid,
            "camera_name": n.get("camera_name") or "",
            "event_id": n.get("event_id") or 0,
            "title": n.get("title") or "CamHub 通知",
            "body": n.get("body") or "",
            "snapshot_url": n.get("snapshot_url") or "",
        })
    cfg = manager.notify_settings()
    return {
        "enabled": cfg["enabled"],
        "items": items,
        "next_after": next_after,
        "latest_id": db.latest_notification_id(),
    }


@app.post("/api/notify/test")
def notify_test(request: Request):
    try:
        nid = manager.send_test_notify()
    except Exception as e:  # noqa: BLE001
        _audit(request, "测试通知失败", str(e)[:200], ok=False)
        raise HTTPException(502, f"创建测试通知失败：{e}") from e
    _audit(request, "测试通知", f"已创建 APP 测试通知 #{nid}")
    return {"ok": True, "id": nid}


@app.post("/api/discover")
async def discover(request: Request, body: DiscoverIn | None = None):
    body = body or DiscoverIn()
    result = await asyncio.to_thread(discover_onvif, body.timeout, body.username.strip(), body.password)
    try:
        n = len(result.get("devices", result) if isinstance(result, dict) else result)
    except Exception:  # noqa: BLE001
        n = 0
    _audit(request, "扫描摄像头", f"发现 {n} 台设备")
    return JSONResponse(result)
