"""摄像头运行时：ffmpeg 分段连续录制 + 帧差移动侦测 + 按容量滚动清理。"""
import io
import json
import os
import re
import select
import shutil
import subprocess
import threading
import time
from collections import deque
from datetime import datetime, timedelta, timezone
from pathlib import Path

import numpy as np
from PIL import Image

from .crypto import RecordingCrypto, ENC_SUFFIX
from .live import LiveHub

CONFIG_DIR = Path(os.environ.get("CONFIG_DIR", "/config"))
RECORDINGS_DIR = Path(os.environ.get("RECORDINGS_DIR", "/recordings"))
PREVIEW_DIR = CONFIG_DIR / "previews"
SNAPSHOT_DIR = CONFIG_DIR / "snapshots"
LOG_DIR = CONFIG_DIR / "logs"

SEGMENT_SECONDS = int(os.environ.get("SEGMENT_SECONDS", "300"))  # 每 5 分钟一段
DEFAULT_LIMIT_GB = float(os.environ.get("RECORDINGS_LIMIT_GB", "200"))
DEFAULT_SENSITIVITY = 5.0

# ---------- APP 通知：类型与敏感性 ----------
NOTIFY_TYPES = ("motion", "camera_offline", "camera_online", "disk_low")
NOTIFY_TYPE_LABELS = {
    "motion": "移动侦测",
    "camera_offline": "摄像头离线",
    "camera_online": "摄像头恢复在线",
    "disk_low": "存储空间不足",
}
# min_change 为触发通知所需的画面变化面积占比；cooldown 为同一摄像头通知合并间隔（秒）
NOTIFY_SENSITIVITY = {
    "low": {"label": "低", "min_change": 0.060, "cooldown": 60.0},
    "medium": {"label": "标准", "min_change": 0.035, "cooldown": 30.0},
    "high": {"label": "高", "min_change": 0.020, "cooldown": 10.0},
}

FRAME_W, FRAME_H = 640, 360
FRAMESIZE = FRAME_W * FRAME_H * 3
MOTION_FPS = 1  # 移动侦测的判定频率（约每秒 1 次）
MOTION_CAPTURE_FPS = int(os.environ.get("MOTION_CAPTURE_FPS", "2"))  # 移动侦测采集帧率
# 实时预览：默认直接取摄像头主码流（高码率/高清），按 LIVE_WIDTH 缩放、LIVE_FPS 输出 JPEG
LIVE_SOURCE = os.environ.get("LIVE_SOURCE", "main").strip().lower()  # main=主码流，sub=子码流
LIVE_DIR = CONFIG_DIR / "live"
LIVE_FMP4 = os.environ.get("LIVE_FMP4", "1").strip().lower() not in ("0", "false", "off", "no")
LIVE_FMP4_FPS = int(os.environ.get("LIVE_FMP4_FPS", "10"))
LIVE_FMP4_HEIGHT = int(os.environ.get("LIVE_FMP4_HEIGHT", "540"))
LIVE_FMP4_CRF = int(os.environ.get("LIVE_FMP4_CRF", "27"))
LIVE_FPS = int(os.environ.get("LIVE_FPS", "8"))
LIVE_WIDTH = int(os.environ.get("LIVE_WIDTH", "1280"))
LIVE_JPEG_QUALITY = int(os.environ.get("LIVE_JPEG_QUALITY", "80"))
PREVIEW_FILE_INTERVAL = 1.0  # previews/camN.jpg 快照文件的落盘间隔（秒）
MOTION_HANG_SECONDS = 6.0  # 最后一次运动后多久算事件结束
STALL_SECONDS = 25.0  # 高于此时间没收到帧则重启侦测进程
RECORD_STALL_SECONDS = 90.0  # 高于此时间录像目录没有新写入则重启录像进程

_URL_PASS_RE = re.compile(r"(://[^:/@\s]+):([^@/\s]+)@")


def mask_url(url: str) -> str:
    return _URL_PASS_RE.sub(r"\1:***@", url or "")


def _mp4_has_moov(path, limit: int = 2 * 1024 * 1024) -> bool:
    """判断 MP4 文件开头是否已有 moov 索引（faststart 分片在 ffmpeg 收尾写入 moov 前不可播放）。"""
    try:
        with open(path, "rb") as f:
            for _ in range(8):
                chunk = f.read(limit // 8)
                if not chunk:
                    break
                if b"moov" in chunk:
                    return True
    except OSError:
        return False
    return False


class CameraWorker:
    """单路摄像头：一个 ffmpeg 录像进程 + 一个 ffmpeg 帧采集/移动侦测进程。"""

    def __init__(self, cam: dict, manager: "CameraManager"):
        self.cam = dict(cam)
        self.manager = manager
        self.cid = cam["id"]
        self.stop_event = threading.Event()
        self.proc_rec = None
        self.proc_motion = None
        self.proc_live = None
        self.run_dir = RECORDINGS_DIR / f"cam{self.cid}"
        self.log_path = LOG_DIR / f"cam{self.cid}.log"
        self.live_fifo = LIVE_DIR / f"cam{self.cid}.fifo"
        self.status = {
            "recording": False,
            "motion": False,
            "last_frame": 0.0,
            "preview_ts": 0.0,
            "last_motion": 0.0,
            "rec_restarts": 0,
            "motion_restarts": 0,
        }
        self._threads = []
        # 实时预览帧广播：_frame_seq 递增，多个 MJPEG 客户端共享同一份最新帧
        self._frame_cond = threading.Condition()
        self._frame_seq = 0
        self._frame_jpg = None
        self._frame_ts = 0.0
        self._last_preview_write = 0.0

    # ---------- lifecycle ----------
    def start(self):
        self.run_dir.mkdir(parents=True, exist_ok=True)
        LIVE_DIR.mkdir(parents=True, exist_ok=True)
        if LIVE_FMP4:
            try:
                if self.live_fifo.exists():
                    self.live_fifo.unlink()
                os.mkfifo(self.live_fifo, 0o600)
            except OSError as e:
                self._log(f"create live fifo failed: {e}")
        threads = [(self._record_loop, f"rec-{self.cid}"), (self._motion_loop, f"mot-{self.cid}")]
        if LIVE_FMP4:
            # 先启动 FIFO 读端，ffmpeg 写端打开时才不会阻塞录像进程
            threads.append((self._live_fifo_loop, f"fmp4-{self.cid}"))
        # 开启录制的摄像头：预览帧直接复用录像进程的同一路主码流连接（很多 TP-IPC 不允许第二路主码流）
        # 仅当该摄像头不录像时，才单独开一个主码流预览进程
        if not self.cam.get("record", 1):
            threads.append((self._live_loop, f"live-{self.cid}"))
        for target, name in threads:
            t = threading.Thread(target=target, name=name, daemon=True)
            t.start()
            self._threads.append(t)

    def stop(self):
        self.stop_event.set()
        self._kill(self.proc_rec)
        self._kill(self.proc_motion)
        self._kill(self.proc_live)
        try:
            # 唤醒阻塞在 FIFO 读端 open 上的线程，避免摄像头删除/更新后残留线程
            if self.live_fifo.exists():
                fd = os.open(str(self.live_fifo), os.O_WRONLY | os.O_NONBLOCK)
                os.close(fd)
        except OSError:
            pass
        self.manager.live.reset(self.cid)

    @staticmethod
    def _kill(proc):
        if proc is None:
            return
        try:
            if proc.poll() is None:
                proc.terminate()
                try:
                    proc.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    proc.kill()
                    proc.wait(timeout=3)
        except Exception:
            pass

    # ---------- ffmpeg commands ----------
    def _live_vf_q(self):
        q = max(2, min(10, int(round((100 - LIVE_JPEG_QUALITY) / 6))))
        vf = f"fps={LIVE_FPS}" + (f",scale={LIVE_WIDTH}:-2" if LIVE_WIDTH > 0 else "")
        return vf, q

    def _fmp4_args(self):
        """低延迟 fMP4（H.264 + AAC）输出参数：每 0.5 秒一个关键帧/分片，zerolatency 无 B 帧。"""
        if not LIVE_FMP4:
            return []
        gop = max(2, int(round(LIVE_FMP4_FPS * 0.5)))
        return [
            "-map", "0:v:0", "-map", "0:a:0?",
            "-vf", f"fps={LIVE_FMP4_FPS},scale=-2:{LIVE_FMP4_HEIGHT}",
            "-c:v", "libx264", "-preset", "ultrafast", "-tune", "zerolatency",
            "-profile:v", "baseline", "-pix_fmt", "yuv420p",
            "-g", str(gop), "-keyint_min", str(gop), "-sc_threshold", "0", "-bf", "0",
            "-crf", str(LIVE_FMP4_CRF),
            "-c:a", "aac", "-b:a", "64k", "-ac", "1", "-ar", "16000",
            "-f", "mp4", "-movflags", "+frag_keyframe+empty_moov+default_base_moof",
            "-frag_duration", "500000", "-flush_packets", "1", str(self.live_fifo),
        ]

    def _live_fifo_loop(self):
        """持续读取 fMP4 FIFO，交给 LiveHub 分发给 MSE 客户端。"""
        while not self.stop_event.is_set():
            fd = None
            try:
                fd = os.open(str(self.live_fifo), os.O_RDONLY)
                while not self.stop_event.is_set():
                    chunk = os.read(fd, 65536)
                    if not chunk:
                        break
                    self.manager.live.feed(self.cid, chunk)
            except Exception as e:  # noqa: BLE001
                if not self.stop_event.is_set():
                    self._log(f"live fifo error: {e}")
                    self.stop_event.wait(1)
            finally:
                if fd is not None:
                    try:
                        os.close(fd)
                    except OSError:
                        pass

    def _rec_cmd(self):
        out = str(self.run_dir / f"cam{self.cid}_%Y%m%d_%H%M%S.mp4")
        cmd = [
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
            "-rtsp_transport", "tcp",
            "-i", self.cam["rtsp_url"],
            # 视频直接复制；音频（摄像头通常为 G.711/PCM，MP4 不支持）转码为 AAC 单声道写入同一 MP4。
            # 0:a:0? 表示摄像头没有音频时自动忽略，不影响录像。
            "-map", "0:v:0", "-map", "0:a:0?", "-c:v", "copy",
            "-c:a", "aac", "-b:a", "64k", "-ac", "1", "-ar", "16000",
            "-sn", "-dn",
            "-f", "segment", "-segment_time", str(SEGMENT_SECONDS),
            "-reset_timestamps", "1", "-strftime", "1",
            "-segment_format", "mp4",
            # faststart：标准 MP4（moov 前置）。分片式 MP4（empty_moov）没有 sidx 索引，
            # ExoPlayer 等播放器会判为不可拖动进度条；改成 standard MP4 后任意播放器都能 seek。
            "-segment_format_options", "movflags=+faststart",
            out,
        ]
        if LIVE_SOURCE == "main":
            # 同一路输入再输出一份 MJPEG 帧到 stdout，供网页实时预览（高码率主码流）
            vf, q = self._live_vf_q()
            cmd += ["-map", "0:v:0", "-an", "-sn", "-dn", "-vf", vf, "-q:v", str(q),
                    "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1"]
        # 同一路输入再输出低延迟 fMP4（含音频）到 FIFO，供 Web/App 的 MSE 实时流
        cmd += self._fmp4_args()
        return cmd

    def _motion_url(self):
        """移动侦测优先用单独配置的子码流地址；未配置时兼容 TP-Link 的 .../stream1 -> .../stream2 自动切换。"""
        sub = (self.cam.get("sub_rtsp_url") or "").strip()
        if sub:
            return sub
        url = self.cam["rtsp_url"]
        base = url.rstrip("/")
        low = base.lower()
        if low.endswith("/stream1"):
            return base[:-len("/stream1")] + "/stream2"
        return url

    def _motion_cmd(self):
        return [
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
            "-rtsp_transport", "tcp",
            "-i", self._motion_url(),
            "-an", "-sn", "-dn",
            "-vf", f"fps={LIVE_FPS if LIVE_SOURCE != 'main' else MOTION_CAPTURE_FPS},scale={FRAME_W}:{FRAME_H}:force_original_aspect_ratio=disable",
            "-pix_fmt", "rgb24", "-f", "rawvideo", "pipe:1",
        ]

    def _live_cmd(self):
        """高码率实时预览：直接读取主码流，输出 MJPEG 帧序列（image2pipe）+ fMP4 直播流。"""
        vf, q = self._live_vf_q()
        cmd = [
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
            "-rtsp_transport", "tcp",
            "-i", self.cam["rtsp_url"],
            "-an", "-sn", "-dn",
            "-vf", vf,
            "-q:v", str(q),
            "-f", "image2pipe", "-vcodec", "mjpeg", "pipe:1",
        ]
        cmd += self._fmp4_args()
        return cmd

    def _consume_mjpeg(self, buf: bytearray):
        """从 MJPEG 字节流缓冲区切出完整 JPEG 帧并发布为最新预览帧。"""
        while True:
            s_idx = buf.find(b"\xff\xd8")
            if s_idx < 0:
                if len(buf) > 1048576:
                    del buf[:-2]
                break
            e_idx = buf.find(b"\xff\xd9", s_idx + 2)
            if e_idx < 0:
                if s_idx > 0:
                    del buf[:s_idx]
                break
            jpg = bytes(buf[s_idx:e_idx + 2])
            del buf[:e_idx + 2]
            now = time.time()
            self._publish_jpeg(jpg, now)
            self.status["last_frame"] = now

    def _live_loop(self):
        """独立进程抓取主码流高清帧并广播给实时预览（MJPEG 全屏 / 九宫格刷新）。"""
        while not self.stop_event.is_set():
            cmd = self._live_cmd()
            try:
                proc = subprocess.Popen(
                    cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL
                )
            except Exception as e:  # noqa: BLE001
                self._log(f"spawn live ffmpeg failed: {e}")
                self.stop_event.wait(5)
                continue
            self.proc_live = proc
            buf = bytearray()
            last_data = time.time()
            try:
                fd = proc.stdout.fileno()
                while proc.poll() is None and not self.stop_event.is_set():
                    r, _, _ = select.select([fd], [], [], 1.0)
                    if not r:
                        if time.time() - last_data > STALL_SECONDS:
                            self._log("live watchdog: stream stalled, restarting")
                            break
                        continue
                    chunk = os.read(fd, 262144)
                    if not chunk:
                        break
                    last_data = time.time()
                    buf.extend(chunk)
                    self._consume_mjpeg(buf)
            except Exception as e:  # noqa: BLE001
                self._log(f"live loop error: {e}")
            finally:
                self._kill(proc)
                try:
                    proc.stdout.close()
                except Exception:
                    pass
            if self.stop_event.is_set():
                break
            self._log("live ffmpeg exited, restart in 3s")
            self.stop_event.wait(3)

    def _log(self, msg: str):
        try:
            with open(self.log_path, "a", encoding="utf-8") as f:
                f.write(f"[{time.strftime('%Y-%m-%d %H:%M:%S')}] {msg}\n")
        except Exception:
            pass

    # ---------- continuous recording ----------
    def _record_loop(self):
        if not self.cam.get("record", 1):
            self.status["recording"] = False
            return
        while not self.stop_event.is_set():
            cmd = self._rec_cmd()
            self._log("start record: " + " ".join(mask_url(x) for x in cmd))
            try:
                logf = open(self.log_path, "a", encoding="utf-8")
                use_pipe = LIVE_SOURCE == "main"
                proc = subprocess.Popen(
                    cmd, stdin=subprocess.DEVNULL,
                    stdout=subprocess.PIPE if use_pipe else subprocess.DEVNULL, stderr=logf
                )
            except Exception as e:  # noqa: BLE001
                self._log(f"spawn record ffmpeg failed: {e}")
                self.stop_event.wait(5)
                continue
            self.proc_rec = proc
            self.status["recording"] = True
            start_ts = time.time()
            last_check = time.time()
            buf = bytearray()
            while proc.poll() is None and not self.stop_event.is_set():
                if use_pipe and proc.stdout is not None:
                    try:
                        fd = proc.stdout.fileno()
                        r, _, _ = select.select([fd], [], [], 0.5)
                        if r:
                            chunk = os.read(fd, 262144)
                            if chunk:
                                buf.extend(chunk)
                                self._consume_mjpeg(buf)
                    except (OSError, ValueError):
                        time.sleep(0.5)
                else:
                    time.sleep(1)
                if time.time() - last_check >= 20:
                    last_check = time.time()
                    newest = self._newest_mtime()
                    last_activity = max(start_ts, newest)
                    if time.time() - last_activity > RECORD_STALL_SECONDS:
                        self._log("record watchdog: no new segments, restarting")
                        break
            self._kill(proc)
            try:
                if proc.stdout is not None:
                    proc.stdout.close()
            except Exception:
                pass
            try:
                logf.close()
            except Exception:
                pass
            self.status["recording"] = False
            if self.stop_event.is_set():
                break
            self.status["rec_restarts"] += 1
            self._log("record ffmpeg exited, restart in 3s")
            self.stop_event.wait(3)

    def _newest_mtime(self) -> float:
        newest = 0.0
        try:
            for e in os.scandir(self.run_dir):
                try:
                    mt = e.stat().st_mtime
                    if mt > newest:
                        newest = mt
                except OSError:
                    pass
        except OSError:
            pass
        return newest

    # ---------- motion detection ----------
    def _motion_loop(self):
        if not self.cam.get("motion_enabled", 1):
            self.status["motion"] = False
            return
        sens = min(10.0, max(1.0, float(self.cam.get("sensitivity") or DEFAULT_SENSITIVITY)))
        threshold = 0.02 / sens  # 变化像素占比阈值
        while not self.stop_event.is_set():
            cmd = self._motion_cmd()
            try:
                proc = subprocess.Popen(
                    cmd, stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL
                )
            except Exception as e:  # noqa: BLE001
                self._log(f"spawn motion ffmpeg failed: {e}")
                self.stop_event.wait(5)
                continue
            self.proc_motion = proc
            buf = bytearray()
            prev = None
            event_id = None
            last_motion = 0.0
            peak = 0.0
            last_data = time.time()
            frame_no = 0
            last_detect = 0.0
            try:
                fd = proc.stdout.fileno()
                while proc.poll() is None and not self.stop_event.is_set():
                    r, _, _ = select.select([fd], [], [], 1.0)
                    if not r:
                        if time.time() - last_data > STALL_SECONDS:
                            self._log("motion watchdog: stream stalled, restarting")
                            break
                        if event_id is not None and time.time() - last_motion > MOTION_HANG_SECONDS:
                            self.manager.db.end_event(event_id, last_motion, peak)
                            event_id, peak = None, 0.0
                            self.status["motion"] = False
                        continue
                    chunk = os.read(fd, FRAMESIZE * 2)
                    if not chunk:
                        break
                    last_data = time.time()
                    buf.extend(chunk)
                    while len(buf) >= FRAMESIZE:
                        raw = bytes(buf[:FRAMESIZE])
                        del buf[:FRAMESIZE]
                        frame_no += 1
                        now = time.time()
                        frame = np.frombuffer(raw, dtype=np.uint8).reshape(FRAME_H, FRAME_W, 3)
                        # 1) 子码流模式才由移动侦测进程发布预览帧；主码流模式由 _live_loop 发布高清帧
                        if LIVE_SOURCE != "main":
                            self._publish_frame(frame, now)
                        self.status["last_frame"] = now
                        # 2) 移动侦测仍按约 1 帧/秒 的频率判定（与原逻辑阈值一致）
                        if now - last_detect < 0.9:
                            continue
                        last_detect = now
                        small = frame[::2, ::2].astype(np.float32).mean(axis=2)
                        if prev is not None:
                            diff = np.abs(small - prev)
                            changed = float((diff > 25).mean())
                            score = float(diff.mean()) / 255.0
                            if changed >= threshold:
                                last_motion = now
                                peak = max(peak, score)
                                self.status["last_motion"] = now
                                if event_id is None:
                                    event_id = self.manager.db.start_event(self.cid, now)
                                    snap = self._save_snapshot(frame)
                                    if snap:
                                        self.manager.db.set_event_snapshot(event_id, snap)
                                    self.manager.notify_event(self.cam, event_id, snap, changed, score)
                                    self.status["motion"] = True
                            elif event_id is not None and now - last_motion > MOTION_HANG_SECONDS:
                                self.manager.db.end_event(event_id, last_motion, peak)
                                event_id, peak = None, 0.0
                                self.status["motion"] = False
                        prev = small
            except Exception as e:  # noqa: BLE001
                self._log(f"motion loop error: {e}")
            finally:
                if event_id is not None:
                    try:
                        self.manager.db.end_event(event_id, last_motion, peak)
                    except Exception:
                        pass
                self.status["motion"] = False
                self._kill(proc)
                try:
                    proc.stdout.close()
                except Exception:
                    pass
            if self.stop_event.is_set():
                break
            self.status["motion_restarts"] += 1
            self.stop_event.wait(3)

    def _publish_frame(self, frame, now: float):
        """把当前帧编码为 JPEG 并广播给所有实时预览客户端；同时约每秒刷新一次快照文件。"""
        try:
            bio = io.BytesIO()
            Image.fromarray(frame).save(bio, "JPEG", quality=LIVE_JPEG_QUALITY)
            jpg = bio.getvalue()
        except Exception:
            return
        self._publish_jpeg(jpg, now)

    def _publish_jpeg(self, jpg: bytes, now: float):
        """广播一份已编码的 JPEG 帧；同时约每秒刷新一次快照文件。"""
        with self._frame_cond:
            self._frame_jpg = jpg
            self._frame_seq += 1
            self._frame_ts = now
            self._frame_cond.notify_all()
        # 快照文件（供静态接口 / 回退使用），降低落盘频率
        if now - self._last_preview_write >= PREVIEW_FILE_INTERVAL:
            self._last_preview_write = now
            try:
                tmp = PREVIEW_DIR / f"cam{self.cid}.tmp"
                tmp.write_bytes(jpg)
                os.replace(tmp, PREVIEW_DIR / f"cam{self.cid}.jpg")
                self.status["preview_ts"] = now
            except Exception:
                pass

    def latest_jpeg(self, max_age: float = 6.0):
        """返回最新一帧 JPEG（供九宫格预览轮询取帧），过期或没有则返回 None。"""
        with self._frame_cond:
            if self._frame_jpg is None or time.time() - self._frame_ts > max_age:
                return None
            return self._frame_jpg

    def get_frame(self, after_seq: int, timeout: float = 3.0):
        """等待比 after_seq 更新的帧，返回 (seq, jpg_bytes 或 None, ts)。"""
        with self._frame_cond:
            if self._frame_seq <= after_seq:
                self._frame_cond.wait(timeout)
            if self._frame_jpg is not None and self._frame_seq > after_seq:
                return self._frame_seq, self._frame_jpg, self._frame_ts
            return after_seq, None, self._frame_ts

    def _save_snapshot(self, frame):
        try:
            name = f"ev_cam{self.cid}_{time.strftime('%Y%m%d_%H%M%S')}.jpg"
            path = SNAPSHOT_DIR / name
            if path.exists():
                name = f"ev_cam{self.cid}_{time.strftime('%Y%m%d_%H%M%S')}_{int(time.time() * 1000) % 1000}.jpg"
                path = SNAPSHOT_DIR / name
            Image.fromarray(frame).save(path, "JPEG", quality=88)
            return name
        except Exception:
            return None


class CameraManager:
    def __init__(self, db):
        self.db = db
        self.workers = {}
        self._lock = threading.RLock()
        self._stop = threading.Event()
        self.crypto = RecordingCrypto()
        self.live = LiveHub()
        self.stats = {
            "used_bytes": 0,
            "files": 0,
            "enc_files": 0,
            "plain_files": 0,
            "free_bytes": 0,
            "total_bytes": 0,
            "limit_gb": self.limit_gb(),
        }
        self._started_at = time.time()
        self._health_offline_since = {}
        self._health_offline_notified = set()
        self._last_disk_alert = 0.0
        self._last_motion_notify = {}
        self.app_last_seen = 0.0

    # ---------- lifecycle ----------
    def start(self):
        for d in (PREVIEW_DIR, SNAPSHOT_DIR, LOG_DIR, RECORDINGS_DIR, LIVE_DIR):
            d.mkdir(parents=True, exist_ok=True)
        self.sync()
        threading.Thread(target=self._retention_loop, name="retention", daemon=True).start()
        threading.Thread(target=self._encrypt_loop, name="encrypt", daemon=True).start()
        threading.Thread(target=self._health_loop, name="health", daemon=True).start()

    def stop(self):
        self._stop.set()
        with self._lock:
            for w in list(self.workers.values()):
                w.stop()
            self.workers.clear()

    # ---------- camera sync ----------
    def sync(self):
        cams = {c["id"]: c for c in self.db.list_cameras()}
        with self._lock:
            for cid in list(self.workers):
                if cid not in cams or not cams[cid]["enabled"]:
                    self.workers.pop(cid).stop()
            for cid, cam in cams.items():
                if not cam["enabled"]:
                    continue
                w = self.workers.get(cid)
                if w is not None:
                    if w.cam == cam:
                        continue
                    w.stop()
                nw = CameraWorker(cam, self)
                self.workers[cid] = nw
                nw.start()

    def camera_status(self, cid: int):
        w = self.workers.get(cid)
        if w is None:
            return {"running": False, "recording": False, "motion": False,
                    "last_frame": 0.0, "preview_ts": 0.0, "last_motion": 0.0}
        with self._lock:
            return {"running": True, **w.status}

    def stop_worker(self, cid: int):
        with self._lock:
            w = self.workers.pop(cid, None)
        if w:
            w.stop()

    # ---------- APP 通知（服务端存储，安卓 App 轮询接收） ----------
    @staticmethod
    def _bool_setting(db, key: str, default: bool = True) -> bool:
        v = db.get_setting(key)
        if v is None:
            return default
        return str(v).strip().lower() not in ("0", "false", "off", "no", "")

    def notify_settings(self) -> dict:
        raw_types = self.db.get_setting("notify_types")
        if raw_types is None:
            types = list(NOTIFY_TYPES)
        else:
            types = [t for t in str(raw_types).split(",") if t in NOTIFY_TYPES]
        sens = (self.db.get_setting("notify_sensitivity") or "medium").strip().lower()
        if sens not in NOTIFY_SENSITIVITY:
            sens = "medium"
        return {
            "enabled": self._bool_setting(self.db, "app_notify_enabled", True),
            "types": types,
            "sensitivity": sens,
            "quiet_enabled": self._bool_setting(self.db, "notify_quiet_enabled", False),
            "quiet_start": (self.db.get_setting("notify_quiet_start") or "23:00").strip(),
            "quiet_end": (self.db.get_setting("notify_quiet_end") or "07:00").strip(),
        }

    @staticmethod
    def _parse_hhmm(value: str, fallback: str) -> int:
        try:
            hh, mm = (value or "").strip().split(":")
            h, m = int(hh), int(mm)
            if 0 <= h <= 23 and 0 <= m <= 59:
                return h * 60 + m
        except Exception:
            pass
        hh, mm = fallback.split(":")
        return int(hh) * 60 + int(mm)

    def _in_quiet_hours(self, now: float | None = None) -> bool:
        try:
            cfg = self.notify_settings()
            if not cfg["quiet_enabled"]:
                return False
            start = self._parse_hhmm(cfg["quiet_start"], "23:00")
            end = self._parse_hhmm(cfg["quiet_end"], "07:00")
            if start == end:
                return False
            try:
                offset_h = float(os.environ.get("CAMHUB_TZ_OFFSET", "8") or "8")
            except ValueError:
                offset_h = 8.0
            dt = datetime.fromtimestamp(now if now is not None else time.time(),
                                        timezone(timedelta(hours=offset_h)))
            cur = dt.hour * 60 + dt.minute
            if start < end:
                return start <= cur < end
            return cur >= start or cur < end
        except Exception:
            return False

    def _notify_allowed(self, kind: str) -> bool:
        cfg = self.notify_settings()
        if not cfg["enabled"]:
            return False
        if kind not in cfg["types"]:
            return False
        if self._in_quiet_hours():
            return False
        return True

    def note_app_poll(self):
        self.app_last_seen = time.time()

    def app_notify_status(self) -> dict:
        age = time.time() - self.app_last_seen if self.app_last_seen else None
        return {
            "app_last_seen": int(self.app_last_seen or 0),
            "app_online": bool(age is not None and age <= 30),
        }

    def notify_event(self, cam: dict, event_id: int, snapshot: str | None,
                     changed: float = 0.0, score: float = 0.0):
        """移动侦测事件：按通知开关、类型、敏感性与免打扰时段过滤后写入 APP 通知队列。"""
        try:
            if not self._notify_allowed("motion"):
                return
            cfg = self.notify_settings()
            rule = NOTIFY_SENSITIVITY.get(cfg["sensitivity"], NOTIFY_SENSITIVITY["medium"])
            if float(changed or 0.0) < float(rule["min_change"]):
                return
            cid = int(cam.get("id") or 0)
            now = time.time()
            with self._lock:
                last = float(self._last_motion_notify.get(cid, 0.0))
                if now - last < float(rule["cooldown"]):
                    return
                self._last_motion_notify[cid] = now
            cam_name = cam.get("name") or f"摄像头 {cid}"
            pct = max(1, int(round(float(changed or 0.0) * 100)))
            body = f"检测到画面变化约 {pct}% · {time.strftime('%H:%M:%S')}"
            snap_url = f"/api/events/{event_id}/snapshot.jpg" if snapshot else ""
            self.db.add_notification(
                "motion", f"{cam_name} · 移动侦测", body,
                camera_id=cid, camera_name=cam_name, event_id=event_id, snapshot_url=snap_url,
            )
        except Exception as e:  # noqa: BLE001
            print(f"[notify] motion error: {e}", flush=True)

    def send_test_notify(self) -> int:
        nid = self.db.add_notification(
            "test", "CamHub 通知测试",
            "如果你看到这条通知，说明 APP 通知通道正常。",
            camera_name="CamHub",
        )
        return nid

    def notify_health(self, kind: str, cam: dict | None, message: str):
        try:
            if not self._notify_allowed(kind):
                return
            title_map = {
                "camera_offline": "摄像头离线",
                "camera_online": "摄像头恢复在线",
                "disk_low": "存储空间不足",
            }
            cam_name = (cam or {}).get("name") or "CamHub"
            title = f"{cam_name} · {title_map.get(kind, '系统告警')}" if cam else title_map.get(kind, "CamHub 告警")
            self.db.add_notification(
                kind, title, message,
                camera_id=(cam or {}).get("id"), camera_name=cam_name,
            )
        except Exception as e:  # noqa: BLE001
            print(f"[notify] health error: {e}", flush=True)

    def _health_loop(self):
        """异常告警：摄像头离线/恢复、存储空间不足（同一事件去重，避免刷屏）。"""
        self._stop.wait(30)
        while not self._stop.is_set():
            try:
                now = time.time()
                self._health_offline_since = {
                    k: v for k, v in self._health_offline_since.items() if now - v < 7 * 86400
                }
                for cam in self.db.list_cameras():
                    if not cam.get("enabled", 1):
                        continue
                    cid = cam["id"]
                    st = self.camera_status(cid)
                    last = max(float(st.get("last_frame") or 0), float(st.get("preview_ts") or 0))
                    # 服务刚启动的 120 秒内给摄像头留出拉起时间，不误报
                    boot_grace = (now - self._started_at) < 120
                    online = bool(st.get("running")) and last > 0 and (now - last) < 90
                    if not online:
                        if not boot_grace:
                            since = self._health_offline_since.setdefault(cid, now)
                            if cid not in self._health_offline_notified and now - since >= 120:
                                self._health_offline_notified.add(cid)
                                self.notify_health(
                                    "camera_offline", cam,
                                    f"摄像头「{cam.get('name') or cid}」已离线，请检查电源或网络",
                                )
                    else:
                        self._health_offline_since.pop(cid, None)
                        if cid in self._health_offline_notified:
                            self._health_offline_notified.discard(cid)
                            self.notify_health(
                                "camera_online", cam,
                                f"摄像头「{cam.get('name') or cid}」已恢复在线",
                            )
                # 存储空间告警：剩余 < 5% 或 < 2GB，最多每 6 小时提醒一次
                try:
                    du = shutil.disk_usage(RECORDINGS_DIR)
                    if du.total > 0 and (du.free < 2 * 1024 ** 3 or du.free / du.total < 0.05):
                        if now - self._last_disk_alert >= 6 * 3600:
                            self._last_disk_alert = now
                            gb = du.free / (1024 ** 3)
                            self.notify_health(
                                "disk_low", None,
                                f"CamHub 录像存储空间不足，剩余 {gb:.1f} GB（{du.free * 100 / du.total:.1f}%）",
                            )
                except OSError:
                    pass
            except Exception as e:  # noqa: BLE001
                print(f"[health] error: {e}", flush=True)
            self._stop.wait(60)

    # ---------- settings / retention ----------
    def limit_gb(self) -> float:
        v = self.db.get_setting("limit_gb")
        if v is None:
            return DEFAULT_LIMIT_GB
        try:
            return float(v)
        except (TypeError, ValueError):
            return DEFAULT_LIMIT_GB

    def set_limit_gb(self, value: float):
        self.db.set_setting("limit_gb", float(value))
        self._enforce_retention()

    def _retention_loop(self):
        while not self._stop.is_set():
            try:
                self._enforce_retention()
            except Exception as e:  # noqa: BLE001
                print(f"[retention] error: {e}", flush=True)
            self._stop.wait(30)

    # ---------- 录像加密（后台把已录完的 mp4 分片加密为 .mp4.enc） ----------
    def _encrypt_loop(self):
        while not self._stop.is_set():
            try:
                self._encrypt_pending()
            except Exception as e:  # noqa: BLE001
                print(f"[encrypt] error: {e}", flush=True)
            self._stop.wait(4)

    def _encrypt_pending(self):
        now = time.time()
        try:
            cam_dirs = [p for p in RECORDINGS_DIR.iterdir() if p.is_dir() and p.name.startswith("cam")]
        except OSError:
            return
        for cam_dir in cam_dirs:
            plain = []
            try:
                for e in os.scandir(cam_dir):
                    if e.name.endswith(".mp4.enc.tmp"):
                        try:
                            if now - e.stat().st_mtime > 300:
                                os.remove(e.path)
                        except OSError:
                            pass
                        continue
                    if not e.name.endswith(".mp4"):
                        continue
                    try:
                        st = e.stat()
                    except OSError:
                        continue
                    plain.append((st.st_mtime, Path(e.path)))
            except OSError:
                continue
            if not plain:
                continue
            plain.sort()
            # 正在写入的分片还没有 moov（faststart 在收尾时才写入），跳过；
            # 刚写出的分片稍等 3 秒，避免与 ffmpeg 收尾竞争。
            targets = [
                (mt, src) for mt, src in plain
                if now - mt >= 3 and _mp4_has_moov(src)
            ]
            for _mt, src in targets:
                if self._stop.is_set():
                    return
                try:
                    dst = src.with_name(src.name + ENC_SUFFIX)
                    if dst.exists() and src.exists():
                        src.unlink()
                        continue
                    self.crypto.encrypt_file(src)
                except Exception as e:  # noqa: BLE001
                    print(f"[encrypt] {src.name}: {e}", flush=True)

    def _enforce_retention(self):
        limit_gb = self.limit_gb()
        files = []
        total = 0
        enc_count = 0
        plain_count = 0
        try:
            for root, _dirs, fnames in os.walk(RECORDINGS_DIR):
                for fn in fnames:
                    is_enc = fn.endswith(".mp4" + ENC_SUFFIX)
                    if not is_enc and not fn.endswith(".mp4"):
                        continue
                    p = os.path.join(root, fn)
                    try:
                        st = os.stat(p)
                    except OSError:
                        continue
                    files.append((st.st_mtime, st.st_size, p))
                    total += st.st_size
                    if is_enc:
                        enc_count += 1
                    else:
                        plain_count += 1
        except OSError:
            pass
        files.sort(key=lambda x: x[0])
        now = time.time()
        remain_files = deque(files)
        if limit_gb > 0:
            limit_bytes = int(limit_gb * 1024 ** 3)
            while total > limit_bytes and remain_files:
                mt, sz, p = remain_files[0]
                if now - mt < 180:  # 保护正在写入 / 刚加密的新片段
                    break
                try:
                    os.remove(p)
                    total -= sz
                    if p.endswith(ENC_SUFFIX):
                        enc_count -= 1
                    else:
                        plain_count -= 1
                except OSError:
                    pass
                remain_files.popleft()
        remain = len(remain_files)
        try:
            du = shutil.disk_usage(RECORDINGS_DIR)
            free_b, total_b = du.free, du.total
        except OSError:
            free_b = total_b = 0
        with self._lock:
            self.stats = {
                "used_bytes": total,
                "files": remain,
                "enc_files": max(0, enc_count),
                "plain_files": max(0, plain_count),
                "free_bytes": free_b,
                "total_bytes": total_b,
                "limit_gb": limit_gb,
            }

    # ---------- recordings listing ----------
    def list_recordings(self, camera_id: int, date: str = None, limit: int = 500):
        d = RECORDINGS_DIR / f"cam{camera_id}"
        if not d.is_dir():
            return []
        pat = re.compile(rf"^cam{camera_id}_(\d{{8}})_(\d{{6}})\.mp4(\.enc)?$")
        by_name = {}
        try:
            for e in os.scandir(d):
                m = pat.match(e.name)
                if not m:
                    continue
                if date and m.group(1) != date:
                    continue
                logical = e.name[:-len(ENC_SUFFIX)] if m.group(3) else e.name
                encrypted = bool(m.group(3))
                try:
                    st = e.stat()
                except OSError:
                    continue
                # 正在录制的分片还没有收尾（没有 moov），暂不列出，避免播放半截文件
                if not encrypted and (time.time() - st.st_mtime < SEGMENT_SECONDS + 30) and not _mp4_has_moov(e.path):
                    continue
                cur = by_name.get(logical)
                # 同一段录像同时存在明文与密文（加密刚完成的瞬间）时优先密文
                if cur is not None and cur["encrypted"] and not encrypted:
                    continue
                by_name[logical] = {
                    "file": logical,
                    "date": m.group(1),
                    "time": m.group(2),
                    "size": st.st_size,
                    "mtime": st.st_mtime,
                    "encrypted": encrypted,
                }
        except OSError:
            return []
        items = list(by_name.values())
        items.sort(key=lambda x: (x["date"], x["time"]), reverse=True)
        return items[:limit]

    def list_dates(self, camera_id: int):
        d = RECORDINGS_DIR / f"cam{camera_id}"
        if not d.is_dir():
            return []
        pat = re.compile(rf"^cam{camera_id}_(\d{{8}})_(\d{{6}})\.mp4(\.enc)?$")
        by_name = {}
        try:
            for e in os.scandir(d):
                m = pat.match(e.name)
                if not m:
                    continue
                logical = e.name[:-len(ENC_SUFFIX)] if m.group(3) else e.name
                if logical in by_name and by_name[logical][1] and not m.group(3):
                    continue
                try:
                    est = e.stat()
                except OSError:
                    continue
                if not m.group(3) and (time.time() - est.st_mtime < SEGMENT_SECONDS + 30) and not _mp4_has_moov(e.path):
                    continue
                by_name[logical] = (m.group(1), bool(m.group(3)), est.st_size)
        except OSError:
            return []
        counts = {}
        for dt, _enc, size in by_name.values():
            item = counts.setdefault(dt, {"date": dt, "count": 0, "size": 0})
            item["count"] += 1
            item["size"] += size
        return sorted(counts.values(), key=lambda x: x["date"], reverse=True)