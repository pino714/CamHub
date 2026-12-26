"""一次性维护脚本：把旧的 fragmented MP4 加密录像重封装为可拖动进度的标准 MP4。

背景：v1.3.1 及更早版本的录像使用 `empty_moov + moof` 分片式 MP4，文件里没有 sidx 索引，
ExoPlayer 等播放器会把它判定为「不可 seek」，表现为进度条拖不动。
v1.3.2 起新录像直接写成 faststart 标准 MP4；本脚本负责把**旧录像**逐个重封装：

    .mp4.enc → 解密到临时文件 → ffmpeg -c copy -movflags +faststart → 重新加密 → 原子替换原文件

特点：
- 无损：只重排索引（remux），不重新编码，速度快；保留原文件的修改时间（不影响按时间清理）。
- 幂等：已是标准 MP4 的文件会被跳过，可重复执行。
- 只处理 `.mp4.enc`（已封存的密文）；正在录制的片段不会被碰到。
- 临时文件与目标文件在同一目录（同一文件系统），替换是原子的；失败不会破坏原文件。

用法（在运行 CamHub 的宿主机或容器终端中执行）：

    docker exec <容器名> python -m app.remux            # 开始转换
    docker exec <容器名> python -m app.remux --dry-run  # 只检查哪些需要转换，不改文件
    docker exec <容器名> python -m app.remux --cam 1    # 只处理 cam1
"""
from __future__ import annotations

import argparse
import os
import subprocess
import sys
import time
from pathlib import Path

from .crypto import ENC_SUFFIX, IV_LEN, RecordingCrypto

CONFIG_DIR = Path(os.environ.get("CONFIG_DIR", "/config"))
RECORDINGS_DIR = Path(os.environ.get("RECORDINGS_DIR", "/recordings"))
KEY_FILE = CONFIG_DIR / "recording.key"

HEAD_BYTES = 2 * 1024 * 1024  # 判断是否分片式 MP4 只需看文件头部


def _decrypt_head(crypto: RecordingCrypto, src: Path, plain_size: int, n: int = HEAD_BYTES) -> bytes:
    take = min(plain_size, n)
    if take <= 0:
        return b""
    out = bytearray()
    for chunk in crypto.decrypt_range(src, 0, take):
        out.extend(chunk)
    return bytes(out[:take])


def _decrypt_full(crypto: RecordingCrypto, src: Path, plain_size: int, dest: Path) -> None:
    with open(dest, "wb") as f:
        for chunk in crypto.decrypt_range(src, 0, plain_size):
            f.write(chunk)
        f.flush()
        os.fsync(f.fileno())


def _is_fragmented(head: bytes) -> bool:
    """分片式 MP4 的 moov 里有 mvex，随后是 moof；标准 MP4 两者都没有。"""
    return b"mvex" in head or b"moof" in head


def _fmt_mb(n: int) -> str:
    return f"{n / 1024.0 / 1024.0:.1f} MB"


def process_file(crypto: RecordingCrypto, path: Path, dry_run: bool = False) -> str:
    """返回 'skip' / 'would' / 'converted'。失败抛异常，原文件不受影响。"""
    st = path.stat()
    plain_size = st.st_size - IV_LEN
    if plain_size <= 0:
        return "skip"
    head = _decrypt_head(crypto, path, plain_size)
    if not _is_fragmented(head):
        return "skip"
    if dry_run:
        return "would"

    pid = os.getpid()
    # 临时文件名不以 .mp4 / .mp4.enc 结尾，不会被服务端的加密循环 / 清理任务/录像列表误扫到
    tmp_plain = path.with_name(f"{path.name}.{pid}.remux")
    tmp_out = path.with_name(f"{path.name}.{pid}.out")
    tmp_enc = tmp_out.with_name(tmp_out.name + ".enc")
    try:
        _decrypt_full(crypto, path, plain_size, tmp_plain)
        cmd = [
            "ffmpeg", "-y", "-hide_banner", "-loglevel", "error", "-nostdin",
            "-i", str(tmp_plain),
            "-map", "0:v:0", "-c:v", "copy", "-an",
            "-movflags", "+faststart",
            "-f", "mp4",  # 临时文件后缀不是 .mp4，需显式指定封装格式
            str(tmp_out),
        ]
        r = subprocess.run(cmd, capture_output=True, text=True)
        if r.returncode != 0 or not tmp_out.is_file() or tmp_out.stat().st_size < 1024:
            err = (r.stderr or "").strip().splitlines()
            raise RuntimeError("ffmpeg 重封装失败: " + (err[-1] if err else f"exit={r.returncode}"))
        new_enc = crypto.encrypt_file(tmp_out)  # 会删除 tmp_out
        if not new_enc.is_file():
            raise RuntimeError("重新加密失败")
        os.replace(new_enc, path)
        os.utime(path, (st.st_atime, st.st_mtime))  # 保留原修改时间
        return "converted"
    finally:
        for p in (tmp_plain, tmp_out, tmp_enc):
            try:
                if p.exists():
                    p.unlink()
            except OSError:
                pass


def main(argv=None) -> int:
    ap = argparse.ArgumentParser(description="把旧的 fragmented MP4 加密录像重封装为可拖动进度的标准 MP4")
    ap.add_argument("--dry-run", action="store_true", help="只检查需要转换的文件，不修改任何录像")
    ap.add_argument("--cam", type=int, default=None, help="只处理指定摄像头编号（如 1）")
    args = ap.parse_args(argv)

    if not KEY_FILE.is_file():
        print(f"[remux] 找不到录像密钥 {KEY_FILE}，中止（请确认在 CamHub 容器内运行）。", file=sys.stderr)
        return 2
    crypto = RecordingCrypto(KEY_FILE)

    files = []
    dirs = sorted(p for p in RECORDINGS_DIR.glob("cam*") if p.is_dir())
    for cam_dir in dirs:
        if args.cam is not None and cam_dir.name != f"cam{args.cam}":
            continue
        for p in cam_dir.glob("*" + ENC_SUFFIX):
            if not p.name.endswith(".mp4" + ENC_SUFFIX):
                continue
            try:
                files.append((p.stat().st_mtime, p))
            except OSError:
                continue
    files.sort()
    total = len(files)
    mode = "试运行（不修改文件）" if args.dry_run else "开始转换"
    print(f"[remux] 发现 {total} 个加密录像文件，{mode} ...", flush=True)

    converted = skipped = failed = would = 0
    t_start = time.time()
    for i, (_mt, p) in enumerate(files, 1):
        t0 = time.time()
        try:
            res = process_file(crypto, p, args.dry_run)
        except Exception as e:  # noqa: BLE001
            failed += 1
            print(f"[remux] [{i}/{total}] {p.name} 失败: {e}", flush=True)
            continue
        if res == "converted":
            converted += 1
            size = p.stat().st_size
            print(f"[remux] [{i}/{total}] {p.name} 已转换 ({_fmt_mb(size)}, {time.time() - t0:.1f}s)", flush=True)
        elif res == "would":
            would += 1
            print(f"[remux] [{i}/{total}] {p.name} 需要转换 ({_fmt_mb(p.stat().st_size)})", flush=True)
        else:
            skipped += 1
            if i % 20 == 0 or i == total:
                print(f"[remux] 进度 {i}/{total}：已转换 {converted}，跳过 {skipped}，失败 {failed}", flush=True)
    dt = time.time() - t_start
    print(
        f"[remux] 完成：共 {total} 个，转换 {converted}，跳过(已兼容) {skipped}，"
        f"待转换(试运行) {would}，失败 {failed}，耗时 {dt:.1f}s",
        flush=True,
    )
    return 0 if failed == 0 else 1


if __name__ == "__main__":
    sys.exit(main())