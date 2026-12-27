"""TP-LINK 摄像头本地 HTTP 管理接口（新版 Web/App 使用的 /stok=/ds 接口）。

标准 ONVIF 只暴露有限的 PTZ 角度，很多 TP-LINK 机型无法通过云台转到
“镜头朝向底座”的位置。TP-LINK 固件自带物理镜头遮蔽能力（lens_mask），
开启后镜头会真正转到遮光位置，画面变为黑屏“镜头遮蔽中”。

本模块只做一件事：用摄像头本地账号密码调用 lens_mask 开关。
账号密码从 RTSP 地址（或 ONVIF 地址）中解析，不硬编码任何凭据。
"""
from __future__ import annotations

import json
import re
import urllib.error
import urllib.parse
import urllib.request
from urllib.parse import unquote, urlparse

# TP-LINK 本地网页登录使用的固定混淆参数（前端 static/js 中的同一套算法）
_LOGIN_KEY = "RDpbLfCPsJZ7fiv"
_LOGIN_DICT = (
    "yLwVl0zKqws7LgKPRQ84Mdt708T1qQ3Ha7xv3H7NyU84p21BriUWBU43odz3iP4rBL3cD02KZciXTysVXi"
    "V8ngg6vL48rPJyAUw0HurW20xqxv9aYb4M9wK1Ae0wlro510qXeU07kV57fQMc8L6aLgMLwygtc0F10a0Dg70"
    "TOoouyFhdysuRMO51yY5ZlOZZLEal1h0t9YQW0Ko7oBwmCAHoic4HYbUyVeU3sfQ1xtXcPcf1aT303wAQhv66qzW"
)


class TplinkUnavailable(RuntimeError):
    """目标地址不是 TP-LINK 本地管理页或连接失败，可回退到 ONVIF 方案。"""


class TplinkUnsupported(RuntimeError):
    """是 TP-LINK 设备，但固件/机型不支持 lens_mask 物理镜头遮蔽。"""


class TplinkError(RuntimeError):
    """TP-LINK 本地管理接口可达，但登录或操作失败（不应静默回退）。"""


def _security_encode(password: str, keyword: str = _LOGIN_KEY, mapping: str = _LOGIN_DICT) -> str:
    """还原 TP-LINK 网页登录的 securityEncode（每次循环 k/l 都必须重置）。"""
    out = []
    g, f, h = len(password), len(keyword), len(mapping)
    for m in range(max(g, f)):
        k = 187
        l = 187
        if m >= g:
            l = ord(keyword[m])
        elif m >= f:
            k = ord(password[m])
        else:
            k = ord(password[m])
            l = ord(keyword[m])
        out.append(mapping[(k ^ l) % h])
    return "".join(out)


def _parse_creds(rtsp_url: str, onvif_url: str = ""):
    """从 RTSP/ONVIF 地址中取主机、用户名、密码；ONVIF 地址凭据可作补充。"""
    host = user = pw = ""
    try:
        p = urlparse(rtsp_url or "")
        host = p.hostname or ""
        user = unquote(p.username) if p.username else ""
        pw = unquote(p.password) if p.password else ""
    except Exception:  # noqa: BLE001
        pass
    if (not user or not pw) and onvif_url:
        try:
            q = urlparse(onvif_url)
            user = user or (unquote(q.username) if q.username else "")
            pw = pw or (unquote(q.password) if q.password else "")
            host = host or (q.hostname or "")
        except Exception:  # noqa: BLE001
            pass
    return host, user, pw


def _urlopen(req: urllib.request.Request, timeout: float):
    try:
        return urllib.request.urlopen(req, timeout=timeout)
    except urllib.error.HTTPError as exc:
        # TP-LINK 有些错误也会带 JSON body，交给调用方解析
        try:
            return exc
        except Exception:  # noqa: BLE001
            raise TplinkUnavailable(f"HTTP {exc.code}") from exc
    except Exception as exc:  # noqa: BLE001
        raise TplinkUnavailable(f"无法连接摄像头本地管理接口：{exc}") from exc


def _post_json(url: str, payload: dict, timeout: float = 6.0):
    body = json.dumps(payload, ensure_ascii=False).encode("utf-8")
    req = urllib.request.Request(
        url, data=body, method="POST",
        headers={"Content-Type": "application/json; charset=UTF-8"},
    )
    resp = _urlopen(req, timeout)
    try:
        raw = resp.read()
    except Exception as exc:  # noqa: BLE001
        raise TplinkUnavailable(f"读取摄像头本地接口响应失败：{exc}") from exc
    if isinstance(resp, urllib.error.HTTPError):
        raise TplinkUnavailable(f"摄像头本地接口返回 HTTP {resp.code}")
    text = raw.decode("utf-8", "replace")
    try:
        data = json.loads(text)
    except Exception as exc:  # noqa: BLE001
        raise TplinkUnavailable("目标地址返回的不是 TP-LINK 本地管理接口数据") from exc
    if not isinstance(data, dict):
        raise TplinkUnavailable("目标地址返回了无法识别的响应")
    return data


def _login(host: str, user: str, pw: str, timeout: float = 6.0):
    if not host:
        raise TplinkUnavailable("无法解析摄像头 IP")
    if not pw:
        # 没有密码时先看是不是 TP-LINK 网页（避免对非 TP-LINK 设备误报）
        try:
            req = urllib.request.Request(f"http://{host}/", method="GET")
            raw = _urlopen(req, min(timeout, 3.0)).read().decode("utf-8", "ignore")
        except Exception:  # noqa: BLE001
            raise TplinkUnavailable("未配置摄像头本地管理密码") from None
        if re.search(r"tp-?link|web-static|dynaform", raw, re.I):
            raise TplinkError("摄像头未在 RTSP 地址中填写管理账号密码，无法使用 TP-LINK 物理镜头遮蔽")
        raise TplinkUnavailable("未配置摄像头本地管理密码")
    payload = {
        "method": "do",
        "login": {
            "username": user or "admin",
            "password": _security_encode(pw),
            "encrypt_type": "1",
        },
    }
    data = _post_json(f"http://{host}/", payload, timeout)
    code = data.get("error_code")
    stok = data.get("stok") or ""
    if code != 0 or not stok:
        raise TplinkError(f"TP-LINK 本地登录失败（code={code}），请核对 RTSP 地址里的摄像头账号密码")
    return stok


def _ds(host: str, stok: str, payload: dict, timeout: float = 6.0):
    url = f"http://{host}/stok={urllib.parse.quote(stok, safe='')}/ds"
    data = _post_json(url, payload, timeout)
    code = data.get("error_code")
    if code == -40101:
        raise TplinkUnsupported("该 TP-LINK 机型不支持本地镜头遮蔽配置")
    if code != 0:
        raise TplinkError(f"TP-LINK 本地接口调用失败（code={code}）")
    return data


def lens_mask_state(rtsp_url: str, onvif_url: str = "", timeout: float = 6.0) -> dict:
    """读取 TP-LINK 物理镜头遮蔽状态：返回 {'enabled': bool, 'raw': ...}。"""
    host, user, pw = _parse_creds(rtsp_url, onvif_url)
    stok = _login(host, user, pw, timeout)
    data = _ds(host, stok, {"method": "get", "lens_mask": {"name": ["lens_mask_info"]}}, timeout)
    info = (data.get("lens_mask") or {}).get("lens_mask_info") or {}
    return {"enabled": str(info.get("enabled", "off")).lower() == "on", "raw": info}


def lens_mask(rtsp_url: str, enabled: bool, onvif_url: str = "", timeout: float = 6.0) -> dict:
    """开启/关闭 TP-LINK 物理镜头遮蔽（镜头转到遮光位/底座，非软件黑屏遮罩）。"""
    host, user, pw = _parse_creds(rtsp_url, onvif_url)
    stok = _login(host, user, pw, timeout)
    want = "on" if enabled else "off"
    data = _ds(
        host, stok,
        {"method": "set", "lens_mask": {"lens_mask_info": {"enabled": want}}},
        timeout,
    )
    # 回读确认（固件可能接受命令但未执行）
    state = _ds(host, stok, {"method": "get", "lens_mask": {"name": ["lens_mask_info"]}}, timeout)
    info = (state.get("lens_mask") or {}).get("lens_mask_info") or {}
    actual = str(info.get("enabled", "off")).lower() == "on"
    if actual != bool(enabled):
        raise TplinkError("TP-LINK 摄像头未执行镜头遮蔽状态切换")
    return {"ok": True, "enabled": actual, "state": info}
