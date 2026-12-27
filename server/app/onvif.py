"""局域网 ONVIF (WS-Discovery) 设备扫描 + GetStreamUri 获取真实 RTSP 地址。需要主机网络模式（multicast）才能发现设备。"""
import base64
import hashlib
import os
import re
import socket
import time
import uuid
import urllib.error
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import quote, unquote, urlparse
from urllib.request import HTTPDigestAuthHandler, HTTPPasswordMgrWithDefaultRealm, build_opener
from xml.sax.saxutils import escape as _xml_escape


def _probe_xml(mid: str) -> str:
    return f"""<?xml version="1.0" encoding="UTF-8"?>
<e:Envelope xmlns:e="http://www.w3.org/2003/05/soap-envelope"
 xmlns:w="http://schemas.xmlsoap.org/ws/2004/08/addressing"
 xmlns:d="http://schemas.xmlsoap.org/ws/2005/04/discovery"
 xmlns:dn="http://www.onvif.org/ver10/network/wsdl">
<e:Header>
 <w:MessageID>uuid:{mid}</w:MessageID>
 <w:To e:mustUnderstand="true">urn:schemas-xmlsoap-org:ws:2005:04:discovery</w:To>
 <w:Action e:mustUnderstand="true">http://schemas.xmlsoap.org/ws/2005/04/discovery/Probe</w:Action>
</e:Header>
<e:Body><d:Probe><d:Types>dn:NetworkVideoTransmitter</d:Types></d:Probe></e:Body>
</e:Envelope>"""


# ---------------- ONVIF SOAP 辅助 ----------------
_NS = (
    'xmlns:s="http://www.w3.org/2003/05/soap-envelope" '
    'xmlns:tds="http://www.onvif.org/ver10/device/wsdl" '
    'xmlns:trt="http://www.onvif.org/ver10/media/wsdl" '
    'xmlns:tr2="http://www.onvif.org/ver20/media/wsdl" '
    'xmlns:tt="http://www.onvif.org/ver10/schema" '
    'xmlns:wsse="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-secext-1.0.xsd" '
    'xmlns:wsu="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-wssecurity-utility-1.0.xsd"'
)


def _wsse_header(username: str, password: str, plain: bool = False) -> str:
    if not username:
        return ""
    created = time.strftime("%Y-%m-%dT%H:%M:%SZ", time.gmtime())
    if plain:
        return (
            '<s:Header><wsse:Security s:mustUnderstand="1"><wsse:UsernameToken>'
            f"<wsse:Username>{_xml_escape(username)}</wsse:Username>"
            '<wsse:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordText">'
            f"{_xml_escape(password)}</wsse:Password>"
            "</wsse:UsernameToken></wsse:Security></s:Header>"
        )
    nonce = os.urandom(16)
    digest = base64.b64encode(
        hashlib.sha1(nonce + created.encode("utf-8") + password.encode("utf-8")).digest()
    ).decode("ascii")
    nonce_b64 = base64.b64encode(nonce).decode("ascii")
    return (
        '<s:Header><wsse:Security s:mustUnderstand="1"><wsse:UsernameToken>'
        f"<wsse:Username>{_xml_escape(username)}</wsse:Username>"
        '<wsse:Password Type="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-username-token-profile-1.0#PasswordDigest">'
        f"{digest}</wsse:Password>"
        '<wsse:Nonce EncodingType="http://docs.oasis-open.org/wss/2004/01/oasis-200401-wss-soap-message-security-1.0#Base64Binary">'
        f"{nonce_b64}</wsse:Nonce>"
        f"<wsu:Created>{created}</wsu:Created>"
        "</wsse:UsernameToken></wsse:Security></s:Header>"
    )


def _soap(url: str, body: str, username: str = "", password: str = "", timeout: float = 4.0, plain: bool = False) -> str:
    payload = (
        f'<?xml version="1.0" encoding="UTF-8"?>'
        f"<s:Envelope {_NS}>{_wsse_header(username, password, plain)}<s:Body>{body}</s:Body></s:Envelope>"
    ).encode("utf-8")
    req = urllib.request.Request(
        url, data=payload, method="POST",
        headers={"Content-Type": 'application/soap+xml; charset=utf-8'},
    )
    handlers = []
    if username:
        mgr = HTTPPasswordMgrWithDefaultRealm()
        mgr.add_password(None, url, username, password)
        handlers.append(HTTPDigestAuthHandler(mgr))
    opener = build_opener(*handlers)
    try:
        with opener.open(req, timeout=timeout) as resp:
            return resp.read().decode("utf-8", "ignore")
    except urllib.error.HTTPError as exc:
        try:
            raw = exc.read().decode("utf-8", "ignore")
        except Exception:  # noqa: BLE001
            raw = ""
        if "NotAuthorized" in raw or "Not Authorized" in raw or "Authority failure" in raw:
            raise RuntimeError("ONVIF 认证失败：用户名或密码错误") from exc
        if exc.code in (401, 403):
            raise RuntimeError("ONVIF 认证失败（401/403），请检查用户名和密码") from exc
        m = re.search(r"<(?:[\w-]+:)?Text[^>]*>([^<]+)</", raw)
        reason = m.group(1).strip() if m else ""
        raise RuntimeError(f"ONVIF 服务返回 HTTP {exc.code}" + (f"（{reason}）" if reason else "")) from exc
    except Exception as exc:  # noqa: BLE001
        raise RuntimeError(f"连接 ONVIF 服务失败：{exc}") from exc


def _service_xaddr(device_xaddr: str, category: str, username: str, password: str,
                   timeout: float) -> str:
    """从 GetCapabilities 响应中读取指定服务分类的 XAddr（找不到返回空串）。

    依次尝试：匿名、带认证（WS-Security PasswordDigest）、带认证（PasswordText 兼容旧固件）。
    """
    cap_body = f"<tds:GetCapabilities><tds:Category>{category}</tds:Category></tds:GetCapabilities>"
    pat = rf"<(?:[\w-]+:)?{category}(?:\s[^>]*)?>\s*<(?:[\w-]+:)?XAddr>([^<]+)</"
    tries = [("", "", False)]
    if username or password:
        tries.append((username, password, False))
        tries.append((username, password, True))
    for u, pw, pl in tries:
        try:
            xml = _soap(device_xaddr, cap_body, u, pw, timeout, plain=pl)
            m = re.search(pat, xml)
            if m:
                return m.group(1).strip()
        except Exception:  # noqa: BLE001
            continue
    return ""


def _media_xaddr(device_xaddr: str, username: str, password: str, timeout: float) -> str:
    # 先匿名取（TP-LINK 等设备无认证即可返回 XAddr），失败再带认证取
    x = _service_xaddr(device_xaddr, "Media", username, password, timeout)
    if x:
        return x
    p = urlparse(device_xaddr)
    return f"{p.scheme}://{p.netloc}/onvif/service"


def normalize_onvif_url(url: str, strip_creds: bool = False) -> str:
    """规范化用户填写的 ONVIF 设备服务地址：补 http:// 与默认 /onvif/device_service 路径。

    默认保留地址里的可选账号密码（http://user:pass@ip:port/...），供 ONVIF 认证使用；
    strip_creds=True 时去掉账号信息，用于实际发出 SOAP 请求的 URL。
    """
    u = (url or "").strip()
    if not u:
        return ""
    if "://" not in u:
        u = "http://" + u
    p = urlparse(u)
    scheme = (p.scheme or "").lower()
    if scheme not in ("http", "https"):
        raise ValueError("ONVIF 地址必须以 http:// 或 https:// 开头")
    host = p.hostname or ""
    if not host:
        raise ValueError("ONVIF 地址格式不正确，示例：192.168.1.50:8080/onvif/device_service")
    if ":" in host and not host.startswith("["):
        host = f"[{host}]"
    userinfo = ""
    if not strip_creds and p.username is not None:
        userinfo = quote(unquote(p.username), safe="")
        if p.password is not None:
            userinfo += ":" + quote(unquote(p.password), safe="")
        userinfo += "@"
    netloc = userinfo + host + (f":{p.port}" if p.port else "")
    path = p.path or ""
    if not path or path == "/":
        path = "/onvif/device_service"
    out = f"{scheme}://{netloc}{path}"
    if p.query:
        out += f"?{p.query}"
    return out


def _onvif_hint_creds(url: str):
    """从用户填写的 ONVIF 地址里提取可选账号密码（格式 http://user:pass@ip:port/...）。"""
    u = (url or "").strip()
    if not u:
        return "", ""
    if "://" not in u:
        u = "http://" + u
    try:
        p = urlparse(u)
    except Exception:  # noqa: BLE001
        return "", ""
    return (unquote(p.username) if p.username else ""), (unquote(p.password) if p.password else "")


def _with_auth(uri: str, username: str, password: str) -> str:
    if not username:
        return uri
    p = urlparse(uri)
    if p.username:
        return uri
    netloc = p.hostname or ""
    if p.port:
        netloc += f":{p.port}"
    auth = f"{quote(username, safe='')}:{quote(password, safe='')}@"
    out = f"{p.scheme}://{auth}{netloc}{p.path or ''}"
    if p.query:
        out += f"?{p.query}"
    return out


def _parse_profiles(xml: str):
    profiles = []
    for m in re.finditer(
        r"<(?:[\w-]+:)?Profiles\b[^>]*\btoken=\"([^\"]+)\"[^>]*>(.*?)</(?:[\w-]+:)?Profiles>", xml, re.S
    ):
        token, inner = m.group(1), m.group(2)
        nm = re.search(r"<(?:[\w-]+:)?Name>([^<]*)</", inner)
        profiles.append({"token": token, "name": (nm.group(1).strip() if nm else "") or token})
    if not profiles:
        for m in re.finditer(r"<(?:[\w-]+:)?Profiles\b[^>]*\btoken=\"([^\"]+)\"[^>]*/?\s*>", xml):
            profiles.append({"token": m.group(1), "name": m.group(1)})
    return profiles


def _soap_caller(base: str, username: str, password: str, timeout: float):
    def call(body: str) -> str:
        try:
            return _soap(base, body, username, password, timeout)
        except RuntimeError as exc:
            if "认证失败" in str(exc):
                return _soap(base, body, username, password, timeout, plain=True)
            raise
    return call


def _streams_from_profiles(profiles, call, get_uri_body):
    streams = []
    for pr in profiles:
        try:
            rxml = call(get_uri_body(pr["token"]))
        except Exception:  # noqa: BLE001
            continue
        um = re.search(r"<(?:[\w-]+:)?Uri>([^<]+)</", rxml)
        if um:
            streams.append({"token": pr["token"], "name": pr["name"], "uri": um.group(1).strip()})
    return streams


def _get_streams_media1(device_xaddr: str, username: str, password: str, timeout: float):
    media = _media_xaddr(device_xaddr, username, password, timeout)
    call = _soap_caller(media, username, password, timeout)
    profiles = _parse_profiles(call("<trt:GetProfiles/>"))
    if not profiles:
        raise RuntimeError("Media 服务未返回可用 Profile")

    def body(token: str) -> str:
        return (
            "<trt:GetStreamUri><trt:StreamSetup><tt:Stream>RTP-Unicast</tt:Stream>"
            "<tt:Transport><tt:Protocol>RTSP</tt:Protocol></tt:Transport></trt:StreamSetup>"
            f"<trt:ProfileToken>{_xml_escape(token)}</trt:ProfileToken></trt:GetStreamUri>"
        )

    return _streams_from_profiles(profiles, call, body)


def _media2_profiles(device_xaddr: str, username: str, password: str, timeout: float):
    """Media2（ver20）GetProfiles：依次尝试带 Type=All 与不带参数的请求形状。"""
    endpoints = []
    x2 = _service_xaddr(device_xaddr, "Media2", username, password, timeout)
    if x2:
        endpoints.append(x2)
    try:
        x1 = _media_xaddr(device_xaddr, username, password, timeout)
    except Exception:  # noqa: BLE001
        x1 = ""
    if x1 and x1 not in endpoints:
        endpoints.append(x1)
    last_err = None
    for ep in endpoints:
        call = _soap_caller(ep, username, password, timeout)
        for req in ("<tr2:GetProfiles><tr2:Type>All</tr2:Type></tr2:GetProfiles>", "<tr2:GetProfiles/>"):
            try:
                profiles = _parse_profiles(call(req))
                if profiles:
                    return ep, call, profiles
            except Exception as exc:  # noqa: BLE001
                last_err = exc
    raise RuntimeError(f"Media2 服务取流失败：{last_err}" if last_err else "设备未提供 Media2 服务")


def _get_streams_media2(device_xaddr: str, username: str, password: str, timeout: float):
    ep, call, profiles = _media2_profiles(device_xaddr, username, password, timeout)

    def body(token: str) -> str:
        # Media2 的 GetStreamUri 使用 Protocol + ProfileToken；不同固件对协议写法略有差异
        return (
            f"<tr2:GetStreamUri><tr2:Protocol>RtspUnicast</tr2:Protocol>"
            f"<tr2:ProfileToken>{_xml_escape(token)}</tr2:ProfileToken></tr2:GetStreamUri>"
        )

    streams = _streams_from_profiles(profiles, call, body)
    if streams:
        return streams
    # 少数固件 Media2 下仍接受 RTSP 协议值
    def body_rtsp(token: str) -> str:
        return (
            f"<tr2:GetStreamUri><tr2:Protocol>RTSP</tr2:Protocol>"
            f"<tr2:ProfileToken>{_xml_escape(token)}</tr2:ProfileToken></tr2:GetStreamUri>"
        )
    return _streams_from_profiles(profiles, call, body_rtsp)


def get_streams(device_xaddr: str, username: str = "", password: str = "", timeout: float = 4.0):
    """通过 ONVIF 取各 Profile 的 RTSP 地址：先 Media（ver10），失败时回退 Media2（ver20）。"""
    if not username and not password:
        raise RuntimeError("未填写 ONVIF 用户名和密码")
    err1 = None
    try:
        streams = _get_streams_media1(device_xaddr, username, password, timeout)
        if streams:
            return [{"token": st["token"], "name": st["name"],
                     "uri": _with_auth(st["uri"], username, password)} for st in streams]
    except Exception as exc:  # noqa: BLE001
        err1 = exc
    try:
        streams = _get_streams_media2(device_xaddr, username, password, timeout)
        if streams:
            return [{"token": st["token"], "name": st["name"],
                     "uri": _with_auth(st["uri"], username, password)} for st in streams]
    except Exception as exc:  # noqa: BLE001
        err2 = exc
    else:
        err2 = None
    if err1 and err2:
        raise RuntimeError(f"Media 取流失败（{err1}）；Media2 回退也失败（{err2}）")
    if err1:
        raise RuntimeError(str(err1))
    if err2:
        raise RuntimeError(str(err2))
    raise RuntimeError("设备未返回可用的 RTSP 流")


# 注意：TP-LINK 等设备的 ONVIF PTZ 服务只接受 ver10 命名空间，ver20 的 ContinuousMove 会返回 HTTP 500
_PTZ_NS_URI = "http://www.onvif.org/ver10/ptz/wsdl"
_PTZ_PREFIX = f'xmlns:tptz="{_PTZ_NS_URI}" xmlns:tt="http://www.onvif.org/ver10/schema"'

# 方向 -> (Pan x: 右正左负, Tilt y: 上正下负, Zoom: 放大正缩小负)
_PTZ_DIRS = {
    "up": (0.0, 1.0, 0.0),
    "down": (0.0, -1.0, 0.0),
    "left": (-1.0, 0.0, 0.0),
    "right": (1.0, 0.0, 0.0),
    "up-left": (-1.0, 1.0, 0.0),
    "up-right": (1.0, 1.0, 0.0),
    "down-left": (-1.0, -1.0, 0.0),
    "down-right": (1.0, -1.0, 0.0),
    "zoom_in": (0.0, 0.0, 1.0),
    "zoom_out": (0.0, 0.0, -1.0),
}

_ptz_cache = {}
_ptz_cache_lock = __import__("threading").Lock()


def _norm_xaddr_host(xaddr: str, ip: str) -> str:
    """把 XAddr 里的主机名替换为摄像头 IP（部分设备会返回不可解析的主机名）。"""
    try:
        pu = urlparse(xaddr)
    except Exception:  # noqa: BLE001
        return xaddr
    host = pu.hostname or ""
    if not host or host == ip or re.fullmatch(r"\d{1,3}(?:\.\d{1,3}){3}", host):
        return xaddr
    netloc = ip + (f":{pu.port}" if pu.port else "")
    out = f"{pu.scheme}://{netloc}{pu.path or ''}"
    if pu.query:
        out += f"?{pu.query}"
    return out


def _rtsp_creds(rtsp_url: str):
    p = urlparse(rtsp_url or "")
    host = p.hostname or ""
    user = unquote(p.username) if p.username else ""
    pw = unquote(p.password) if p.password else ""
    return host, user, pw


def _ptz_xaddr(device_xaddr: str, username: str, password: str, timeout: float = 3.0):
    body = "<tds:GetCapabilities><tds:Category>PTZ</tds:Category></tds:GetCapabilities>"
    pat = r"<(?:[\w-]+:)?PTZ(?:\s[^>]*)?>\s*<(?:[\w-]+:)?XAddr>([^<]+)</"
    for u, pw, plain in (("", "", False), (username, password, False), (username, password, True)):
        if not u and not pw and plain:
            continue
        try:
            xml = _soap(device_xaddr, body, u, pw, timeout, plain=plain)
        except Exception:  # noqa: BLE001
            continue
        m = re.search(pat, xml)
        if m:
            return m.group(1).strip()
    return ""


def _media_profile_token(device_xaddr: str, username: str, password: str, timeout: float = 3.0) -> str:
    # 先走 Media（ver10），失败再回退 Media2（ver20）；TP-LINK 偶发超时，整体最多尝试 3 次
    for attempt in range(3):
        try:
            media = _media_xaddr(device_xaddr, username, password, timeout)
            body = "<trt:GetProfiles/>"
            xml = ""
            for plain in (False, True):
                try:
                    xml = _soap(media, body, username, password, timeout, plain=plain)
                    break
                except RuntimeError as exc:
                    if plain or "认证失败" not in str(exc):
                        continue
                except Exception:  # noqa: BLE001
                    continue
            m = re.search(r"<(?:[\w-]+:)?Profiles\b[^>]*\btoken=\"([^\"]+)\"", xml)
            if m:
                return m.group(1)
        except Exception:  # noqa: BLE001
            pass
        try:
            _ep, _call, profiles = _media2_profiles(device_xaddr, username, password, timeout)
            if profiles:
                return profiles[0]["token"]
        except Exception:  # noqa: BLE001
            pass
        if attempt < 2:
            time.sleep(0.35 * (attempt + 1))
    raise RuntimeError("读取摄像头媒体配置（GetProfiles）失败（已重试 3 次）")


def _ptz_relative_move_broken_model(device_xaddr: str, username: str, password: str) -> bool:
    """读取设备型号，识别 RelativeMove 行为异常的 TP-LINK 机型。"""
    try:
        xml = _soap(device_xaddr, "<tds:GetDeviceInformation/>", username, password, 3)
    except Exception:  # noqa: BLE001
        return False
    m = re.search(r"<(?:[\w-]+:)?Model>([^<]+)</", xml)
    model = m.group(1).strip().upper() if m else ""
    return model.startswith("TL-IPC44AW")


def _ptz_ctx(rtsp_url: str, onvif_url: str = ""):
    """解析摄像头 RTSP 地址里的 IP/账号，探测 ONVIF PTZ 服务与 ProfileToken，并缓存。

    onvif_url 可选：用户手动填写的 ONVIF 设备服务地址（如 http://192.168.1.50:8000/onvif/device_service），
    用于 ONVIF 不在 80/2020 端口或路径非标准的设备。
    """
    host, user, pw = _rtsp_creds(rtsp_url)
    if not host:
        raise RuntimeError("无法从 RTSP 地址解析摄像头 IP")
    hint_user, hint_pw = _onvif_hint_creds(onvif_url)
    if hint_user or hint_pw:
        user = hint_user or user
        pw = hint_pw or pw
    try:
        custom = normalize_onvif_url(onvif_url, strip_creds=True)
    except ValueError as exc:
        raise RuntimeError(str(exc)) from exc
    key = (host, user, pw, custom)
    now = time.time()
    with _ptz_cache_lock:
        cached = _ptz_cache.get(key)
    if cached and now - cached["ts"] < 600:
        return cached
    candidates = []
    if custom:
        candidates.append(custom)
    for u in (
        f"http://{host}:2020/onvif/device_service",
        f"http://{host}/onvif/device_service",
        f"http://{host}:80/onvif/device_service",
    ):
        if u not in candidates:
            candidates.append(u)
    last_err = None
    reached = False
    for dev in candidates:
        try:
            ptz = _ptz_xaddr(dev, user, pw)
        except Exception as exc:  # noqa: BLE001
            last_err = exc
            continue
        reached = True
        if not ptz:
            continue
        ptz = _norm_xaddr_host(ptz, host)
        try:
            token = _media_profile_token(dev, user, pw)
        except Exception as exc:  # noqa: BLE001
            raise RuntimeError(f"读取摄像头云台配置失败：{exc}") from exc
        # 实测 TL-IPC44AW-COLOR：RelativeMove 会忽略方向符号（左右都朝左，上下方向相反），
        # 且在水平限位返回 500；ContinuousMove 的方向本身符合 ONVIF 标准，可正常工作。
        relative_broken = _ptz_relative_move_broken_model(dev, user, pw)
        ctx = {"dev": dev, "ptz": ptz, "token": token, "user": user, "pw": pw,
               "relative_broken": relative_broken, "ts": now}
        with _ptz_cache_lock:
            _ptz_cache[key] = ctx
        return ctx
    if reached:
        raise RuntimeError("该摄像头未提供 ONVIF 云台服务（可能是固定镜头机型，或需在摄像头后台开启 ONVIF 云台）")
    if custom:
        raise RuntimeError(f"无法通过 ONVIF 地址 {custom} 读取摄像头云台能力（已尝试默认地址）：{last_err}")
    raise RuntimeError(f"无法读取摄像头 ONVIF 能力：{last_err}")


def _ptz_call(ctx: dict, body: str, timeout: float = 3.0) -> str:
    """调用 PTZ 服务；局域网摄像头偶发连接超时/重置时短暂退避重试。"""
    last = None
    for attempt in range(3):
        try:
            try:
                return _soap(ctx["ptz"], body, ctx["user"], ctx["pw"], timeout)
            except RuntimeError as exc:
                if "认证失败" in str(exc):
                    return _soap(ctx["ptz"], body, ctx["user"], ctx["pw"], timeout, plain=True)
                raise
        except RuntimeError as exc:
            last = exc
            msg = str(exc)
            transient = ("连接 ONVIF 服务失败" in msg) or ("HTTP 5" in msg) or ("timed out" in msg.lower())
            if not transient or attempt >= 2:
                raise
            time.sleep(0.35 * (attempt + 1))
    raise last


def _fmt(v: float) -> str:
    """格式化速度/位移数值：去掉多余的 0（部分固件对 "0.00" 这类写法解析不稳定）。"""
    return f"{v:.3f}".rstrip("0").rstrip(".") or "0"


def _ptz_status_pos(ctx: dict, token: str):
    """读取云台当前 Pan/Tilt/Zoom 坐标（同时用于边界判断与保存原位）。"""
    try:
        xml = _ptz_call(
            ctx,
            f"<tptz:GetStatus {_PTZ_PREFIX}><tptz:ProfileToken>{token}</tptz:ProfileToken></tptz:GetStatus>",
        )
    except Exception:  # noqa: BLE001
        return None
    m = re.search(r"<(?:[\w-]+:)?PanTilt\b([^>]*)>", xml)
    if not m:
        return None
    attrs = m.group(1)
    mx = re.search(r'\bx="([^"]+)"', attrs)
    my = re.search(r'\by="([^"]+)"', attrs)
    if not mx or not my:
        return None
    try:
        x, y = float(mx.group(1)), float(my.group(1))
    except ValueError:
        return None
    zoom = 0.0
    mz = re.search(r"<(?:[\w-]+:)?Zoom\b([^>]*)>", xml)
    if mz:
        vz = re.search(r'\bx="([^"]+)"', mz.group(1))
        if vz:
            try:
                zoom = float(vz.group(1))
            except ValueError:
                pass
    return {"x": x, "y": y, "zoom": zoom}


def _ptz_status_xy(ctx: dict, token: str):
    """读取云台当前 Pan/Tilt 坐标（用于识别已到边界，避免无意义的边界报错）。"""
    pos = _ptz_status_pos(ctx, token)
    if not pos:
        return None
    return pos["x"], pos["y"]


def ptz_get_position(rtsp_url: str, onvif_url: str = ""):
    """读取摄像头当前云台坐标；不支持状态查询时返回 None。"""
    ctx = _ptz_ctx(rtsp_url, onvif_url)
    token = _xml_escape(ctx["token"])
    pos = _ptz_status_pos(ctx, token)
    if not pos:
        return None
    return {"x": round(pos["x"], 6), "y": round(pos["y"], 6), "zoom": round(pos["zoom"], 6)}


def ptz_goto_position(rtsp_url: str, x: float, y: float, zoom: float = 0.0, speed: float = 0.6,
                      onvif_url: str = ""):
    """把云台移动到指定绝对坐标（用于一键恢复已保存的原位）。"""
    ctx = _ptz_ctx(rtsp_url, onvif_url)
    token = _xml_escape(ctx["token"])
    speed = max(0.05, min(1.0, float(speed)))
    body = (
        f"<tptz:AbsoluteMove {_PTZ_PREFIX}><tptz:ProfileToken>{token}</tptz:ProfileToken>"
        f'<tptz:Position><tt:PanTilt x="{_fmt(float(x))}" y="{_fmt(float(y))}"/>'
        f'<tt:Zoom x="{_fmt(float(zoom))}"/></tptz:Position>'
        f'<tptz:Speed><tt:PanTilt x="{_fmt(speed)}" y="{_fmt(speed)}"/>'
        f'<tt:Zoom x="{_fmt(speed)}"/></tptz:Speed></tptz:AbsoluteMove>'
    )
    _ptz_call(ctx, body)
    return {"ok": True, "mode": "absolute", "position": {"x": x, "y": y, "zoom": zoom}}


def ptz_home(rtsp_url: str, speed: float = 0.6, onvif_url: str = ""):
    """设备不支持保存的原位时，兜底回到出厂居中位置（Pan=0, Tilt=0, Zoom=0）。"""
    try:
        r = ptz_goto_position(rtsp_url, 0.0, 0.0, 0.0, speed, onvif_url)
        return {"ok": True, "direction": "home", **r}
    except Exception as abs_err:  # noqa: BLE001
        ctx = _ptz_ctx(rtsp_url, onvif_url)
        token = _xml_escape(ctx["token"])
        home_body = (
            f"<tptz:GotoHomePosition {_PTZ_PREFIX}><tptz:ProfileToken>{token}</tptz:ProfileToken>"
            '<tptz:Speed><tt:PanTilt x="0.5" y="0.5"/><tt:Zoom x="0.5"/></tptz:Speed>'
            "</tptz:GotoHomePosition>"
        )
        try:
            _ptz_call(ctx, home_body)
            return {"ok": True, "direction": "home", "mode": "home"}
        except Exception as home_err:  # noqa: BLE001
            raise RuntimeError(f"摄像头不支持恢复原位：{abs_err}；{home_err}") from abs_err


def ptz_move(rtsp_url: str, direction: str, speed: float = 0.3, duration: float = 0.5,
             onvif_url: str = ""):
    """云台控制：direction 为 up/down/left/right/四角/zoom_in/zoom_out/stop/home。

    优先用 RelativeMove（每次点击转动固定角度后自动停止，适合方向按键）；
    若设备拒绝 RelativeMove 则退回 ContinuousMove + Stop；home 走 AbsoluteMove 归零。
    """
    if direction == "home":
        return ptz_home(rtsp_url, speed, onvif_url)
    if direction not in _PTZ_DIRS and direction != "stop":
        raise RuntimeError("不支持的云台方向")
    ctx = _ptz_ctx(rtsp_url, onvif_url)
    token = _xml_escape(ctx["token"])
    stop_body = (
        f"<tptz:Stop {_PTZ_PREFIX}><tptz:ProfileToken>{token}</tptz:ProfileToken>"
        "<tptz:PanTilt>true</tptz:PanTilt><tptz:Zoom>true</tptz:Zoom></tptz:Stop>"
    )
    if direction == "stop":
        _ptz_call(ctx, stop_body)
        return {"ok": True, "stopped": True}
    px, py, pz = _PTZ_DIRS[direction]
    relative_broken = bool(ctx.get("relative_broken"))
    speed = max(0.05, min(1.0, float(speed)))
    dur = max(0.1, min(3.0, float(duration)))
    step = max(0.01, min(0.2, speed * 0.10))  # 单次点击的位移量（占整个转动范围的比例），默认约 3%

    # 该机型 GetStatus 的坐标方向与 ONVIF 速度方向相反：
    # 速度 +x（向右）会让坐标 x 减小，速度 +y（向上）会让坐标 y 减小。
    # 先查当前坐标，已在极限位置时直接返回成功，避免固件对边界移动返回 500。
    if relative_broken and (px or py):
        pos = _ptz_status_xy(ctx, token)
        if pos:
            x, y = pos
            if px and ((px > 0 and x <= -0.999) or (px < 0 and x >= 0.999)):
                px = 0.0
            if py and ((py > 0 and y <= -0.999) or (py < 0 and y >= 0.999)):
                py = 0.0
            if not px and not py and not pz:
                return {"ok": True, "direction": direction, "mode": "limit",
                        "at_limit": True}

    # 1) RelativeMove：相对当前位置转动固定步长，设备到达后自动停止
    #    TL-IPC44AW-COLOR 的 RelativeMove 会忽略方向符号且存在边界 500 问题，
    #    因此该机型直接走 ContinuousMove（方向标准、动作稳定）。
    trans = ""
    spd = ""
    if px or py:
        trans += f'<tt:PanTilt x="{_fmt(px * step)}" y="{_fmt(py * step)}"/>'
        spd += f'<tt:PanTilt x="{_fmt(px * speed)}" y="{_fmt(py * speed)}"/>'
    if pz:
        trans += f'<tt:Zoom x="{_fmt(pz * step)}"/>'
        spd += f'<tt:Zoom x="{_fmt(pz * speed)}"/>'
    rel_body = (
        f"<tptz:RelativeMove {_PTZ_PREFIX}><tptz:ProfileToken>{token}</tptz:ProfileToken>"
        f"<tptz:Translation>{trans}</tptz:Translation><tptz:Speed>{spd}</tptz:Speed></tptz:RelativeMove>"
    )
    if not relative_broken:
        try:
            _ptz_call(ctx, rel_body)
            return {"ok": True, "direction": direction, "mode": "relative", "step": step}
        except Exception:  # noqa: BLE001
            pass

    # 2) 回退：ContinuousMove（ver10）持续转动 duration 秒后主动 Stop
    def _continuous(vx: float, vy: float, vz: float, wait: float):
        vel = ""
        if vx or vy:
            vel += f'<tt:PanTilt x="{_fmt(vx)}" y="{_fmt(vy)}"/>'
        if vz:
            vel += f'<tt:Zoom x="{_fmt(vz)}"/>'
        cm_body = (
            f"<tptz:ContinuousMove {_PTZ_PREFIX}><tptz:ProfileToken>{token}</tptz:ProfileToken>"
            f"<tptz:Velocity>{vel}</tptz:Velocity></tptz:ContinuousMove>"
        )
        _ptz_call(ctx, cm_body)
        time.sleep(wait)
        try:
            _ptz_call(ctx, stop_body)
        except Exception:  # noqa: BLE001
            pass

    # 实测该机型在 ContinuousMove 同时带 Pan/Tilt 时只响应 Pan，对角方向拆成两次单轴移动
    if relative_broken and px and py:
        _continuous(px * speed, 0.0, 0.0, dur)
        _continuous(0.0, py * speed, 0.0, dur)
        return {"ok": True, "direction": direction, "mode": "continuous", "duration": dur * 2,
                "diagonal_split": True}
    _continuous(px * speed, py * speed, pz * speed, dur)
    return {"ok": True, "direction": direction, "mode": "continuous", "duration": dur}


def ptz_tilt_bottom(rtsp_url: str, speed: float = 0.8, max_wait: float = 8.0,
                    onvif_url: str = "", invert: bool = False):
    """镜头遮蔽：用 ContinuousMove 把云台镜头转向底座（默认向下，倒装相机向上），随后 Stop。

    - 默认 y=-speed 为向下、坐标到 -1；部分 TP-LINK 机型（relative_broken）GetStatus 的 Tilt 坐标方向相反，
      向下时坐标到 +1。
    - invert=True 用于倒装（吸顶倒挂）摄像头：速度方向改为 +speed，目标坐标符号相应取反。
    - 部分机型在已经到达限位时再次 ContinuousMove 会返回畸形 500，因此先读坐标，已在目标限位就直接成功；
      到位后再保持一小段时间，确保镜头完全收进底座，然后停止。
    """
    ctx = _ptz_ctx(rtsp_url, onvif_url)
    token = _xml_escape(ctx["token"])
    speed = max(0.2, min(1.0, float(speed)))
    stop_body = (
        f"<tptz:Stop {_PTZ_PREFIX}><tptz:ProfileToken>{token}</tptz:ProfileToken>"
        "<tptz:PanTilt>true</tptz:PanTilt><tptz:Zoom>true</tptz:Zoom></tptz:Stop>"
    )
    rel_broken = bool(ctx.get("relative_broken"))
    vel_y = speed if invert else -speed
    # 正常机型：向下/向上时 GetStatus 坐标分别到 -1/+1；relative_broken 机型坐标方向相反
    target_y = (1.0 if invert else -1.0) * (-1.0 if rel_broken else 1.0)

    def _at_target(pos):
        return bool(pos) and abs(float(pos["y"]) - target_y) <= 0.02

    pre = _ptz_status_pos(ctx, token)
    if _at_target(pre):
        return {"ok": True, "direction": "bottom", "invert": bool(invert),
                "seconds": 0.0, "status": True, "stable": 0, "already": True,
                "position": pre}
    cm_body = (
        f"<tptz:ContinuousMove {_PTZ_PREFIX}><tptz:ProfileToken>{token}</tptz:ProfileToken>"
        f'<tptz:Velocity><tt:PanTilt x="0" y="{_fmt(vel_y)}"/></tptz:Velocity></tptz:ContinuousMove>'
    )
    started = time.time()
    try:
        _ptz_call(ctx, cm_body)
    except Exception:  # noqa: BLE001
        # 固件在接近/到达限位时可能返回 500 或畸形响应，通过状态确认是否已到位
        cur = _ptz_status_pos(ctx, token)
        if not _at_target(cur):
            raise
    last_y = pre["y"] if pre else None
    stable = 0
    status_ok = pre is not None
    at_since = None
    try:
        while time.time() - started < max_wait:
            time.sleep(0.3)
            pos = _ptz_status_pos(ctx, token)
            if not pos:
                if time.time() - started >= 4.0:
                    break
                continue
            status_ok = True
            y = float(pos["y"])
            if last_y is not None and abs(y - last_y) < 0.0015:
                stable += 1
            else:
                stable = 0
            last_y = y
            if _at_target(pos):
                if at_since is None:
                    at_since = time.time()
                # 到达限位后继续顶住约 1.5 秒，让镜头完整收进底座；不宜过久，部分机型会自动回弹
                if time.time() - at_since >= 1.5:
                    break
            else:
                at_since = None
    finally:
        try:
            _ptz_call(ctx, stop_body)
        except Exception:  # noqa: BLE001
            pass
    return {"ok": True, "direction": "bottom", "invert": bool(invert),
            "seconds": round(time.time() - started, 2),
            "status": status_ok, "stable": stable, "position": _ptz_status_pos(ctx, token)}

def discover_onvif(timeout: float = 4.0, username: str = "", password: str = ""):
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        try:
            sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)
        except OSError:
            pass
        sock.settimeout(0.5)
        mid = uuid.uuid4().hex
        msg = _probe_xml(mid).encode("utf-8")
        try:
            sock.sendto(msg, ("239.255.255.250", 3702))
        except OSError as e:
            return {"devices": [], "error": f"发送组播探测失败（Docker 可能为 bridge 网络；把容器网络类型改为 Host 后再试）：{e}"}
        devices = {}
        t0 = time.time()
        while time.time() - t0 < timeout:
            try:
                data, addr = sock.recvfrom(65535)
            except socket.timeout:
                continue
            except OSError:
                break
            text = data.decode("utf-8", "ignore")
            m = re.search(r"<(?:[\w-]+:)?XAddrs>([^<]+)</", text)
            if not m:
                continue
            xaddrs = [x for x in m.group(1).split() if x]
            if not xaddrs:
                continue
            scopes_m = re.search(r"<(?:[\w-]+:)?Scopes>([^<]+)</", text)
            scopes = unquote(scopes_m.group(1)) if scopes_m else ""
            ip_match = re.search(r"(\d{1,3}(?:\.\d{1,3}){3})", xaddrs[0])
            ip = ip_match.group(1) if ip_match else addr[0]

            def _scope(kind):
                mm = re.search(rf"onvif://www\.onvif\.org/{kind}/([^/\s]+)", scopes)
                return mm.group(1) if mm else ""

            def _norm(u: str) -> str:
                pu = urlparse(u)
                host = pu.hostname or ""
                if not host or host == ip or re.fullmatch(r"\d{1,3}(?:\.\d{1,3}){3}", host):
                    return u
                netloc = ip + (f":{pu.port}" if pu.port else "")
                return f"{pu.scheme}://{netloc}{pu.path}"

            xaddrs = [_norm(x) for x in xaddrs]
            devices[ip] = {
                "ip": ip,
                "xaddrs": xaddrs,
                "name": _scope("name") or _scope("hardware") or ip,
                "hardware": _scope("hardware"),
                "streams": [],
                "stream_error": "",
            }
    finally:
        sock.close()

    dev_list = sorted(devices.values(), key=lambda d: [int(x) for x in d["ip"].split(".")])

    # 并发向各设备查询 GetStreamUri
    def _fill(dev):
        try:
            dev["streams"] = get_streams(dev["xaddrs"][0], username, password, timeout=min(4.0, max(2.0, timeout)))
        except Exception as exc:  # noqa: BLE001
            dev["stream_error"] = str(exc)
        return dev

    if dev_list:
        with ThreadPoolExecutor(max_workers=8) as ex:
            list(ex.map(_fill, dev_list))

    return {"devices": dev_list, "error": None}
