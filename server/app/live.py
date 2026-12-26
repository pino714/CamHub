"""低延迟实时流广播：把 ffmpeg 输出的 fMP4 按 moof+mdat 分片广播给 MSE 客户端。"""
import asyncio
import threading
from collections import deque

MAX_BUF = 4 * 1024 * 1024


class LiveSub:
    __slots__ = ("cid", "loop", "queue")

    def __init__(self, cid: int, loop: asyncio.AbstractEventLoop, queue: asyncio.Queue):
        self.cid = cid
        self.loop = loop
        self.queue = queue


def _put_nowait(q: asyncio.Queue, item):
    try:
        q.put_nowait(item)
    except asyncio.QueueFull:
        pass


class LiveHub:
    """每个摄像头维护一份 fMP4 init segment / 最近分片，以及当前订阅者。"""

    def __init__(self):
        self._lock = threading.RLock()
        self._cams: dict[int, dict] = {}

    def _state(self, cid: int) -> dict:
        st = self._cams.get(cid)
        if st is None:
            st = {
                "buf": bytearray(),
                "ftyp": None,
                "moov": None,
                "init": None,
                "moof": None,
                "last_frag": None,
                "subs": set(),
                "init_count": 0,
            }
            self._cams[cid] = st
        return st

    def feed(self, cid: int, data: bytes):
        """线程安全：喂入 ffmpeg 产生的 fMP4 字节流。"""
        if not data:
            return
        reset_subs = []
        deliver = []
        with self._lock:
            st = self._state(cid)
            buf = st["buf"]
            buf.extend(data)
            if len(buf) > MAX_BUF:
                # 解析异常时避免无限增长；丢弃旧数据等待下一个 ftyp 重新开始
                del buf[: len(buf) - 1024 * 1024]
            while True:
                if len(buf) < 8:
                    break
                size = int.from_bytes(buf[0:4], "big")
                typ = bytes(buf[4:8]).decode("latin1", "ignore")
                hdr = 8
                if size == 1:
                    if len(buf) < 16:
                        break
                    size = int.from_bytes(buf[8:16], "big")
                    hdr = 16
                elif size == 0:
                    # 直播流里 size=0 无法界定，直接丢弃该 ftyp 前数据等待下一段
                    del buf[:8]
                    continue
                if size < hdr:
                    del buf[:8]
                    continue
                if len(buf) < size:
                    break
                box = bytes(buf[:size])
                del buf[:size]

                if typ == "ftyp":
                    st["ftyp"] = box
                    # 新的一段 fMP4 开始，清空旧的 moov / 分片
                    st["moov"] = None
                    st["moof"] = None
                    st["last_frag"] = None
                elif typ == "moov":
                    st["moov"] = box
                    if st["ftyp"] is not None:
                        new_init = st["ftyp"] + st["moov"]
                        had_init = st["init"] is not None
                        if had_init and st["init"] != new_init:
                            # 编码参数变化（进程重启等）：让旧订阅者断开重连，重新拿 init
                            reset_subs = list(st["subs"])
                            st["subs"].clear()
                            st["init"] = None
                        st["init"] = new_init
                        st["init_count"] += 1
                        st["last_frag"] = None
                        if not had_init:
                            # 已经提前连上、但还没拿到 init 的订阅者补发 init
                            for sub in list(st["subs"]):
                                deliver.append((sub, new_init))
                elif typ == "moof":
                    st["moof"] = box
                elif typ == "mdat":
                    if st["init"] is None:
                        # 还没拿到 init 的分片丢弃
                        st["moof"] = None
                        continue
                    frag = (st["moof"] or b"") + box
                    st["moof"] = None
                    st["last_frag"] = frag
                    for sub in list(st["subs"]):
                        deliver.append((sub, frag))
                # styp/sidx/free 等忽略

        for sub in reset_subs:
            try:
                sub.loop.call_soon_threadsafe(_put_nowait, sub.queue, None)
            except Exception:
                pass
        for sub, item in deliver:
            try:
                sub.loop.call_soon_threadsafe(_put_nowait, sub.queue, item)
            except Exception:
                pass

    def subscribe(self, cid: int) -> LiveSub:
        loop = asyncio.get_running_loop()
        q: asyncio.Queue = asyncio.Queue(maxsize=80)
        sub = LiveSub(cid, loop, q)
        with self._lock:
            st = self._state(cid)
            st["subs"].add(sub)
            init = st.get("init")
            last = st.get("last_frag")
        if init is not None:
            q.put_nowait(init)
            if last is not None:
                q.put_nowait(last)
        return sub

    def unsubscribe(self, sub: LiveSub):
        with self._lock:
            st = self._cams.get(sub.cid)
            if st:
                st["subs"].discard(sub)

    def reset(self, cid: int):
        """摄像头停止时清空缓冲与订阅者。"""
        with self._lock:
            st = self._cams.get(cid)
            if not st:
                return
            subs = list(st["subs"])
            st["subs"].clear()
            st["buf"].clear()
            st["ftyp"] = st["moov"] = st["init"] = st["moof"] = st["last_frag"] = None
        for sub in subs:
            try:
                sub.loop.call_soon_threadsafe(_put_nowait, sub.queue, None)
            except Exception:
                pass
