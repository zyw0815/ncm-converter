# tests/test_android_bridge.py
"""ncm_bridge 契约测试：preview 条件（ok/need_more/error/封面）与 convert
（ok/partial/skipped/failed、三种冲突、baseRelDir、sidecar/embed、passthrough）。"""
import importlib.util
import json
import os
import struct
from pathlib import Path

import pytest
from mutagen.id3 import ID3

from core.ncm import MAGIC, NcmNeedMoreData, parse_ncm_header
from tests.conftest import build_ncm

_BRIDGE_PATH = (
    Path(__file__).resolve().parents[1]
    / "android" / "backend" / "src" / "main" / "python" / "ncm_bridge.py"
)


def _load_bridge():
    spec = importlib.util.spec_from_file_location("ncm_bridge", _BRIDGE_PATH)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


bridge = _load_bridge()

MP3_HEAD = b"\xff\xfb\x90\x00"
META = {"musicName": "Song", "artist": [["Singer", 1]], "album": "Album", "format": "mp3"}
AUDIO = MP3_HEAD + bytes((i * 7 + 3) & 0xFF for i in range(256))
RESPONSE_KEYS = {
    "status", "reason", "title", "artist", "album", "fmt",
    "special", "passthrough", "outputPath", "outputRelPath",
    "sidecarPath", "sidecarRelPath",
}


def _write_ncm(path, audio=None, meta=None, cover=b""):
    data = build_ncm(AUDIO if audio is None else audio,
                     META if meta is None else meta, cover=cover)
    path.write_bytes(data)
    return path


def _request(source, out_dir, **overrides):
    req = {
        "sourcePath": str(source),
        "outDir": str(out_dir),
        "template": "{歌手} - {标题}",
        "conflict": "rename",
        "baseRelDir": "",
        "existingNames": [],
        "embedLyrics": False,
        "lyricsMode": "embed",
    }
    req.update(overrides)
    return req


def _run(request):
    raw = bridge.convert(json.dumps(request, ensure_ascii=False))
    assert isinstance(raw, str)
    return json.loads(raw)


def _files_under(path):
    if not path.exists():
        return []
    return [p for p in path.rglob("*") if p.is_file()]


def _ncm_with_lyrics(tmp_path, name="song.ncm"):
    src = _write_ncm(tmp_path / name)
    (tmp_path / (Path(name).stem + ".lrc")).write_text("[00:01.00]local", encoding="utf-8")
    return src


def _assert_sidecar_paths_consistent(res, out, expected_rel):
    """sidecar 与音频同目录同 stem，且本地/相对路径/文件均一致。"""
    assert res["outputRelPath"] == expected_rel
    assert res["sidecarRelPath"] is not None
    assert os.path.splitext(res["outputRelPath"])[0] + ".lrc" == res["sidecarRelPath"]
    assert os.path.splitext(res["outputPath"])[0] + ".lrc" == res["sidecarPath"]
    assert res["outputPath"] == str(out.joinpath(*res["outputRelPath"].split("/")))
    assert res["sidecarPath"] == str(out.joinpath(*res["sidecarRelPath"].split("/")))
    assert os.path.isfile(res["outputPath"])
    assert os.path.isfile(res["sidecarPath"])


# ---------------------------------------------------------------------------
# preview_ncm
# ---------------------------------------------------------------------------

def test_preview_ok_with_cover(tmp_path):
    meta = {"musicName": "夜曲", "artist": [["周杰伦", 1], ["方文山", 2]],
            "album": "十一月的萧邦", "format": "flac"}
    cover = b"\xff\xd8\xff\xe0" + b"COVER" * 10
    src = tmp_path / "song.ncm"
    src.write_bytes(build_ncm(b"fLaC" + b"\x00" * 128, meta, cover=cover))
    cover_out = tmp_path / "cache" / "nested" / "cover.bin"

    payload = json.loads(bridge.preview_ncm(str(src), str(cover_out)))

    assert payload == {
        "status": "ok",
        "title": "夜曲",
        "artists": ["周杰伦", "方文山"],
        "album": "十一月的萧邦",
        "format": "flac",
        "coverPath": str(cover_out),
    }
    assert cover_out.read_bytes() == cover


def test_preview_no_cover_and_missing_format(tmp_path):
    meta = {"musicName": "T", "artist": [["A", 1]], "album": "AL"}
    src = tmp_path / "song.ncm"
    src.write_bytes(build_ncm(AUDIO, meta, cover=b""))
    cover_out = tmp_path / "cover.bin"

    payload = json.loads(bridge.preview_ncm(str(src), str(cover_out)))

    assert payload["status"] == "ok"
    assert payload["format"] == "?"
    assert payload["coverPath"] == ""
    assert payload["title"] == "T"
    assert payload["artists"] == ["A"]
    assert payload["album"] == "AL"
    assert not cover_out.exists()


def test_preview_prefix_need_more_matches_core_required(tmp_path):
    meta = {"musicName": "Song", "artist": [["Singer", 1]], "album": "Album", "format": "flac"}
    cover = b"\xff\xd8" + b"C" * 300
    header_end = len(build_ncm(b"", meta, cover=cover))
    full = build_ncm(AUDIO, meta, cover=cover)

    for cut in (0, 4, 7, 8, 11, 13, 20, header_end - 200, header_end - 1):
        prefix = tmp_path / f"prefix_{cut}.ncm"
        prefix.write_bytes(full[:cut])
        cover_out = tmp_path / f"cover_{cut}.bin"
        payload = json.loads(bridge.preview_ncm(str(prefix), str(cover_out)))

        assert payload["status"] == "need_more"
        # 与 core 的精确 required 保持一致
        with pytest.raises(NcmNeedMoreData) as ei:
            parse_ncm_header(full[:cut])
        assert payload["required"] == ei.value.required
        assert payload["required"] > cut
        assert payload["required"] <= header_end
        assert not cover_out.exists()  # 不完整头部不写封面

    # 恰好包含完整 header（没有音频字节）即可预览成功
    header_only = tmp_path / "header_only.ncm"
    header_only.write_bytes(full[:header_end])
    cover_out = tmp_path / "cover_header.bin"
    payload = json.loads(bridge.preview_ncm(str(header_only), str(cover_out)))
    assert payload["status"] == "ok"
    assert payload["format"] == "flac"
    assert cover_out.read_bytes() == cover


def test_preview_errors_do_not_raise(tmp_path):
    non_ncm = tmp_path / "not.ncm"
    non_ncm.write_bytes(b"not an ncm file at all, definitely not")
    for path in (non_ncm, tmp_path / "missing.ncm", tmp_path):
        payload = json.loads(bridge.preview_ncm(str(path), str(tmp_path / "cover.bin")))
        assert payload["status"] == "error"
        assert payload["reason"]
        assert "required" not in payload

    # 非 dict 的 metadata：应转成 error 而不是抛出异常
    bad_meta = tmp_path / "badmeta.ncm"
    bad_meta.write_bytes(build_ncm(AUDIO, ["not", "a", "dict"]))
    payload = json.loads(bridge.preview_ncm(str(bad_meta), str(tmp_path / "cover.bin")))
    assert payload["status"] == "error"
    assert payload["reason"]

    # 恶意长度：应报错而不是返回 need_more 让调用方读取巨大前缀
    full = build_ncm(AUDIO, META, cover=b"C" * 32)
    key_end = 14 + struct.unpack_from("<I", full, 10)[0]
    meta_len = struct.unpack_from("<I", full, key_end)[0]
    meta_end = key_end + 4 + meta_len
    img_len_off = meta_end + 9
    for offset in (10, img_len_off):
        bad = bytearray(full)
        struct.pack_into("<I", bad, offset, 0xFFFFFFFF)
        bad_path = tmp_path / f"bad_{offset}.ncm"
        bad_path.write_bytes(bytes(bad))
        payload = json.loads(bridge.preview_ncm(str(bad_path), str(tmp_path / "cover.bin")))
        assert payload["status"] == "error"
        assert payload["reason"]


def test_preview_does_not_read_or_decrypt_audio(tmp_path, monkeypatch):
    meta = {"musicName": "Song", "artist": [["Singer", 1]], "album": "Album", "format": "mp3"}
    src = _write_ncm(tmp_path / "song.ncm", audio=AUDIO, meta=meta, cover=b"IMG")
    # 若预览调用了解密路径会立即失败
    import core.ncm as ncm

    def boom(*args, **kwargs):
        raise AssertionError("preview must not decrypt audio")

    monkeypatch.setattr(ncm, "xor_audio", boom)
    payload = json.loads(bridge.preview_ncm(str(src), str(tmp_path / "cover.bin")))
    assert payload["status"] == "ok"
    assert payload["coverPath"] == str(tmp_path / "cover.bin")

    # 稀疏大文件（header + 8 MiB 零音频）：预览仍然成功且不需要读取音频
    big = tmp_path / "big.ncm"
    header = build_ncm(b"", meta, cover=b"")
    with open(big, "wb") as f:
        f.write(header)
        f.truncate(len(header) + 8 * 1024 * 1024)
    payload = json.loads(bridge.preview_ncm(str(big), str(tmp_path / "cover_big.bin")))
    assert payload["status"] == "ok"
    assert payload["coverPath"] == ""


# ---------------------------------------------------------------------------
# convert：正常转换
# ---------------------------------------------------------------------------

def test_convert_ok_ncm_mp3_with_base_rel_dir(tmp_path):
    meta = {"musicName": "Song", "artist": [["Singer", 1], ["Second", 2]],
            "album": "Album", "format": "mp3"}
    src = _write_ncm(tmp_path / "song.ncm", meta=meta)
    out = tmp_path / "out"

    res = _run(_request(src, out, baseRelDir="Album/Disc"))

    assert set(res) == RESPONSE_KEYS
    assert res["status"] == "ok"
    assert res["reason"] == ""
    assert res["title"] == "Song"
    assert res["artist"] == "Singer, Second"
    assert res["album"] == "Album"
    assert res["fmt"] == "mp3"
    assert res["special"] is False
    assert res["passthrough"] is False
    expected = out / "Album" / "Disc" / "Singer, Second - Song.mp3"
    assert res["outputPath"] == str(expected)
    assert res["outputRelPath"] == "Album/Disc/Singer, Second - Song.mp3"
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    assert expected.is_file()

    id3 = ID3(str(expected))
    assert id3["TIT2"].text[0] == "Song"
    assert id3["TPE1"].text[0] == "Singer/Second"
    assert id3["TALB"].text[0] == "Album"


def test_convert_template_nested_and_base_rel_dir_normalized(tmp_path):
    src = _write_ncm(tmp_path / "song.ncm")
    out = tmp_path / "out"
    res = _run(_request(src, out, template="{专辑}/{标题}", baseRelDir="\\Album/Disc/"))
    assert res["status"] == "ok"
    assert res["outputRelPath"] == "Album/Disc/Album/Song.mp3"
    assert res["outputPath"] == str(out / "Album" / "Disc" / "Album" / "Song.mp3")
    assert (out / "Album" / "Disc" / "Album" / "Song.mp3").is_file()


def test_convert_large_special_ncm_streams_correctly(tmp_path):
    meta = {"musicName": "Atmos", "artist": [], "album": "", "format": ""}
    audio = b"\x00\x00\x00\x20ftypM4A " + bytes(
        (i * 13 + 5) & 0xFF for i in range((1 << 20) + 4321))
    src = _write_ncm(tmp_path / "big.ncm", audio=audio, meta=meta)
    out = tmp_path / "out"

    res = _run(_request(src, out, template="{标题}", baseRelDir="Big"))

    assert res["status"] == "ok"
    assert res["fmt"] == "m4a"
    assert res["special"] is True
    assert res["outputRelPath"] == "Big/Atmos.m4a"
    # special 不做标签重写，输出应与 XOR 解密后的原始音频逐字节一致（跨 chunk）
    assert (out / "Big" / "Atmos.m4a").read_bytes() == audio


def test_convert_special_format_reported(tmp_path):
    meta = {"musicName": "Atmos", "artist": [], "album": "", "format": ""}
    audio = b"\x00\x00\x00\x20ftypM4A " + b"\x00" * 64
    src = _write_ncm(tmp_path / "s.ncm", audio=audio, meta=meta)
    out = tmp_path / "out"
    res = _run(_request(src, out, template="{标题}"))
    assert res["status"] == "ok"
    assert res["fmt"] == "m4a"
    assert res["special"] is True
    assert res["passthrough"] is False
    assert res["outputRelPath"] == "Atmos.m4a"
    assert "特殊格式" in res["reason"]
    assert (out / "Atmos.m4a").read_bytes() == audio


def test_convert_partial_when_tag_write_fails(tmp_path):
    # 假 FLAC 数据：音频导出成功但 mutagen 写标签失败 → partial，输出仍保留
    meta = {"musicName": "Fake", "artist": [["A", 1]], "album": "AL", "format": "flac"}
    audio = b"fLaC" + b"\x00" * 128
    src = _write_ncm(tmp_path / "fake.ncm", audio=audio, meta=meta)
    out = tmp_path / "out"

    res = _run(_request(src, out, template="{标题}"))

    assert res["status"] == "partial"
    assert "标签写入失败" in res["reason"]
    assert res["fmt"] == "flac"
    assert res["outputRelPath"] == "Fake.flac"
    assert res["outputPath"] == str(out / "Fake.flac")
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    assert (out / "Fake.flac").read_bytes() == audio


def test_convert_passthrough_mp3(tmp_path):
    src = tmp_path / "song.mp3"
    src.write_bytes(MP3_HEAD + b"\x00" * 300)
    out = tmp_path / "out"

    res = _run(_request(src, out, baseRelDir="Inbox"))

    assert res["status"] == "ok"
    assert res["passthrough"] is True
    assert res["fmt"] == "mp3"
    assert "未转换" in res["reason"]
    assert res["outputRelPath"] == "Inbox/song.mp3"
    assert res["outputPath"] == str(out / "Inbox" / "song.mp3")
    assert (out / "Inbox" / "song.mp3").is_file()
    assert res["title"] == "" and res["artist"] == "" and res["album"] == ""

    renamed = _run(_request(src, out, baseRelDir="Inbox",
                            existingNames=["Inbox/song.mp3"]))
    assert renamed["status"] == "ok"
    assert renamed["passthrough"] is True
    assert renamed["outputRelPath"] == "Inbox/song (1).mp3"
    assert (out / "Inbox" / "song (1).mp3").is_file()


# ---------------------------------------------------------------------------
# convert：三种冲突策略
# ---------------------------------------------------------------------------

def test_convert_conflict_skip(tmp_path):
    src = _write_ncm(tmp_path / "song.ncm")
    out = tmp_path / "out"
    rel = "Album/Disc/Singer - Song.mp3"

    res = _run(_request(src, out, conflict="skip", baseRelDir="Album/Disc",
                        existingNames=[rel]))

    assert set(res) == RESPONSE_KEYS
    assert res["status"] == "skipped"
    assert res["reason"] == "目标已存在，按设置跳过"
    assert res["outputPath"] == ""
    assert res["outputRelPath"] == ""
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    assert _files_under(out) == []
    assert not out.exists()


def test_convert_conflict_overwrite(tmp_path):
    src = _write_ncm(tmp_path / "song.ncm")
    out = tmp_path / "out"
    rel = "Singer - Song.mp3"
    target = out / rel
    target.parent.mkdir(parents=True)
    target.write_bytes(b"old-content")

    res = _run(_request(src, out, conflict="overwrite", existingNames=[rel]))

    assert res["status"] == "ok"
    assert res["outputRelPath"] == rel
    assert res["outputPath"] == str(target)
    assert target.read_bytes() != b"old-content"
    assert ID3(str(target))["TIT2"].text[0] == "Song"


def test_convert_conflict_rename(tmp_path):
    src = _write_ncm(tmp_path / "song.ncm")
    out = tmp_path / "out"
    existing = ["Singer - Song.mp3", "Singer - Song (1).mp3"]

    res = _run(_request(src, out, conflict="rename", existingNames=existing))

    assert res["status"] == "ok"
    assert res["outputRelPath"] == "Singer - Song (2).mp3"
    assert res["outputPath"] == str(out / "Singer - Song (2).mp3")
    assert (out / "Singer - Song (2).mp3").is_file()
    assert not (out / "Singer - Song.mp3").exists()
    assert not (out / "Singer - Song (1).mp3").exists()


def test_convert_tolerates_uppercase_conflict_and_defaults(tmp_path):
    src = _write_ncm(tmp_path / "song.ncm")
    out = tmp_path / "out"
    req = {
        "sourcePath": str(src),
        "outDir": str(out),
        "template": "{歌手} - {标题}",
        "conflict": "RENAME",
    }
    res = _run(req)
    assert res["status"] == "ok"
    assert res["outputRelPath"] == "Singer - Song.mp3"
    assert (out / "Singer - Song.mp3").is_file()


# ---------------------------------------------------------------------------
# convert：歌词 sidecar / embed
# ---------------------------------------------------------------------------

def test_convert_sidecar_lyrics_paths(tmp_path):
    src = _write_ncm(tmp_path / "song.ncm")
    (tmp_path / "song.lrc").write_text("[00:01.00]local", encoding="utf-8")
    out = tmp_path / "out"

    res = _run(_request(src, out, baseRelDir="Album/Disc", embedLyrics=True,
                        lyricsMode="sidecar"))

    assert res["status"] == "ok"
    assert res["outputRelPath"] == "Album/Disc/Singer - Song.mp3"
    assert res["outputPath"] == str(out / "Album" / "Disc" / "Singer - Song.mp3")
    assert res["sidecarPath"] == str(out / "Album" / "Disc" / "Singer - Song.lrc")
    assert res["sidecarRelPath"] == "Album/Disc/Singer - Song.lrc"
    assert (out / "Album" / "Disc" / "Singer - Song.lrc").read_text(encoding="utf-8") == "[00:01.00]local"
    assert "已生成歌词文件" in res["reason"]
    # sidecar 模式不写内嵌歌词
    assert not ID3(res["outputPath"]).getall("USLT")


def test_convert_embed_lyrics(tmp_path):
    src = _write_ncm(tmp_path / "song.ncm")
    (tmp_path / "song.lrc").write_text("[00:01.00]local", encoding="utf-8")
    out = tmp_path / "out"

    res = _run(_request(src, out, baseRelDir="Album", embedLyrics=True,
                        lyricsMode="embed"))

    assert res["status"] == "ok"
    assert res["outputRelPath"] == "Album/Singer - Song.mp3"
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    assert "已嵌入歌词" in res["reason"]
    assert ID3(res["outputPath"]).getall("USLT")[0].text == "[00:01.00]local"
    assert _files_under(out) == [out / "Album" / "Singer - Song.mp3"]


def test_convert_sidecar_without_lyrics_reports_null_sidecar(tmp_path):
    src = _write_ncm(tmp_path / "song.ncm")
    out = tmp_path / "out"

    res = _run(_request(src, out, embedLyrics=True, lyricsMode="sidecar"))

    assert res["status"] == "ok"
    assert "未找到歌词" in res["reason"]
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    assert _files_under(out) == [out / "Singer - Song.mp3"]


def test_convert_sidecar_conflict_does_not_report_stale_lrc(tmp_path):
    # 冲突 rename 时 sidecar 必须跟随新输出名，而不是旧文件的同名 .lrc
    src = _write_ncm(tmp_path / "song.ncm")
    (tmp_path / "song.lrc").write_text("[00:01.00]local", encoding="utf-8")
    out = tmp_path / "out"
    out.mkdir()
    (out / "Singer - Song.lrc").write_text("stale", encoding="utf-8")

    res = _run(_request(src, out, conflict="rename",
                        existingNames=["Singer - Song.mp3"],
                        embedLyrics=True, lyricsMode="sidecar"))

    assert res["status"] == "ok"
    assert res["outputRelPath"] == "Singer - Song (1).mp3"
    assert res["sidecarRelPath"] == "Singer - Song (1).lrc"
    assert (out / "Singer - Song (1).lrc").read_text(encoding="utf-8") == "[00:01.00]local"
    assert (out / "Singer - Song.lrc").read_text(encoding="utf-8") == "stale"


# ---------------------------------------------------------------------------
# convert：sidecar 冲突（embedLyrics=true + lyricsMode=sidecar）
# ---------------------------------------------------------------------------

def test_sidecar_rename_only_lrc_conflict_nested(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    out = tmp_path / "out"

    res = _run(_request(src, out, conflict="rename", baseRelDir="Album/Disc",
                        existingNames=["Album/Disc/Singer - Song.lrc"],
                        embedLyrics=True, lyricsMode="sidecar"))

    assert res["status"] == "ok"
    _assert_sidecar_paths_consistent(res, out, "Album/Disc/Singer - Song (1).mp3")
    assert res["sidecarRelPath"] == "Album/Disc/Singer - Song (1).lrc"
    assert (out / "Album" / "Disc" / "Singer - Song (1).lrc").read_text(encoding="utf-8") == "[00:01.00]local"
    assert not (out / "Album" / "Disc" / "Singer - Song.mp3").exists()
    assert not (out / "Album" / "Disc" / "Singer - Song.lrc").exists()
    # 重命名后的音频仍是本次生成的带标签文件
    assert ID3(res["outputPath"])["TIT2"].text[0] == "Song"
    assert len(_files_under(out)) == 2


def test_sidecar_rename_audio_also_conflicts(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    cases = [
        ["Singer - Song.mp3", "Singer - Song.lrc"],
        ["Singer - Song.mp3"],
    ]
    for idx, existing in enumerate(cases):
        out = tmp_path / f"out{idx}"
        res = _run(_request(src, out, conflict="rename", existingNames=existing,
                            embedLyrics=True, lyricsMode="sidecar"))
        assert res["status"] == "ok", existing
        _assert_sidecar_paths_consistent(res, out, "Singer - Song (1).mp3")
        assert res["sidecarRelPath"] == "Singer - Song (1).lrc"
        assert not (out / "Singer - Song.mp3").exists()
        assert not (out / "Singer - Song.lrc").exists()
        assert len(_files_under(out)) == 2


def test_sidecar_rename_shifts_when_audio_candidate_lrc_taken(tmp_path):
    # 核心只按音频会选 (1).mp3，但 (1).lrc 已被占用：应改选 (2) 并把本地音频/.lrc 一起改名
    src = _ncm_with_lyrics(tmp_path)
    out = tmp_path / "out"
    existing = ["Singer - Song.mp3", "Singer - Song (1).lrc"]

    res = _run(_request(src, out, conflict="rename", existingNames=existing,
                        embedLyrics=True, lyricsMode="sidecar"))

    assert res["status"] == "ok"
    _assert_sidecar_paths_consistent(res, out, "Singer - Song (2).mp3")
    assert res["sidecarRelPath"] == "Singer - Song (2).lrc"
    for name in ("Singer - Song.mp3", "Singer - Song.lrc",
                 "Singer - Song (1).mp3", "Singer - Song (1).lrc"):
        assert not (out / name).exists(), name
    assert len(_files_under(out)) == 2


def test_sidecar_rename_multi_suffix(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    cases = [
        # 音频与 lrc 都冲突到 (1)：核心已选 (2)
        (["Singer - Song.mp3", "Singer - Song.lrc",
          "Singer - Song (1).mp3", "Singer - Song (1).lrc"], 2),
        # 仅 lrc 占用 0 与 1：核心选 0，bridge 需跳到 (2)
        (["Singer - Song.lrc", "Singer - Song (1).lrc"], 2),
        # 音频占用 0/2，lrc 占用 1/2：核心选 (1)，bridge 需跳到 (3)
        (["Singer - Song.mp3", "Singer - Song (1).lrc",
          "Singer - Song (2).mp3", "Singer - Song (2).lrc"], 3),
    ]
    for idx, (existing, suffix) in enumerate(cases):
        out = tmp_path / f"out{idx}"
        expected_rel = f"Singer - Song ({suffix}).mp3"
        res = _run(_request(src, out, conflict="rename", existingNames=existing,
                            embedLyrics=True, lyricsMode="sidecar"))
        assert res["status"] == "ok", existing
        _assert_sidecar_paths_consistent(res, out, expected_rel)
        assert res["sidecarRelPath"] == f"Singer - Song ({suffix}).lrc"
        for n in range(0, suffix):
            stem = "Singer - Song" if n == 0 else f"Singer - Song ({n})"
            assert not (out / f"{stem}.mp3").exists(), (existing, stem)
            assert not (out / f"{stem}.lrc").exists(), (existing, stem)
        assert len(_files_under(out)) == 2


def test_sidecar_skip_lrc_conflict_cleans_generated_outputs(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    out = tmp_path / "out"

    res = _run(_request(src, out, conflict="skip", baseRelDir="Album/Disc",
                        existingNames=["Album/Disc/Singer - Song.lrc"],
                        embedLyrics=True, lyricsMode="sidecar"))

    assert set(res) == RESPONSE_KEYS
    assert res["status"] == "skipped"
    assert res["reason"] == "目标已存在，按设置跳过"
    assert res["outputPath"] == ""
    assert res["outputRelPath"] == ""
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    # 本次生成的本地音频/.lrc 已删除，连空目录也清理
    assert _files_under(out) == []
    assert not out.exists()


def test_sidecar_skip_lrc_conflict_keeps_preexisting_out_dir(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    out = tmp_path / "out"
    out.mkdir()

    res = _run(_request(src, out, conflict="skip",
                        existingNames=["Singer - Song.lrc"],
                        embedLyrics=True, lyricsMode="sidecar"))

    assert res["status"] == "skipped"
    assert res["outputPath"] == ""
    assert res["outputRelPath"] == ""
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    assert _files_under(out) == []
    assert out.exists()  # 预先存在的 outDir 不删除


def test_sidecar_skip_audio_conflict_still_skipped(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    for idx, existing in enumerate([
        ["Singer - Song.mp3"],
        ["Singer - Song.mp3", "Singer - Song.lrc"],
    ]):
        out = tmp_path / f"out{idx}"
        res = _run(_request(src, out, conflict="skip", existingNames=existing,
                            embedLyrics=True, lyricsMode="sidecar"))
        assert res["status"] == "skipped"
        assert res["reason"] == "目标已存在，按设置跳过"
        assert res["outputPath"] == ""
        assert res["outputRelPath"] == ""
        assert res["sidecarPath"] is None
        assert res["sidecarRelPath"] is None
        assert _files_under(out) == []
        assert not out.exists()


def test_sidecar_skip_unrelated_lrc_does_not_skip(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    out = tmp_path / "out"
    res = _run(_request(src, out, conflict="skip", existingNames=["Other.lrc"],
                        embedLyrics=True, lyricsMode="sidecar"))
    assert res["status"] == "ok"
    _assert_sidecar_paths_consistent(res, out, "Singer - Song.mp3")
    assert res["sidecarRelPath"] == "Singer - Song.lrc"


def test_sidecar_overwrite_lrc_conflict_allows_overwrite(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    out = tmp_path / "out"
    out.mkdir()
    (out / "Singer - Song.lrc").write_text("old", encoding="utf-8")

    res = _run(_request(src, out, conflict="overwrite",
                        existingNames=["Singer - Song.mp3", "Singer - Song.lrc"],
                        embedLyrics=True, lyricsMode="sidecar"))

    assert res["status"] == "ok"
    _assert_sidecar_paths_consistent(res, out, "Singer - Song.mp3")
    assert res["sidecarRelPath"] == "Singer - Song.lrc"
    assert (out / "Singer - Song.lrc").read_text(encoding="utf-8") == "[00:01.00]local"
    assert len(_files_under(out)) == 2


def test_sidecar_conflict_ignored_in_embed_mode(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    for conflict in ("rename", "skip"):
        out = tmp_path / f"embed_{conflict}"
        res = _run(_request(src, out, conflict=conflict,
                            existingNames=["Singer - Song.lrc"],
                            embedLyrics=True, lyricsMode="embed"))
        assert res["status"] == "ok"
        assert res["outputRelPath"] == "Singer - Song.mp3"
        assert res["sidecarPath"] is None
        assert res["sidecarRelPath"] is None
        assert not (out / "Singer - Song.lrc").exists()
        assert ID3(res["outputPath"]).getall("USLT")[0].text == "[00:01.00]local"


def test_sidecar_mode_without_generated_sidecar_keeps_audio_decision(tmp_path):
    # 无歌词 → 不产出 sidecar；已有同名 .lrc 不应影响音频命名或导致 skip
    src = _write_ncm(tmp_path / "song.ncm")
    for conflict in ("rename", "skip"):
        out = tmp_path / f"no_lrc_{conflict}"
        res = _run(_request(src, out, conflict=conflict,
                            existingNames=["Singer - Song.lrc"],
                            embedLyrics=True, lyricsMode="sidecar"))
        assert res["status"] == "ok"
        assert res["outputRelPath"] == "Singer - Song.mp3"
        assert res["sidecarPath"] is None
        assert res["sidecarRelPath"] is None
        assert (out / "Singer - Song.mp3").is_file()
        assert not (out / "Singer - Song.lrc").exists()


def test_sidecar_conflict_with_nested_template(tmp_path):
    src = _ncm_with_lyrics(tmp_path)
    out = tmp_path / "out"
    res = _run(_request(src, out, template="{专辑}/{标题}", conflict="rename",
                        baseRelDir="Album",
                        existingNames=["Album/Album/Song.lrc"],
                        embedLyrics=True, lyricsMode="sidecar"))
    assert res["status"] == "ok"
    _assert_sidecar_paths_consistent(res, out, "Album/Album/Song (1).mp3")
    assert res["sidecarRelPath"] == "Album/Album/Song (1).lrc"


def test_sidecar_rename_with_title_that_looks_like_suffix(tmp_path):
    # 标题本身以 " (1)" 结尾时，base 名必须来自模板渲染而不是剥后缀猜出来的
    meta = {"musicName": "Song (1)", "artist": [["Singer", 1]], "album": "Album", "format": "mp3"}
    src = _write_ncm(tmp_path / "song.ncm", meta=meta)
    (tmp_path / "song.lrc").write_text("[00:01.00]local", encoding="utf-8")
    out = tmp_path / "out"

    res = _run(_request(src, out, conflict="rename",
                        existingNames=["Singer - Song (1).lrc"],
                        embedLyrics=True, lyricsMode="sidecar"))

    assert res["status"] == "ok"
    _assert_sidecar_paths_consistent(res, out, "Singer - Song (1) (1).mp3")
    assert res["sidecarRelPath"] == "Singer - Song (1) (1).lrc"
    assert not (out / "Singer - Song (1).mp3").exists()
    assert not (out / "Singer - Song (1).lrc").exists()

    out2 = tmp_path / "out2"
    res2 = _run(_request(src, out2, conflict="rename",
                         existingNames=["Singer - Song (1).mp3", "Singer - Song (1).lrc"],
                         embedLyrics=True, lyricsMode="sidecar"))
    assert res2["status"] == "ok"
    _assert_sidecar_paths_consistent(res2, out2, "Singer - Song (1) (1).mp3")


def test_sidecar_rename_passthrough_mp3_only_lrc_conflict(tmp_path):
    src = tmp_path / "song.mp3"
    src.write_bytes(MP3_HEAD + b"\x00" * 300)
    (tmp_path / "song.lrc").write_text("[00:01.00]local", encoding="utf-8")
    out = tmp_path / "out"

    res = _run(_request(src, out, conflict="rename", existingNames=["song.lrc"],
                        embedLyrics=True, lyricsMode="sidecar"))

    assert res["status"] == "ok"
    assert res["passthrough"] is True
    _assert_sidecar_paths_consistent(res, out, "song (1).mp3")
    assert res["sidecarRelPath"] == "song (1).lrc"
    assert not (out / "song.mp3").exists()
    assert not (out / "song.lrc").exists()
    assert len(_files_under(out)) == 2


# ---------------------------------------------------------------------------
# convert：跳过 / 失败 / 非法请求，一律 JSON
# ---------------------------------------------------------------------------

def test_convert_non_ncm_skipped(tmp_path):
    src = tmp_path / "bad.ncm"
    src.write_bytes(b"not an ncm file at all")
    out = tmp_path / "out"

    res = _run(_request(src, out))

    assert set(res) == RESPONSE_KEYS
    assert res["status"] == "skipped"
    assert "NCM" in res["reason"]
    assert res["outputPath"] == ""
    assert res["outputRelPath"] == ""
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    assert _files_under(out) == []


def test_convert_corrupt_ncm_failed_with_empty_output_fields(tmp_path):
    bad = MAGIC + b"\x00\x00" + struct.pack("<I", 15) + b"x" * 15
    src = tmp_path / "corrupt.ncm"
    src.write_bytes(bad)
    out = tmp_path / "out"

    res = _run(_request(src, out))

    assert set(res) == RESPONSE_KEYS
    assert res["status"] == "failed"
    assert "损坏" in res["reason"]
    assert res["outputPath"] == ""
    assert res["outputRelPath"] == ""
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    assert _files_under(out) == []


def test_convert_non_dict_metadata_failed(tmp_path):
    src = tmp_path / "badmeta.ncm"
    src.write_bytes(build_ncm(AUDIO, ["not", "a", "dict"]))
    out = tmp_path / "out"
    res = _run(_request(src, out))
    assert res["status"] == "failed"
    assert "metadata" in res["reason"]
    assert res["outputPath"] == ""
    assert res["outputRelPath"] == ""
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None
    assert _files_under(out) == []


def test_convert_missing_source_failed(tmp_path):
    out = tmp_path / "out"
    res = _run(_request(tmp_path / "missing.ncm", out))
    assert res["status"] == "failed"
    assert "无法读取" in res["reason"]
    assert res["outputPath"] == ""
    assert res["outputRelPath"] == ""
    assert res["sidecarPath"] is None
    assert res["sidecarRelPath"] is None


def test_convert_invalid_requests_return_failed_json(tmp_path):
    out = tmp_path / "out"
    bad_requests = [
        "{not json",
        "[]",
        "null",
        "123",
        json.dumps({"outDir": str(out)}),
        json.dumps({"sourcePath": "x.ncm"}),
        json.dumps({"sourcePath": "x.ncm", "outDir": str(out), "existingNames": [1]}),
        json.dumps({"sourcePath": "x.ncm", "outDir": str(out), "embedLyrics": "yes"}),
        json.dumps({"sourcePath": "x.ncm", "outDir": str(out), "baseRelDir": 5}),
    ]
    for raw in bad_requests:
        payload = json.loads(bridge.convert(raw))
        assert set(payload) == RESPONSE_KEYS, raw
        assert payload["status"] == "failed", raw
        assert payload["reason"], raw
        assert payload["title"] == ""
        assert payload["artist"] == ""
        assert payload["album"] == ""
        assert payload["fmt"] == ""
        assert payload["special"] is False
        assert payload["passthrough"] is False
        assert payload["outputPath"] == ""
        assert payload["outputRelPath"] == ""
        assert payload["sidecarPath"] is None
        assert payload["sidecarRelPath"] is None


def test_convert_bridge_never_raises_on_unexpected_error(tmp_path, monkeypatch):
    src = _write_ncm(tmp_path / "song.ncm")
    out = tmp_path / "out"

    def boom(*args, **kwargs):
        raise RuntimeError("unexpected boom")

    monkeypatch.setattr(bridge, "convert_file", boom)
    raw = bridge.convert(json.dumps(_request(src, out), ensure_ascii=False))
    payload = json.loads(raw)
    assert payload["status"] == "failed"
    assert "unexpected boom" in payload["reason"]
    assert payload["outputPath"] == ""
    assert payload["outputRelPath"] == ""
    assert payload["sidecarPath"] is None
    assert payload["sidecarRelPath"] is None
