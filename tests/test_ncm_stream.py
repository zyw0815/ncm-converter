# tests/test_ncm_stream.py
"""NCM 流式/增量解析测试：header 前缀、required 精确值、分块解密、
无 numpy 回退、损坏/恶意头部与旧 parse_ncm 兼容。"""
import base64
import io
import struct
import sys

import pytest
from Crypto.Cipher import AES

from core.ncm import (
    CORE_KEY,
    MAGIC,
    MAX_COVER_LEN,
    MAX_KEY_LEN,
    MAX_META_LEN,
    META_KEY,
    NcmHeader,
    NcmNeedMoreData,
    NotNcmError,
    build_keybox,
    iter_decrypted_chunks,
    parse_ncm,
    parse_ncm_header,
    read_ncm_header,
    xor_audio,
)
from tests.conftest import build_ncm

KEY = b"0123456789abcdef"
META = {"musicName": "Song", "artist": [["Singer", 1]], "album": "Album", "format": "mp3"}
MP3_AUDIO = b"\xff\xfb\x90\x00" + bytes((i * 7 + 3) & 0xFF for i in range(4096))


def _naive_xor(key: bytes, data: bytes) -> bytes:
    box = build_keybox(key)
    out = bytearray(len(data))
    for i in range(len(data)):
        j = (i + 1) & 0xFF
        out[i] = data[i] ^ box[(box[j] + box[(box[j] + j) & 0xFF]) & 0xFF]
    return bytes(out)


def _pad(data: bytes) -> bytes:
    pad = 16 - len(data) % 16
    return data + bytes([pad]) * pad


def _raw_header(rc4_key: bytes = KEY, meta_plain: bytes = None, cover: bytes = b"",
                key_len=None, meta_len=None, img_len=None) -> bytes:
    """手工构造 header，便于测试 meta_len=0 / 非法 JSON / 长度覆盖。"""
    key_plain = b"neteasecloudmusic" + rc4_key
    enc = AES.new(CORE_KEY, AES.MODE_ECB).encrypt(_pad(key_plain))
    key_data = bytes(b ^ 0x64 for b in enc)
    if meta_plain is None:
        meta_plain = b"music:{}"
    meta_enc = AES.new(META_KEY, AES.MODE_ECB).encrypt(_pad(meta_plain))
    meta_pref = b"163 key(Don't modify):" + base64.b64encode(meta_enc)
    meta_data = bytes(b ^ 0x63 for b in meta_pref)

    out = bytearray(MAGIC)
    out += b"\x00\x00"
    out += struct.pack("<I", len(key_data) if key_len is None else key_len)
    out += key_data
    out += struct.pack("<I", len(meta_data) if meta_len is None else meta_len)
    out += meta_data
    out += struct.pack("<I", 0)
    out += b"\x00" * 5
    out += struct.pack("<I", len(cover) if img_len is None else img_len)
    out += cover
    return bytes(out)


class _CountingStream:
    """记录读取字节数的 BytesIO 包装，用来确认没有越界预读。"""

    def __init__(self, data: bytes):
        self._bio = io.BytesIO(data)
        self.total = 0
        self.reads = []

    def read(self, n=-1):
        chunk = self._bio.read(n)
        self.total += len(chunk)
        self.reads.append(n)
        return chunk

    def tell(self):
        return self._bio.tell()


class _ShortReadStream:
    """每次最多返回 max_read 字节，模拟管道/SAF 流的短读。"""

    def __init__(self, data: bytes, max_read: int = 7):
        self._bio = io.BytesIO(data)
        self.max_read = max_read

    def read(self, n=-1):
        if n is None or n < 0:
            n = self.max_read
        return self._bio.read(min(n, self.max_read))


# ---------------------------------------------------------------------------
# header 解析
# ---------------------------------------------------------------------------

def test_parse_header_matches_full_parse():
    cover = b"\xff\xd8\xff\xe0COVERDATA" * 4
    audio = b"fLaC" + bytes((i * 13) & 0xFF for i in range(1000))
    data = build_ncm(audio, META, cover=cover, rc4_key=KEY)

    header = parse_ncm_header(data)
    assert isinstance(header, NcmHeader)
    assert header.rc4_key == KEY
    assert header.metadata == META
    assert header.cover == cover
    # header 后紧接 XOR 后的音频，audio_offset 即 header 总长度
    assert data[header.audio_offset:] == xor_audio(KEY, audio)

    full = parse_ncm(data)
    assert full.rc4_key == header.rc4_key
    assert full.metadata == header.metadata
    assert full.cover == header.cover
    assert full.audio == audio


def test_parse_header_does_not_need_audio():
    data = build_ncm(b"", META, cover=b"IMG", rc4_key=KEY)
    header = parse_ncm_header(data)
    assert header.audio_offset == len(data)
    assert parse_ncm(data).audio == b""


def test_parse_header_insufficient_prefix_has_exact_required():
    meta = {"musicName": "Song", "format": "flac"}
    data = build_ncm(MP3_AUDIO, meta, cover=b"C" * 123, rc4_key=KEY)
    header_end = len(build_ncm(b"", meta, cover=b"C" * 123, rc4_key=KEY))
    assert header_end < len(data)

    for n in range(header_end):
        with pytest.raises(NcmNeedMoreData) as ei:
            parse_ncm_header(data[:n])
        assert ei.value.required > n
        assert ei.value.required <= header_end

    # 恰好砍在 header 末尾时解析成功，required 不会超出 header
    header = parse_ncm_header(data[:header_end])
    assert header.audio_offset == header_end


def test_parse_header_required_at_each_field_boundary():
    data = build_ncm(b"", META, cover=b"C" * 777, rc4_key=KEY)
    header_end = len(data)
    key_len = struct.unpack_from("<I", data, 10)[0]
    key_end = 14 + key_len
    meta_len = struct.unpack_from("<I", data, key_end)[0]
    meta_end = key_end + 4 + meta_len
    img_len_off = meta_end + 4 + 5
    img_len = struct.unpack_from("<I", data, img_len_off)[0]
    cover_end = img_len_off + 4 + img_len
    assert cover_end == header_end

    def required_for(n):
        with pytest.raises(NcmNeedMoreData) as ei:
            parse_ncm_header(data[:n])
        return ei.value.required

    assert required_for(0) == 8
    assert required_for(7) == 8
    assert required_for(8) == 10
    assert required_for(10) == 14
    assert required_for(14) == key_end
    assert required_for(key_end - 1) == key_end
    assert required_for(key_end) == key_end + 4
    assert required_for(key_end + 4) == meta_end
    assert required_for(meta_end - 1) == meta_end
    assert required_for(meta_end) == meta_end + 4       # crc32
    assert required_for(meta_end + 4) == meta_end + 9   # 5 字节 gap
    assert required_for(meta_end + 9) == meta_end + 13  # img_len
    assert required_for(meta_end + 12) == meta_end + 13
    assert required_for(header_end - 1) == header_end


def test_parse_header_bad_magic_and_short_prefix():
    with pytest.raises(NcmNeedMoreData) as ei:
        parse_ncm_header(b"")
    assert ei.value.required == 8

    # 是魔数的真前缀：只是数据不足
    with pytest.raises(NcmNeedMoreData):
        parse_ncm_header(b"CTEN")
    with pytest.raises(NcmNeedMoreData):
        parse_ncm_header(MAGIC[:7])

    # 不是魔数前缀：立即坏文件
    for bad in (b"X", b"XY", b"NOTANCM!" + b"\x00" * 64, b"CTENFDAN" + b"\x00" * 32):
        with pytest.raises(NotNcmError):
            parse_ncm_header(bad)


def test_parse_header_empty_metadata():
    data = _raw_header(KEY, meta_plain=b"music:{}")
    header = parse_ncm_header(data)
    assert header.metadata == {}
    assert header.rc4_key == KEY
    assert header.audio_offset == len(data)


# ---------------------------------------------------------------------------
# 恶意/损坏头部保护
# ---------------------------------------------------------------------------

def test_header_length_caps_reject_absurd_values():
    data = build_ncm(b"", META, cover=b"C" * 32, rc4_key=KEY)
    key_end = 14 + struct.unpack_from("<I", data, 10)[0]
    meta_len = struct.unpack_from("<I", data, key_end)[0]
    meta_end = key_end + 4 + meta_len
    img_len_off = meta_end + 9

    for offset in (10, key_end, img_len_off):
        bad = bytearray(data)
        struct.pack_into("<I", bad, offset, 0xFFFFFFFF)
        with pytest.raises(NotNcmError):
            parse_ncm_header(bytes(bad))

    # 刚好超过上限也要拒绝，且是 NotNcmError（不是要求读取巨大前缀的 need_more）
    with pytest.raises(NotNcmError):
        parse_ncm_header(_raw_header(KEY, key_len=MAX_KEY_LEN + 1))
    with pytest.raises(NotNcmError):
        parse_ncm_header(_raw_header(KEY, meta_len=MAX_META_LEN + 1))
    with pytest.raises(NotNcmError):
        parse_ncm_header(_raw_header(KEY, img_len=MAX_COVER_LEN + 1))


def test_header_reasonable_large_cover_still_parses():
    cover = b"\xff\xd8" + b"x" * (512 * 1024)
    data = build_ncm(b"", META, cover=cover, rc4_key=KEY)
    header = parse_ncm_header(data)
    assert header.cover == cover
    assert header.audio_offset == len(data)


def test_read_header_truncated_is_not_ncm_error():
    data = build_ncm(MP3_AUDIO, META, cover=b"C" * 64, rc4_key=KEY)
    header_end = len(build_ncm(b"", META, cover=b"C" * 64, rc4_key=KEY))

    with pytest.raises(NotNcmError):
        read_ncm_header(io.BytesIO(b""))
    with pytest.raises(NotNcmError):
        read_ncm_header(io.BytesIO(data[:header_end - 1]))
    with pytest.raises(NotNcmError):
        read_ncm_header(io.BytesIO(data[:5]))
    with pytest.raises(NotNcmError):
        read_ncm_header(io.BytesIO(b"NOTANCM" + b"\x00" * 128))


def test_read_header_only_consumes_header_bytes():
    data = build_ncm(MP3_AUDIO, META, cover=b"C" * 200, rc4_key=KEY)
    header_end = len(build_ncm(b"", META, cover=b"C" * 200, rc4_key=KEY))

    stream = _CountingStream(data)
    header = read_ncm_header(stream)
    assert header.audio_offset == header_end
    assert stream.tell() == header_end
    assert stream.total == header_end

    # 流位置正好在音频起点，可继续分块解密
    audio = b"".join(iter_decrypted_chunks(stream, header.rc4_key, chunk_size=256))
    assert audio == MP3_AUDIO


def test_read_header_handles_short_reads():
    data = build_ncm(MP3_AUDIO, META, cover=b"C" * 300, rc4_key=KEY)
    header_end = len(build_ncm(b"", META, cover=b"C" * 300, rc4_key=KEY))
    stream = _ShortReadStream(data, max_read=7)

    header = read_ncm_header(stream)
    assert header.audio_offset == header_end
    assert header.metadata == META
    audio = b"".join(iter_decrypted_chunks(stream, header.rc4_key, chunk_size=256))
    assert audio == MP3_AUDIO


def test_corrupt_key_length_raises_generic_decrypt_error():
    # key_len 不是 16 的倍数：旧实现由 AES 抛 ValueError；converter 会归类为“损坏”
    bad = MAGIC + b"\x00\x00" + struct.pack("<I", 15) + b"x" * 15
    with pytest.raises(Exception) as ei:
        parse_ncm_header(bad)
    assert not isinstance(ei.value, (NotNcmError, NcmNeedMoreData))


def test_corrupt_metadata_json_raises():
    bad = _raw_header(KEY, meta_plain=b"music:{not valid json")
    with pytest.raises(Exception) as ei:
        parse_ncm_header(bad)
    assert not isinstance(ei.value, (NotNcmError, NcmNeedMoreData))


# ---------------------------------------------------------------------------
# XOR / 无 numpy 回退
# ---------------------------------------------------------------------------

def test_xor_fallback_without_numpy_matches_numpy(monkeypatch):
    data = bytes((i * 131 + 7) & 0xFF for i in range((1 << 20) + 37))
    expected = xor_audio(KEY, data)
    assert expected == _naive_xor(KEY, data)

    monkeypatch.setitem(sys.modules, "numpy", None)
    assert xor_audio(KEY, data) == expected
    assert xor_audio(KEY, b"") == b""


def test_xor_fallback_uses_crypto_strxor(monkeypatch):
    import Crypto.Util.strxor as strxor_module

    calls = []
    real = strxor_module.strxor

    def spy(a, b):
        calls.append(len(a))
        return real(a, b)

    monkeypatch.setattr(strxor_module, "strxor", spy)
    monkeypatch.setitem(sys.modules, "numpy", None)
    plain = bytes((i * 29 + 1) & 0xFF for i in range(256 * 3 + 17))
    out = xor_audio(KEY, plain)
    assert out == _naive_xor(KEY, plain)
    assert calls and sum(calls) == len(plain)


# ---------------------------------------------------------------------------
# iter_decrypted_chunks
# ---------------------------------------------------------------------------

def test_iter_chunks_validates_chunk_size_eagerly():
    stream = io.BytesIO(b"x" * 1024)
    for bad in (0, -256, 1, 100, 255, 300, 12.5, "256", None):
        with pytest.raises(ValueError):
            iter_decrypted_chunks(stream, KEY, bad)
    # 合法值返回迭代器（validation 在调用时就已完成）
    it = iter_decrypted_chunks(stream, KEY, 256)
    assert next(it) == xor_audio(KEY, b"x" * 256)


def test_iter_chunks_multi_chunk_and_tail():
    plain = bytes((i * 37 + 11) & 0xFF for i in range(256 * 5 + 37))
    expected = xor_audio(KEY, plain)
    stream = io.BytesIO(plain)
    chunks = list(iter_decrypted_chunks(stream, KEY, chunk_size=256))
    assert [len(c) for c in chunks] == [256, 256, 256, 256, 256, 37]
    assert b"".join(chunks) == expected
    assert b"".join(chunks) == _naive_xor(KEY, plain)


def test_iter_chunks_empty_stream():
    assert list(iter_decrypted_chunks(io.BytesIO(b""), KEY)) == []
    assert list(iter_decrypted_chunks(io.BytesIO(b""), KEY, 256)) == []


def test_iter_chunks_short_reads_keep_phase():
    plain = bytes((i * 53 + 5) & 0xFF for i in range(1000))
    stream = _ShortReadStream(plain, max_read=13)
    chunks = list(iter_decrypted_chunks(stream, KEY, chunk_size=256))
    assert [len(c) for c in chunks] == [256, 256, 256, 232]
    assert b"".join(chunks) == xor_audio(KEY, plain)


def test_iter_chunks_large_block_default_chunk():
    plain = bytes((i * 17 + 3) & 0xFF for i in range((1 << 20) + 4321))
    stream = io.BytesIO(plain)
    chunks = list(iter_decrypted_chunks(stream, KEY))
    assert [len(c) for c in chunks] == [1 << 20, 4321]
    assert b"".join(chunks) == xor_audio(KEY, plain)


def test_iter_chunks_without_numpy(monkeypatch):
    monkeypatch.setitem(sys.modules, "numpy", None)
    plain = bytes((i * 41 + 9) & 0xFF for i in range(256 * 4 + 19))
    stream = io.BytesIO(plain)
    chunks = list(iter_decrypted_chunks(stream, KEY, chunk_size=256))
    assert b"".join(chunks) == _naive_xor(KEY, plain)


# ---------------------------------------------------------------------------
# 旧 parse_ncm 行为兼容
# ---------------------------------------------------------------------------

def test_parse_ncm_truncated_header_still_raises_not_ncm_error():
    data = build_ncm(MP3_AUDIO, META, cover=b"C" * 50, rc4_key=KEY)
    header_end = len(build_ncm(b"", META, cover=b"C" * 50, rc4_key=KEY))
    with pytest.raises(NotNcmError):
        parse_ncm(data[:header_end - 1])
    with pytest.raises(NotNcmError):
        parse_ncm(data[:10])
    with pytest.raises(NotNcmError):
        parse_ncm(b"")
    with pytest.raises(NotNcmError):
        parse_ncm(b"not an ncm file at all")


def test_parse_ncm_skip_audio_and_legacy_fields():
    data = build_ncm(MP3_AUDIO, META, cover=b"IMG", rc4_key=KEY)
    res = parse_ncm(data, decode_audio=False)
    assert res.audio == b""
    assert res.metadata == META
    assert res.cover == b"IMG"
    assert res.rc4_key == KEY
