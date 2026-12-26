"""录像文件 AES-256-CTR 加密存储 + 透明解密读取。

- 每个密文文件 = 16 字节随机 IV + AES-256-CTR 密文（密文与明文等长）。
- 密钥保存在 /config/recording.key（32 字节，权限 600），只生成一次。
- CTR 模式支持任意偏移解密，因此回放时可以直接处理 HTTP Range 请求（拖动进度条）。
"""
import os
import secrets
import threading
from pathlib import Path

from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes

CONFIG_DIR = Path(os.environ.get("CONFIG_DIR", "/config"))
KEY_FILE = CONFIG_DIR / "recording.key"
ENC_SUFFIX = ".enc"
IV_LEN = 16
CHUNK = 1024 * 1024
CTR_UNIT = 16  # AES 分组长度（CTR 计数器步进单位）


class RecordingCrypto:
    def __init__(self, key_path: Path = KEY_FILE):
        self.key_path = Path(key_path)
        self._lock = threading.Lock()
        self.key = self._load_or_create_key()

    def _load_or_create_key(self) -> bytes:
        self.key_path.parent.mkdir(parents=True, exist_ok=True)
        with self._lock:
            if self.key_path.exists():
                data = self.key_path.read_bytes()
                if len(data) == 32:
                    return data
            k = secrets.token_bytes(32)
            tmp = self.key_path.with_name(self.key_path.name + ".tmp")
            tmp.write_bytes(k)
            try:
                os.chmod(tmp, 0o600)
            except OSError:
                pass
            os.replace(tmp, self.key_path)
            return k

    def _cipher(self, iv16: bytes):
        return Cipher(algorithms.AES(self.key), modes.CTR(iv16)).encryptor()

    def encrypt_file(self, src: Path) -> Path:
        """把明文文件加密为 <src>.enc（先写 .tmp 再原子替换），成功后删除明文。"""
        src = Path(src)
        dst = src.with_name(src.name + ENC_SUFFIX)
        tmp = src.with_name(src.name + ENC_SUFFIX + ".tmp")
        iv = secrets.token_bytes(IV_LEN)
        enc = self._cipher(iv)
        try:
            with open(src, "rb") as fin, open(tmp, "wb") as fout:
                fout.write(iv)
                while True:
                    chunk = fin.read(CHUNK)
                    if not chunk:
                        break
                    fout.write(enc.update(chunk))
                fout.write(enc.finalize())
                fout.flush()
                os.fsync(fout.fileno())
            os.replace(tmp, dst)
        except Exception:
            try:
                tmp.unlink()
            except OSError:
                pass
            raise
        try:
            src.unlink()
        except OSError:
            pass
        return dst

    def decrypt_range(self, path: Path, start: int, length: int):
        """产出明文中 [start, start+length) 这段字节（用于 HTTP Range 回放）。"""
        with open(path, "rb") as f:
            iv = f.read(IV_LEN)
            if len(iv) != IV_LEN:
                raise ValueError("加密录像文件头损坏")
            block_index, skip = divmod(start, CTR_UNIT)
            counter_int = (int.from_bytes(iv, "big") + block_index) % (1 << 128)
            counter = counter_int.to_bytes(16, "big")
            dec = Cipher(algorithms.AES(self.key), modes.CTR(counter)).decryptor()
            if skip:
                # 先喂入块首的 skip 个字节以对齐密钥流
                f.seek(IV_LEN + start - skip)
                dec.update(f.read(skip))
            f.seek(IV_LEN + start)
            remain = length
            while remain > 0:
                chunk = f.read(min(CHUNK, remain))
                if not chunk:
                    break
                remain -= len(chunk)
                yield dec.update(chunk)