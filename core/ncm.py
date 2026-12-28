# core/ncm.py
import base64
import json
import operator
import struct
from dataclasses import dataclass
from typing import BinaryIO, Iterator

from Crypto.Cipher import AES

CORE_KEY = bytes.fromhex("687A4852416D736F356B496E62617857")  # 'hzHRAmso5kInbaxW'
META_KEY = bytes.fromhex("2331346C6A6B5F215C5D2630553C2728")  # "#14ljk_!\\]&0U<'("
MAGIC = b"CTENFDAM"

# 头部长度上限：损坏或恶意文件可能用超大长度字段引导无界读取。
# 真实 NCM 的密钥块很小（几十字节），metadata 通常几 KB，封面一般不超过几 MB；
# 这里给出足够宽松、但仍有界的上限。
MAX_KEY_LEN = 4096
MAX_META_LEN = 8 * 1024 * 1024
MAX_COVER_LEN = 32 * 1024 * 1024

_CHUNK_SIZE = 1 << 20  # 1 MiB，256 的整数倍，故每块都从密钥垫相位 0 开始


def _unpad(data: bytes) -> bytes:
    if not data:
        return data
    n = data[-1]
    if n == 0 or n > len(data):
        return data
    return data[:-n]


def _xor_bytes(data: bytes, mask: int) -> bytes:
    return bytes(b ^ mask for b in data)


def build_keybox(rc4_key: bytes) -> bytes:
    box = bytearray(range(256))
    last_byte = 0
    key_offset = 0
    for i in range(256):
        swap = box[i]
        c = (swap + last_byte + rc4_key[key_offset]) & 0xFF
        key_offset = (key_offset + 1) % len(rc4_key)
        box[i] = box[c]
        box[c] = swap
        last_byte = c
    return bytes(box)


def keystream_pad(rc4_key: bytes) -> bytes:
    """密钥流以 256 字节为周期（每字节只取决于 (i+1) mod 256），
    预计算这一个周期的 256 字节密钥垫。"""
    box = build_keybox(rc4_key)
    pad = bytearray(256)
    for i in range(256):
        j = (i + 1) & 0xFF
        pad[i] = box[(box[j] + box[(box[j] + j) & 0xFF]) & 0xFF]
    return bytes(pad)


def _xor_with_pad(pad: bytes, data: bytes) -> bytes:
    """用 256 字节周期密钥垫异或数据；优先 numpy，导入失败时回退 strxor。"""
    if not data:
        return b""
    try:
        import numpy as np
    except Exception:
        # Android/Chaquopy 不装 numpy；Crypto.Util.strxor 是 C 实现，结果逐字节一致。
        return _xor_with_pad_strxor(pad, data)
    pad_arr = np.frombuffer(pad, dtype=np.uint8)
    arr = np.frombuffer(data, dtype=np.uint8)
    out = np.empty_like(arr)
    chunk = _CHUNK_SIZE
    for off in range(0, arr.size, chunk):
        block = arr[off:off + chunk]
        np.bitwise_xor(block, np.resize(pad_arr, block.size), out=out[off:off + chunk])
    return out.tobytes()


def _xor_with_pad_strxor(pad: bytes, data: bytes) -> bytes:
    from Crypto.Util.strxor import strxor

    out = bytearray()
    for off in range(0, len(data), _CHUNK_SIZE):
        block = data[off:off + _CHUNK_SIZE]  # 每块长度均为 256 的倍数（末块除外）
        key = pad * (len(block) // 256) + pad[:len(block) % 256]
        out += strxor(block, key)
    return bytes(out)


def xor_audio(rc4_key: bytes, data: bytes) -> bytes:
    """用周期性密钥垫 + numpy 位运算分块异或。numpy ufunc 计算时会释放 GIL，
    使批量转换时界面线程仍能流畅运行；结果与逐字节算法完全一致。
    没有 numpy 时回退到 Crypto.Util.strxor（重复 256 字节 pad）。"""
    if not data:
        return b""
    return _xor_with_pad(keystream_pad(rc4_key), data)


class NotNcmError(ValueError):
    pass


class NcmNeedMoreData(Exception):
    """NCM header 前缀不足；required 为当前字段结束所需的总字节数。"""

    def __init__(self, required: int):
        self.required = int(required)
        super().__init__(f"NCM header 数据不足，至少需要 {self.required} 字节")


@dataclass
class NcmContent:
    rc4_key: bytes
    metadata: dict
    cover: bytes
    audio: bytes  # 已解密的原始音频字节


@dataclass
class NcmHeader:
    rc4_key: bytes
    metadata: dict
    cover: bytes
    audio_offset: int  # 音频起始偏移（header 总长度）


def _read(data: bytes, offset: int, size: int, label: str) -> bytes:
    """从 data[offset:] 读取 size 字节，数据不足时抛出明确的 NotNcmError。"""
    if offset + size > len(data):
        raise NotNcmError(f"文件被截断：读取 {label} 需要 {size} 字节，"
                          f"但只剩 {len(data) - offset} 字节")
    return data[offset:offset + size]


def _need(data: bytes, offset: int, size: int) -> bytes:
    """读取 header 字段；数据不足时抛出带精确总字节需求的 NcmNeedMoreData。"""
    end = offset + size
    if end > len(data):
        raise NcmNeedMoreData(end)
    return data[offset:end]


def _check_magic(data: bytes) -> None:
    n = len(data)
    if n < len(MAGIC):
        # 前缀与魔数不匹配时立即判为非 NCM；匹配则只是还需要更多字节。
        if bytes(data[:n]) != MAGIC[:n]:
            raise NotNcmError("文件头不是 CTENFDAM，非 NCM 文件")
        raise NcmNeedMoreData(len(MAGIC))
    if bytes(data[:len(MAGIC)]) != MAGIC:
        raise NotNcmError("文件头不是 CTENFDAM，非 NCM 文件")


def parse_ncm_header(data: bytes) -> NcmHeader:
    """只解析 NCM header（不解密音频）。

    数据不足时抛 NcmNeedMoreData（required 为当前字段结束所需的总字节数）；
    魔数错误、头部长度异常或截断时抛 NotNcmError。不读取/不解密音频。
    """
    _check_magic(data)
    _need(data, len(MAGIC), 2)  # 2 字节间隔
    offset = len(MAGIC) + 2

    key_len = struct.unpack("<I", _need(data, offset, 4))[0]
    offset += 4
    if key_len > MAX_KEY_LEN:
        raise NotNcmError(f"密钥块长度异常：{key_len} 字节")
    key_data = _need(data, offset, key_len)
    offset += key_len
    # 保持旧行为：密钥块长度不是 16 的倍数时由 AES 抛 ValueError（损坏文件）。
    key_dec = _unpad(AES.new(CORE_KEY, AES.MODE_ECB).decrypt(_xor_bytes(key_data, 0x64)))
    rc4_key = key_dec[17:]  # 去掉 'neteasecloudmusic'

    meta_len = struct.unpack("<I", _need(data, offset, 4))[0]
    offset += 4
    if meta_len > MAX_META_LEN:
        raise NotNcmError(f"metadata 长度异常：{meta_len} 字节")
    if meta_len:
        meta_raw = _xor_bytes(_need(data, offset, meta_len), 0x63)
        offset += meta_len
        meta_b64 = base64.b64decode(meta_raw[22:])  # 去掉 "163 key(Don't modify):"
        meta_dec = _unpad(AES.new(META_KEY, AES.MODE_ECB).decrypt(meta_b64))
        metadata = json.loads(meta_dec[6:])  # 去掉 'music:'
    else:
        metadata = {}

    _need(data, offset, 4)  # CRC32，值本身不用
    offset += 4
    _need(data, offset, 5)  # gap
    offset += 5
    img_len = struct.unpack("<I", _need(data, offset, 4))[0]
    offset += 4
    if img_len > MAX_COVER_LEN:
        raise NotNcmError(f"封面长度异常：{img_len} 字节")
    cover = _need(data, offset, img_len)
    offset += img_len

    return NcmHeader(rc4_key=rc4_key, metadata=metadata, cover=cover, audio_offset=offset)


def _read_stream(stream: BinaryIO, size: int) -> bytes:
    """尽力从流读满 size 字节；遇到 EOF 返回已读部分（可能为空）。"""
    parts = []
    remaining = size
    while remaining > 0:
        part = stream.read(remaining)
        if not part:
            break
        parts.append(part)
        remaining -= len(part)
    if not parts:
        return b""
    if len(parts) == 1:
        return bytes(parts[0])
    return b"".join(parts)


def read_ncm_header(stream: BinaryIO) -> NcmHeader:
    """从二进制流按需读取 NCM header，读到 header 末尾即停（不预读音频）。

    流在 header 结束前 EOF 视为损坏并抛 NotNcmError；失败后流位置不保证。
    成功返回时流位置恰为 header.audio_offset。
    """
    buf = bytearray()
    while True:
        try:
            return parse_ncm_header(bytes(buf))
        except NcmNeedMoreData as exc:
            want = exc.required - len(buf)
            if want <= 0:  # 防御：解析器未推进时避免死循环
                raise NotNcmError("NCM header 解析未推进，文件可能已损坏")
            part = _read_stream(stream, want)
            if len(part) < want:
                raise NotNcmError(
                    f"文件被截断：NCM header 需要至少 {exc.required} 字节，"
                    f"但只有 {len(buf) + len(part)} 字节")
            buf.extend(part)


def _iter_decrypted_chunks(stream: BinaryIO, rc4_key: bytes,
                           chunk_size: int) -> Iterator[bytes]:
    while True:
        block = _read_stream(stream, chunk_size)
        if not block:
            return
        yield xor_audio(rc4_key, block)


def iter_decrypted_chunks(stream: BinaryIO, rc4_key: bytes,
                          chunk_size: int = 1 << 20) -> Iterator[bytes]:
    """从流当前位置分块读取并解密音频（XOR），chunk_size 须为 256 的正整数倍。

    每次最多持有一个 chunk 的内存；短读会先凑满 chunk，保证密钥垫相位正确。
    调用方通常先 read_ncm_header(stream)，再在 audio_offset 处调用本函数。
    """
    try:
        chunk_size = operator.index(chunk_size)
    except TypeError:
        raise ValueError("chunk_size 必须是 256 的正整数倍")
    if chunk_size <= 0 or chunk_size % 256 != 0:
        raise ValueError("chunk_size 必须是 256 的正整数倍")
    return _iter_decrypted_chunks(stream, rc4_key, chunk_size)


def parse_ncm(data: bytes, decode_audio: bool = True) -> "NcmContent":
    """旧接口：一次性解析整个 NCM（含音频），保留原有行为。"""
    try:
        header = parse_ncm_header(data)
    except NcmNeedMoreData as exc:
        raise NotNcmError(
            f"文件被截断：NCM header 需要至少 {exc.required} 字节，"
            f"但只有 {len(data)} 字节") from None

    audio = xor_audio(header.rc4_key, data[header.audio_offset:]) if decode_audio else b""
    return NcmContent(rc4_key=header.rc4_key, metadata=header.metadata,
                      cover=header.cover, audio=audio)
