# tests/test_android_converter.py
"""Android SAF 所需的纯函数冲突决策与 converter 扩展：
existing_names 三策略、base_rel_dir、流式大文件、sidecar/embed、失败清理。"""
import os
import struct

import pytest
from mutagen.id3 import ID3

import core.ncm as ncm
from core.converter import ConvertResult, convert_file
from core.naming import conflict_suffix_name, normalize_relative_dir, resolve_conflict_name
from tests.conftest import build_ncm

MP3_HEAD = b"\xff\xfb\x90\x00"
META = {"musicName": "Song", "artist": [["Singer", 1]], "album": "Album", "format": "mp3"}
AUDIO = MP3_HEAD + bytes((i * 7 + 3) & 0xFF for i in range(128))


def _write_ncm(tmp_path, audio=None, meta=None, cover=b"", name="s.ncm"):
    data = build_ncm(AUDIO if audio is None else audio,
                     META if meta is None else meta, cover=cover)
    path = tmp_path / name
    path.write_bytes(data)
    return path


def _files_under(path):
    if not path.exists():
        return []
    return [p for p in path.rglob("*") if p.is_file()]


# ---------------------------------------------------------------------------
# resolve_conflict_name：纯函数、不访问文件系统
# ---------------------------------------------------------------------------

def test_resolve_conflict_name_is_pure_and_ignores_filesystem(tmp_path):
    # 磁盘上存在同名文件，但 existing_names 为空：纯函数应该认为没有冲突
    (tmp_path / "song.flac").write_bytes(b"x")
    assert resolve_conflict_name("song.flac", "skip", set()) == "song.flac"
    assert resolve_conflict_name("song.flac", "rename", set()) == "song.flac"
    assert resolve_conflict_name("Other/song.flac", "rename", {"song.flac"}) == "Other/song.flac"


def test_resolve_conflict_name_policies():
    existing = {"Album/Disc/song.flac"}
    assert resolve_conflict_name("Album/Disc/song.flac", "skip", existing) is None
    assert resolve_conflict_name("Album/Disc/song.flac", "overwrite", existing) == "Album/Disc/song.flac"
    assert resolve_conflict_name("Album/Disc/song.flac", "rename", existing) == "Album/Disc/song (1).flac"
    # 大小写不敏感的策略名
    assert resolve_conflict_name("Album/Disc/song.flac", "SKIP", existing) is None
    assert resolve_conflict_name("Album/Disc/song.flac", "OVERWRITE", existing) == "Album/Disc/song.flac"


def test_resolve_conflict_name_rename_rules_match_desktop():
    assert resolve_conflict_name("song.flac", "rename", {"song.flac", "song (1).flac"}) == "song (2).flac"
    assert resolve_conflict_name("song.flac", "rename", {"song.flac", "song (2).flac"}) == "song (1).flac"
    assert resolve_conflict_name("song.tar.gz", "rename", {"song.tar.gz"}) == "song.tar (1).gz"
    assert resolve_conflict_name("song", "rename", {"song"}) == "song (1)"
    assert resolve_conflict_name(".flac", "rename", {".flac"}) == ".flac (1)"
    assert resolve_conflict_name("A/B/song.flac", "rename", {"A/B/song.flac"}) == "A/B/song (1).flac"
    # 未知名策略与桌面 resolve_conflict 一致：按 rename 处理
    assert resolve_conflict_name("song.flac", "unknown", {"song.flac"}) == "song (1).flac"


def test_resolve_conflict_name_normalizes_separators_and_iterables():
    existing = ["Album\\Disc\\song.flac"]  # 列表 + Windows 分隔符
    assert resolve_conflict_name("Album\\Disc\\song.flac", "rename", existing) == "Album/Disc/song (1).flac"
    assert resolve_conflict_name("song.flac", "rename", iter(["song.flac"])) == "song (1).flac"
    # 不修改调用方传入的集合
    names = {"song.flac"}
    resolve_conflict_name("song.flac", "rename", names)
    assert names == {"song.flac"}


def test_conflict_suffix_name_matches_desktop_rename_rules():
    assert conflict_suffix_name("song.flac", 0) == "song.flac"
    assert conflict_suffix_name("song.flac", 1) == "song (1).flac"
    assert conflict_suffix_name("song.flac", 2) == "song (2).flac"
    assert conflict_suffix_name("Album/Disc/song.flac", 3) == "Album/Disc/song (3).flac"
    assert conflict_suffix_name("song.tar.gz", 1) == "song.tar (1).gz"
    assert conflict_suffix_name("song", 1) == "song (1)"
    assert conflict_suffix_name("Album\\Disc\\song.flac", 1) == "Album/Disc/song (1).flac"
    # resolve_conflict_name 与 helper 使用同一套后缀规则
    existing = {"Album/Disc/song.flac", "Album/Disc/song (1).flac"}
    assert resolve_conflict_name("Album/Disc/song.flac", "rename", existing) == \
        conflict_suffix_name("Album/Disc/song.flac", 2)


def test_normalize_relative_dir_rules():
    assert normalize_relative_dir("") == ""
    assert normalize_relative_dir(None) == ""
    assert normalize_relative_dir("Album/Disc") == "Album/Disc"
    assert normalize_relative_dir("/Album/Disc/") == "Album/Disc"
    assert normalize_relative_dir("Album\\Disc") == "Album/Disc"
    assert normalize_relative_dir("../Album/./Disc/..") == "Album/Disc"


def test_resolve_conflict_name_rename_limit():
    existing = {"song.flac"} | {f"song ({i}).flac" for i in range(1, 1000)}
    with pytest.raises(OSError):
        resolve_conflict_name("song.flac", "rename", existing)


# ---------------------------------------------------------------------------
# converter: existing_names 三策略
# ---------------------------------------------------------------------------

def test_existing_names_skip_creates_no_output(tmp_path):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"
    existing = {"Singer - Song.mp3"}
    res = convert_file(str(src), str(out), "{歌手} - {标题}", "skip", write_tags=False,
                       existing_names=existing)

    assert res.status == "skipped"
    assert res.reason == "目标已存在，按设置跳过"
    assert res.output_path == ""
    assert res.output_rel_path == ""
    assert _files_under(out) == []
    assert not out.exists()  # skip 在任何目录创建之前就返回
    assert existing == {"Singer - Song.mp3"}  # 不修改调用方集合


def test_existing_names_overwrite_writes_same_relative_name(tmp_path):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"
    target = out / "Singer - Song.mp3"
    target.parent.mkdir(parents=True)
    target.write_bytes(b"old-content")
    existing = {"Singer - Song.mp3"}

    res = convert_file(str(src), str(out), "{歌手} - {标题}", "overwrite",
                       write_tags=False, existing_names=existing)

    assert res.status == "ok"
    assert res.output_rel_path == "Singer - Song.mp3"
    assert os.path.abspath(res.output_path) == os.path.abspath(str(target))
    assert target.read_bytes() == AUDIO
    assert existing == {"Singer - Song.mp3"}


def test_existing_names_rename_picks_next_free_name(tmp_path):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"
    existing = {"Singer - Song.mp3", "Singer - Song (1).mp3"}

    res = convert_file(str(src), str(out), "{歌手} - {标题}", "rename",
                       write_tags=False, existing_names=existing)

    assert res.status == "ok"
    assert res.output_rel_path == "Singer - Song (2).mp3"
    assert res.output_path == str(out / "Singer - Song (2).mp3")
    assert (out / "Singer - Song (2).mp3").read_bytes() == AUDIO
    assert not (out / "Singer - Song.mp3").exists()
    assert not (out / "Singer - Song (1).mp3").exists()
    assert existing == {"Singer - Song.mp3", "Singer - Song (1).mp3"}


def test_existing_names_skip_when_only_renamed_variants_exist_keeps_original(tmp_path):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"
    res = convert_file(str(src), str(out), "{歌手} - {标题}", "skip",
                       write_tags=False, existing_names={"Singer - Song (1).mp3"})
    assert res.status == "ok"
    assert res.output_rel_path == "Singer - Song.mp3"
    assert (out / "Singer - Song.mp3").read_bytes() == AUDIO


# ---------------------------------------------------------------------------
# converter: base_rel_dir
# ---------------------------------------------------------------------------

@pytest.mark.parametrize("base", ["Album/Disc", "/Album/Disc/", "Album\\Disc", "../Album/./Disc"])
def test_existing_names_base_rel_dir_normalized(tmp_path, base):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"
    res = convert_file(str(src), str(out), "{歌手} - {标题}", "rename",
                       write_tags=False, existing_names=set(), base_rel_dir=base)
    assert res.status == "ok"
    assert res.output_rel_path == "Album/Disc/Singer - Song.mp3"
    assert (out / "Album" / "Disc" / "Singer - Song.mp3").read_bytes() == AUDIO


def test_existing_names_nested_template_inside_base_rel_dir(tmp_path):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"
    existing = {"Album/Disc/Album/Song.mp3"}
    res = convert_file(str(src), str(out), "{专辑}/{标题}", "rename",
                       write_tags=False, existing_names=existing, base_rel_dir="Album/Disc")
    assert res.status == "ok"
    assert res.output_rel_path == "Album/Disc/Album/Song (1).mp3"
    assert (out / "Album" / "Disc" / "Album" / "Song (1).mp3").read_bytes() == AUDIO


def test_base_rel_dir_also_applies_without_existing_names(tmp_path):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"
    res = convert_file(str(src), str(out), "{歌手} - {标题}", "rename",
                       write_tags=False, base_rel_dir="Album/Disc")
    assert res.status == "ok"
    assert res.output_rel_path == "Album/Disc/Singer - Song.mp3"
    assert (out / "Album" / "Disc" / "Singer - Song.mp3").read_bytes() == AUDIO


def test_existing_names_base_rel_dir_skip_no_partial_dirs(tmp_path):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"
    res = convert_file(str(src), str(out), "{歌手} - {标题}", "skip",
                       write_tags=False, existing_names={"Album/Disc/Singer - Song.mp3"},
                       base_rel_dir="Album/Disc")
    assert res.status == "skipped"
    assert res.output_path == ""
    assert res.output_rel_path == ""
    assert not out.exists()


# ---------------------------------------------------------------------------
# converter: 桌面旧调用行为
# ---------------------------------------------------------------------------

def test_desktop_mode_without_existing_names_still_uses_filesystem_conflict(tmp_path):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"
    first = convert_file(str(src), str(out), "{歌手} - {标题}", "rename", write_tags=False)
    second = convert_file(str(src), str(out), "{歌手} - {标题}", "rename", write_tags=False)
    assert first.status == "ok" and second.status == "ok"
    assert first.output_rel_path == "Singer - Song.mp3"
    assert second.output_rel_path == "Singer - Song (1).mp3"
    assert (out / "Singer - Song.mp3").read_bytes() == AUDIO
    assert (out / "Singer - Song (1).mp3").read_bytes() == AUDIO

    skipped = convert_file(str(src), str(out), "{歌手} - {标题}", "skip", write_tags=False)
    assert skipped.status == "skipped"
    assert skipped.output_path == ""
    assert skipped.output_rel_path == ""


def test_convert_result_default_output_rel_path():
    res = ConvertResult(source="x")
    assert res.output_rel_path == ""


# ---------------------------------------------------------------------------
# converter: 流式大文件跨 chunk / 失败清理
# ---------------------------------------------------------------------------

@pytest.mark.parametrize("existing_names", [None, set()], ids=["desktop", "android"])
def test_ncm_streams_across_chunks_byte_for_byte(tmp_path, monkeypatch, existing_names):
    audio = MP3_HEAD + bytes((i * 31 + 7) & 0xFF for i in range((1 << 20) * 2 + 12345))
    src = _write_ncm(tmp_path, audio=audio)
    out = tmp_path / "out"

    calls = []
    real_xor = ncm.xor_audio

    def spy(key, data):
        calls.append(len(data))
        return real_xor(key, data)

    monkeypatch.setattr(ncm, "xor_audio", spy)
    res = convert_file(str(src), str(out), "{歌手} - {标题}", "rename",
                       write_tags=False, existing_names=existing_names)

    assert res.status == "ok"
    assert res.fmt == "mp3"
    assert res.output_rel_path == "Singer - Song.mp3"
    assert (out / "Singer - Song.mp3").read_bytes() == audio
    # 逐块解密：默认 1 MiB 一块，绝不整文件读入/解密；末块为余数
    assert calls == [1 << 20, 1 << 20, len(audio) - (1 << 21)]
    assert max(calls) <= 1 << 20
    assert sum(calls) == len(audio)


def test_ncm_stream_failure_midway_leaves_no_partial_file(tmp_path, monkeypatch):
    audio = MP3_HEAD + bytes((i * 11 + 1) & 0xFF for i in range((1 << 20) + 4000))
    src = _write_ncm(tmp_path, audio=audio)
    out = tmp_path / "out"

    real_xor = ncm.xor_audio
    state = {"calls": 0}

    def flaky(key, data):
        state["calls"] += 1
        if state["calls"] >= 2:
            raise RuntimeError("decrypt boom")
        return real_xor(key, data)

    monkeypatch.setattr(ncm, "xor_audio", flaky)
    res = convert_file(str(src), str(out), "{歌手} - {标题}", "rename",
                       write_tags=False, existing_names={"Singer - Song (1).mp3"})

    assert res.status == "failed"
    assert "损坏" in res.reason
    assert res.output_path == ""
    assert res.output_rel_path == ""
    assert _files_under(out) == []  # 临时 .part 文件已清理，未留下半成品


# ---------------------------------------------------------------------------
# converter: 截断/损坏/失败语义
# ---------------------------------------------------------------------------

def test_truncated_and_non_ncm_skipped_in_existing_mode(tmp_path):
    full = build_ncm(AUDIO, META)
    header_end = len(build_ncm(b"", META))
    bad_magic = tmp_path / "bad.ncm"
    bad_magic.write_bytes(b"not an ncm file at all")
    truncated = tmp_path / "trunc.ncm"
    truncated.write_bytes(full[:header_end - 1])

    for idx, path in enumerate((bad_magic, truncated)):
        out = tmp_path / f"out{idx}"
        res = convert_file(str(path), str(out), "{标题}", "rename",
                           write_tags=False, existing_names=set())
        assert res.status == "skipped"
        assert "NCM" in res.reason
        assert res.output_path == ""
        assert res.output_rel_path == ""
        assert _files_under(out) == []


def test_corrupt_header_ncm_failed_in_existing_mode(tmp_path):
    # key_len 不是 16 的倍数 → AES 解密抛错 → 归类为“文件损坏或格式异常”
    bad = b"CTENFDAM" + b"\x00\x00" + struct.pack("<I", 15) + b"x" * 15
    src = tmp_path / "corrupt.ncm"
    src.write_bytes(bad)
    out = tmp_path / "out"

    res = convert_file(str(src), str(out), "{标题}", "rename",
                       write_tags=False, existing_names=set())

    assert res.status == "failed"
    assert "损坏" in res.reason
    assert res.output_path == ""
    assert res.output_rel_path == ""
    assert _files_under(out) == []


def test_non_dict_metadata_fails_cleanly(tmp_path):
    # build_ncm 允许传入非 dict 的 JSON 值；损坏/异常 metadata 不应让异常逃出 convert_file
    src = tmp_path / "badmeta.ncm"
    src.write_bytes(build_ncm(AUDIO, ["not", "a", "dict"]))
    out = tmp_path / "out"
    res = convert_file(str(src), str(out), "{标题}", "rename",
                       write_tags=False, existing_names=set())
    assert res.status == "failed"
    assert "metadata" in res.reason
    assert res.output_path == ""
    assert res.output_rel_path == ""
    assert _files_under(out) == []


@pytest.mark.parametrize("existing_names", [None, set()], ids=["desktop", "android"])
def test_unwritable_out_dir_reports_failed(tmp_path, existing_names):
    src = _write_ncm(tmp_path)
    out_file = tmp_path / "out-is-a-file"
    out_file.write_bytes(b"x")

    res = convert_file(str(src), str(out_file), "{歌手} - {标题}", "rename",
                       write_tags=False, existing_names=existing_names)

    assert res.status == "failed"
    assert "输出目录无法写入" in res.reason
    assert res.output_path == ""
    assert res.output_rel_path == ""


# ---------------------------------------------------------------------------
# converter: existing_names 下的歌词 sidecar / embed
# ---------------------------------------------------------------------------

def test_existing_names_sidecar_lyrics_nested(tmp_path):
    src = _write_ncm(tmp_path)
    (tmp_path / "s.lrc").write_text("[00:01.00]local", encoding="utf-8")
    out = tmp_path / "out"

    res = convert_file(str(src), str(out), "{歌手} - {标题}", "rename",
                       write_tags=False, embed_lyrics=True, lyrics_mode="sidecar",
                       existing_names=set(), base_rel_dir="Album/Disc")

    assert res.status == "ok"
    assert res.output_rel_path == "Album/Disc/Singer - Song.mp3"
    assert "已生成歌词文件" in res.reason
    sidecar = out / "Album" / "Disc" / "Singer - Song.lrc"
    assert sidecar.read_text(encoding="utf-8") == "[00:01.00]local"
    assert os.path.splitext(res.output_path)[0] + ".lrc" == str(sidecar)
    assert not (out / "Singer - Song.lrc").exists()


def test_existing_names_embed_lyrics_writes_tag_not_sidecar(tmp_path):
    src = _write_ncm(tmp_path)
    (tmp_path / "s.lrc").write_text("[00:01.00]local", encoding="utf-8")
    out = tmp_path / "out"

    res = convert_file(str(src), str(out), "{歌手} - {标题}", "rename",
                       write_tags=False, embed_lyrics=True, lyrics_mode="embed",
                       existing_names=set(), base_rel_dir="Album")

    assert res.status == "ok"
    assert res.output_rel_path == "Album/Singer - Song.mp3"
    assert "已嵌入歌词" in res.reason
    assert not (out / "Album" / "Singer - Song.lrc").exists()
    assert ID3(res.output_path).getall("USLT")[0].text == "[00:01.00]local"


def test_existing_names_sidecar_missing_lyrics_creates_no_sidecar(tmp_path):
    src = _write_ncm(tmp_path)
    out = tmp_path / "out"

    res = convert_file(str(src), str(out), "{歌手} - {标题}", "rename",
                       write_tags=False, embed_lyrics=True, lyrics_mode="sidecar",
                       existing_names=set())

    assert res.status == "ok"
    assert "未找到歌词" in res.reason
    assert _files_under(out) == [out / "Singer - Song.mp3"]


# ---------------------------------------------------------------------------
# converter: existing_names 下的 mp3 / flac passthrough
# ---------------------------------------------------------------------------

def test_existing_names_passthrough_mp3_conflict_and_base_rel_dir(tmp_path):
    src = tmp_path / "song.mp3"
    src.write_bytes(MP3_HEAD + b"\x00" * 200)
    out = tmp_path / "out"
    existing = {"Inbox/song.mp3", "Inbox/song (1).mp3"}

    res = convert_file(str(src), str(out), "{歌手} - {标题}", "rename",
                       write_tags=False, existing_names=existing, base_rel_dir="Inbox")

    assert res.status == "ok"
    assert res.passthrough is True
    assert res.fmt == "mp3"
    assert res.output_rel_path == "Inbox/song (2).mp3"
    assert (out / "Inbox" / "song (2).mp3").read_bytes() == src.read_bytes()

    skipped = convert_file(str(src), str(out), "{歌手} - {标题}", "skip",
                           write_tags=False, existing_names={"Inbox/song.mp3"},
                           base_rel_dir="Inbox")
    assert skipped.status == "skipped"
    assert skipped.output_path == ""
    assert skipped.output_rel_path == ""


def test_existing_names_passthrough_flac_rename(tmp_path):
    # 仅验证命名/复制逻辑；write_tags=False 避免依赖真实 FLAC 结构
    src = tmp_path / "song.flac"
    src.write_bytes(b"fLaC" + b"\x00" * 200)
    out = tmp_path / "out"
    res = convert_file(str(src), str(out), "{标题}", "rename",
                       write_tags=False, existing_names={"song.flac"})
    assert res.status == "ok"
    assert res.passthrough is True
    assert res.fmt == "flac"
    assert res.output_rel_path == "song (1).flac"
    assert (out / "song (1).flac").read_bytes() == src.read_bytes()
