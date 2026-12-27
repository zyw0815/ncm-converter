# tests/test_android_bridge_extras.py
"""ncm_bridge 新增端点的契约测试（Android UI 后端补齐）：

- ``sort_title_indices``：复用 core.title_sort 规则、稳定返回原下标；
- ``lyrics_plan`` / ``lyrics_fetch``：输入解析、文件名、跳过规则、错误码（不联网，fake client）；
- ``convert`` 的 WAV 模式（``toWav=true``）：.wav/.lrc 命名与冲突、强制外嵌歌词、不内嵌、
  特殊格式/损坏文件失败且不留坏文件、NCM 解密源、在线歌词（fake client）。

真实联网（网易云 API）与真实 MediaCodec 解码分别由手工验证与 Android instrumented 测试覆盖；
这里所有测试都不访问网络。
"""
import importlib.util
import json
from pathlib import Path

import pytest

from core.online_lyrics import LyricsLookupError
from core.title_sort import title_sort_key
from tests.conftest import build_ncm

_BRIDGE_PATH = (
    Path(__file__).resolve().parents[1]
    / "android" / "backend" / "src" / "main" / "python" / "ncm_bridge.py"
)


def _load_bridge():
    spec = importlib.util.spec_from_file_location("ncm_bridge_extras", _BRIDGE_PATH)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


bridge = _load_bridge()

META = {"musicName": "Song", "artist": [["Singer", 1]], "album": "Album", "format": "flac"}
FLAC_AUDIO = b"fLaC" + bytes((i * 11 + 5) & 0xFF for i in range(256))
MP3_AUDIO = b"\xff\xfb\x90\x00" + bytes((i * 7 + 3) & 0xFF for i in range(256))
M4A_AUDIO = b"\x00\x00\x00\x18ftypM4A " + bytes(256)
OLD_KEYS = {
    "status", "reason", "title", "artist", "album", "fmt",
    "special", "passthrough", "outputPath", "outputRelPath",
    "sidecarPath", "sidecarRelPath",
}


def _write_ncm(path, audio=FLAC_AUDIO, meta=None, cover=b"", lrc=None):
    path.write_bytes(build_ncm(audio, META if meta is None else meta, cover=cover))
    if lrc is not None:
        path.with_suffix(".lrc").write_text(lrc, encoding="utf-8")
    return path


def _wav_request(source, out_dir, **overrides):
    req = {
        "sourcePath": str(source),
        "outDir": str(out_dir),
        "template": "{歌手} - {标题}",
        "conflict": "rename",
        "baseRelDir": "",
        "existingNames": [],
        "embedLyrics": True,
        "lyricsMode": "embed",
        "toWav": True,
    }
    req.update(overrides)
    return req


def _run(request):
    raw = bridge.convert(json.dumps(request, ensure_ascii=False))
    assert isinstance(raw, str)
    return json.loads(raw)


def _files(directory):
    if not Path(directory).exists():
        return []
    return sorted(str(p.relative_to(directory)) for p in Path(directory).rglob("*") if p.is_file())


# ---------------------------------------------------------------------------
# sort_title_indices
# ---------------------------------------------------------------------------


class TestSortTitleIndices:
    def test_matches_core_rules_and_is_stable(self):
        titles = ["周杰伦", "Apple", "晴天", "123", "!x", "apple", "周杰伦", "あいう", "Борис"]
        payload = json.loads(bridge.sort_title_indices(json.dumps(titles, ensure_ascii=False)))
        expected = sorted(range(len(titles)), key=lambda i: title_sort_key(titles[i]))
        assert payload == {"status": "ok", "indices": expected}
        assert expected == [4, 3, 1, 5, 7, 8, 2, 0, 6]
        assert [titles[i] for i in expected] == [
            "!x", "123", "Apple", "apple", "あいう", "Борис", "晴天", "周杰伦", "周杰伦",
        ]

    def test_equal_titles_keep_original_relative_order(self):
        titles = ["周杰伦", "晴天", "周杰伦"]
        payload = json.loads(bridge.sort_title_indices(json.dumps(titles, ensure_ascii=False)))
        assert payload == {"status": "ok", "indices": [1, 0, 2]}

    def test_case_digits_symbols_and_punctuation_grouping(self):
        titles = ["b", "A", "a", "B", "10", "2", "_x", "中文", "Z"]
        payload = json.loads(bridge.sort_title_indices(json.dumps(titles, ensure_ascii=False)))
        assert [titles[i] for i in payload["indices"]] == [
            "_x", "10", "2", "A", "B", "Z", "a", "b", "中文",
        ]

    def test_empty_list_and_bytes_input(self):
        assert json.loads(bridge.sort_title_indices("[]")) == {"status": "ok", "indices": []}
        assert json.loads(bridge.sort_title_indices(b'["b", "a"]')) == {"status": "ok", "indices": [1, 0]}

    @pytest.mark.parametrize(
        "payload",
        ["not json", "{}", '"text"', "[1, 2]", '["a", 1]', "null"],
    )
    def test_invalid_payloads_return_error(self, payload):
        result = json.loads(bridge.sort_title_indices(payload))
        assert result["status"] == "error"
        assert result["reason"]

    def test_unicode_forms_are_normalized_like_core(self):
        # NFKC: full-width "Ａ" sorts as Latin "A"; strip handles surrounding spaces.
        titles = ["Ａ", "a", "B"]
        payload = json.loads(bridge.sort_title_indices(json.dumps(titles, ensure_ascii=False)))
        expected = sorted(range(3), key=lambda i: title_sort_key(titles[i]))
        assert payload["indices"] == expected


# ---------------------------------------------------------------------------
# lyrics_plan / lyrics_fetch (fake NetEase client; no network)
# ---------------------------------------------------------------------------


class _FakeClient:
    """Configurable stand-in for core.online_lyrics.NeteaseLyricsClient."""

    playlist_ids = [101, 102, 103, 101]
    playlist_error = None
    details = {
        101: {"name": "晴天", "ar": [{"name": "周杰伦"}]},
        102: {"name": "夜曲", "ar": [{"name": "周杰伦"}, {"name": "方文山"}]},
    }
    details_error = None
    lyrics = {1: "[00:00.00]one", 2: "", 3: LyricsLookupError("网易云请求失败：timeout"), 4: RuntimeError("boom")}
    calls = []

    def __init__(self):
        type(self).instances = getattr(type(self), "instances", 0) + 1

    def playlist_song_ids(self, playlist_id):
        type(self).calls.append(("playlist", playlist_id))
        if self.playlist_error is not None:
            raise self.playlist_error
        return list(self.playlist_ids)

    def song_details(self, ids):
        type(self).calls.append(("details", list(ids)))
        if self.details_error is not None:
            raise self.details_error
        return dict(self.details)

    def song_lyrics(self, song_id):
        type(self).calls.append(("lyrics", song_id))
        value = self.lyrics.get(song_id, "[00:00.00]default")
        if isinstance(value, Exception):
            raise value
        return value


@pytest.fixture
def fake_client(monkeypatch):
    _FakeClient.instances = 0
    _FakeClient.calls = []
    _FakeClient.playlist_ids = [101, 102, 103, 101]
    _FakeClient.playlist_error = None
    _FakeClient.details_error = None
    _FakeClient.details = {
        101: {"name": "晴天", "ar": [{"name": "周杰伦"}]},
        102: {"name": "夜曲", "ar": [{"name": "周杰伦"}, {"name": "方文山"}]},
    }
    _FakeClient.lyrics = {
        1: "[00:00.00]one", 2: "",
        3: LyricsLookupError("网易云请求失败：timeout"), 4: RuntimeError("boom"),
    }
    monkeypatch.setattr(bridge, "NeteaseLyricsClient", _FakeClient)
    return _FakeClient


def _plan(kind, value, existing=None, **extra):
    req = {"kind": kind, "input": value, "existingNames": existing or []}
    req.update(extra)
    return json.loads(bridge.lyrics_plan(json.dumps(req, ensure_ascii=False)))


def _fetch(song_id):
    return json.loads(bridge.lyrics_fetch(song_id))


class TestLyricsPlan:
    def test_song_numeric_id_uses_reused_filename_rule(self, fake_client):
        payload = _plan("song", "186016")
        assert payload == {
            "status": "ok",
            "items": [
                {
                    "id": 186016,
                    "filename": "186016 [186016].lrc",  # fake has no details for 186016
                    "skip": False,
                }
            ],
        }
        # song_details is fetched for the song id; the playlist endpoint is not used.
        assert ("details", [186016]) in fake_client.calls

    def test_song_url_parsing_matches_core(self, fake_client):
        payload = _plan("song", "https://music.163.com/song?id=101")
        assert payload["status"] == "ok"
        assert payload["items"] == [
            {"id": 101, "filename": "晴天 - 周杰伦 [101].lrc", "skip": False}
        ]
        # Share URL with the id in the path (no query string) is accepted as well.
        payload = _plan("song", "https://y.music.163.com/m/song/102")
        assert payload["items"][0]["filename"] == "夜曲 - 周杰伦, 方文山 [102].lrc"

    def test_song_existing_by_bracket_id_skips_regardless_of_title(self, fake_client):
        payload = _plan("song", "101", existing=["旧标题 - 旧歌手 [101].lrc"])
        assert payload["items"] == [
            {"id": 101, "filename": "晴天 - 周杰伦 [101].lrc", "skip": True}
        ]

    def test_song_existing_by_exact_filename_skips(self, fake_client):
        payload = _plan("song", "101", existing=["晴天 - 周杰伦 [101].lrc"])
        assert payload["items"][0]["skip"] is True
        # A different name without the [id].lrc suffix does not count.
        payload = _plan("song", "101", existing=["晴天 - 周杰伦 [101].lrc.bak", "晴天 - 周杰伦.lrc"])
        assert payload["items"][0]["skip"] is False

    def test_playlist_dedupes_ids_and_computes_file_names_and_skips(self, fake_client):
        payload = _plan(
            "playlist", "https://music.163.com/playlist?id=999",
            existing=["晴天 - 周杰伦 [101].lrc", "别的名字 [102].lrc"],
        )
        assert payload["status"] == "ok"
        assert payload["items"] == [
            {"id": 101, "filename": "晴天 - 周杰伦 [101].lrc", "skip": True},
            {"id": 102, "filename": "夜曲 - 周杰伦, 方文山 [102].lrc", "skip": True},
            # 103 has no details: falls back to "<id> [<id>].lrc" prefix, not skipped.
            {"id": 103, "filename": "103 [103].lrc", "skip": False},
        ]
        assert ("playlist", 999) in fake_client.calls

    def test_playlist_details_failure_falls_back_to_id_based_names(self, fake_client):
        fake_client.details_error = LyricsLookupError("网易云请求失败：timeout")
        payload = _plan("playlist", "999")
        assert [item["filename"] for item in payload["items"]] == [
            "101 [101].lrc", "102 [102].lrc", "103 [103].lrc",
        ]
        assert all(item["skip"] is False for item in payload["items"])

    def test_playlist_lookup_failure_returns_lookup_failed(self, fake_client):
        fake_client.playlist_error = LyricsLookupError("无法读取歌单；它可能不公开或已失效（x）")
        payload = _plan("playlist", "999")
        assert payload == {
            "status": "error",
            "code": "lookup_failed",
            "reason": "无法读取歌单；它可能不公开或已失效（x）",
        }

    @pytest.mark.parametrize(
        "kind,value",
        [
            ("song", ""),
            ("song", "   "),
            ("song", "abc"),
            ("song", "0"),
            ("song", "-3"),
            ("song", "https://music.163.com/playlist?id=123"),
            ("playlist", "https://music.163.com/song?id=123"),
            ("song", "https://example.com/song?id=1"),
            ("song", "https://music.163.com/song?id=not-a-number"),
            ("playlist", "https://music.163.com/playlist"),
        ],
    )
    def test_invalid_inputs_map_to_invalid_input_code(self, kind, value, fake_client):
        payload = _plan(kind, value)
        assert payload["status"] == "error"
        assert payload["code"] == "invalid_input"
        # No network lookup happened for invalid input.
        assert ("playlist", 123) not in fake_client.calls

    def test_wrong_kind_and_bad_request_shape_are_invalid(self):
        assert _plan("album", "123")["code"] == "invalid_input"
        assert json.loads(bridge.lyrics_plan("not json"))["code"] == "invalid_input"
        assert json.loads(bridge.lyrics_plan(json.dumps({"kind": "song"})))["code"] == "invalid_input"
        assert json.loads(bridge.lyrics_plan(json.dumps({"kind": "song", "input": 123})))["code"] == "invalid_input"
        assert json.loads(
            bridge.lyrics_plan(json.dumps({"kind": "song", "input": "1", "existingNames": "x"}))
        )["code"] == "invalid_input"
        assert json.loads(
            bridge.lyrics_plan(json.dumps({"kind": "song", "input": "1", "existingNames": [1]}))
        )["code"] == "invalid_input"

    def test_short_link_resolution_failure_is_a_lookup_failure(self, monkeypatch):
        def fake_parse(value, kind):
            raise LyricsLookupError("分享链接解析失败：timed out")

        monkeypatch.setattr(bridge, "parse_music_input", fake_parse)
        payload = _plan("song", "https://163cn.tv/abc")
        assert payload == {
            "status": "error",
            "code": "lookup_failed",
            "reason": "分享链接解析失败：timed out",
        }

    def test_validate_only_parses_without_network_or_client(self, monkeypatch):
        class ExplodingClient:
            def __init__(self):
                raise AssertionError("validateOnly must not create a NetEase client")

        monkeypatch.setattr(bridge, "NeteaseLyricsClient", ExplodingClient)
        assert _plan("song", "186016", validateOnly=True) == {"status": "ok", "items": []}
        assert _plan("playlist", "https://music.163.com/playlist?id=5", validateOnly=True) == {
            "status": "ok", "items": [],
        }
        invalid = _plan("song", "nope", validateOnly=True)
        assert invalid["code"] == "invalid_input"


class TestLyricsFetch:
    def test_ok_lyrics(self, fake_client):
        assert _fetch(1) == {"status": "ok", "lyrics": "[00:00.00]one"}

    def test_empty_lyrics_is_missing(self, fake_client):
        assert _fetch(2) == {"status": "missing"}

    def test_lookup_error_is_error_with_reason(self, fake_client):
        payload = _fetch(3)
        assert payload == {"status": "error", "reason": "网易云请求失败：timeout"}

    def test_unexpected_exception_is_error(self, fake_client):
        payload = _fetch(4)
        assert payload["status"] == "error"
        assert payload["reason"].startswith("歌词获取失败：")
        assert "boom" in payload["reason"]

    @pytest.mark.parametrize("bad", [0, -1, "abc", None, True, "", 1.5])
    def test_invalid_song_ids_fail_locally_without_network(self, bad, monkeypatch):
        class ExplodingClient:
            def __init__(self):
                raise AssertionError("invalid id must not create a NetEase client")

        monkeypatch.setattr(bridge, "NeteaseLyricsClient", ExplodingClient)
        payload = _fetch(bad)
        assert payload["status"] == "error"
        assert payload["reason"]

    def test_accepts_numeric_string_from_chaquopy(self, fake_client):
        assert _fetch("1") == {"status": "ok", "lyrics": "[00:00.00]one"}


# ---------------------------------------------------------------------------
# convert: WAV mode
# ---------------------------------------------------------------------------


class TestConvertWav:
    def test_ncm_to_wav_decrypts_source_and_forces_sidecar_even_in_embed_mode(self, tmp_path):
        src = _write_ncm(tmp_path / "song.ncm", lrc="[00:00.00]测试歌词\n[00:01.00]第二行\n")
        out = tmp_path / "out"
        out.mkdir()

        res = _run(_wav_request(src, out, lyricsMode="embed"))

        assert res["status"] == "ok"
        assert res["reason"] == "已转换为 WAV；已生成歌词文件"
        assert res["fmt"] == "wav"
        assert res["title"] == "Song"
        assert res["artist"] == "Singer"
        assert res["album"] == "Album"
        assert res["outputPath"] == ""
        assert res["outputRelPath"] == "Singer - Song.wav"
        assert res["sidecarRelPath"] == "Singer - Song.lrc"
        assert res["sidecarPath"] == str(out / "Singer - Song.lrc")
        # Sidecar content is parsed by core.lyrics.read_lyrics (time-tagged lines kept, trailing
        # newline dropped) and written next to the `.wav` target.
        assert Path(res["sidecarPath"]).read_text(encoding="utf-8") == "[00:00.00]测试歌词\n[00:01.00]第二行"
        # The decode source is the decrypted FLAC written under a hidden name in outDir.
        wav_source = Path(res["wavSourcePath"])
        assert wav_source.is_file()
        assert wav_source.parent == out
        assert wav_source.name.startswith(".wavsrc-") and wav_source.name.endswith(".flac")
        assert wav_source.read_bytes() == FLAC_AUDIO
        # No `.wav` or visible `.flac` was written by the bridge; only the source + sidecar exist.
        assert _files(out) == sorted([wav_source.name, "Singer - Song.lrc"])
        assert "wavSourcePath" in res

    def test_ncm_to_wav_uses_staged_local_lrc_and_never_embeds(self, tmp_path):
        src = _write_ncm(tmp_path / "song.ncm", lrc="[00:00.00]local")
        out = tmp_path / "out"
        out.mkdir()
        res = _run(_wav_request(src, out, embedLyrics=True, lyricsMode="embed"))
        assert res["status"] == "ok"
        assert res["sidecarRelPath"] == "Singer - Song.lrc"
        # `.lrc` content is exactly the cleaned local lyric; no embed mode output exists.
        assert (out / "Singer - Song.lrc").read_text(encoding="utf-8") == "[00:00.00]local"

    def test_wav_without_local_lyrics_or_with_embedding_disabled(self, tmp_path):
        # 1) No lyrics at all -> OK with an informational note, no sidecar.
        src = _write_ncm(tmp_path / "no-lrc.ncm")
        out = tmp_path / "out1"
        out.mkdir()
        res = _run(_wav_request(src, out, embedLyrics=True))
        assert res["status"] == "ok"
        assert res["reason"] == "已转换为 WAV；未找到歌词"
        assert res["sidecarPath"] is None
        assert res["sidecarRelPath"] is None
        assert _files(out) == [Path(res["wavSourcePath"]).name]

        # 2) embedLyrics=false -> no lyric lookup/write even though a local .lrc exists.
        src2 = _write_ncm(tmp_path / "disabled.ncm", lrc="[00:00.00]should not be copied")
        out2 = tmp_path / "out2"
        out2.mkdir()
        res2 = _run(_wav_request(src2, out2, embedLyrics=False))
        assert res2["status"] == "ok"
        assert res2["reason"] == "已转换为 WAV"
        assert res2["sidecarPath"] is None
        assert res2["sidecarRelPath"] is None
        assert _files(out2) == [Path(res2["wavSourcePath"]).name]

    def test_wav_special_format_fails_without_leaving_files(self, tmp_path):
        meta = dict(META, format="m4a")
        src = _write_ncm(tmp_path / "atmos.ncm", audio=M4A_AUDIO, meta=meta)
        out = tmp_path / "out"
        out.mkdir()
        res = _run(_wav_request(src, out))
        assert res["status"] == "failed"
        assert "不支持转换为 WAV 的音频格式：m4a" in res["reason"]
        assert res["title"] == "Song" and res["artist"] == "Singer"
        assert res["outputPath"] == ""
        assert res["outputRelPath"] == ""
        assert res["wavSourcePath"] is None
        assert res["sidecarPath"] is None
        assert _files(out) == []

    def test_direct_mp3_that_is_really_m4a_is_refused(self, tmp_path):
        src = tmp_path / "fake.mp3"
        src.write_bytes(M4A_AUDIO)
        out = tmp_path / "out"
        out.mkdir()
        res = _run(_wav_request(src, out, template="{标题}"))
        assert res["status"] == "failed"
        assert "不支持转换为 WAV 的音频格式：m4a" in res["reason"]
        assert _files(out) == []

    def test_corrupt_or_non_ncm_fails_or_skips_cleanly(self, tmp_path):
        out = tmp_path / "out"
        out.mkdir()
        corrupt = tmp_path / "corrupt.ncm"
        corrupt.write_bytes(b"CTENFDAM" + bytes(64))
        res = _run(_wav_request(corrupt, out))
        assert res["status"] == "failed"
        assert res["reason"]
        assert res["outputRelPath"] == ""
        assert res["wavSourcePath"] is None
        assert _files(out) == []

        plain = tmp_path / "plain.ncm"
        plain.write_text("definitely not an NCM file", encoding="utf-8")
        res2 = _run(_wav_request(plain, out))
        assert res2["status"] == "skipped"
        assert "非 NCM" in res2["reason"]
        assert res2["outputRelPath"] == ""
        assert res2["wavSourcePath"] is None
        assert _files(out) == []

    def test_wav_target_conflicts_rename_pair_wav_and_lrc(self, tmp_path):
        src = _write_ncm(tmp_path / "song.ncm", lrc="[00:00.00]lyric")
        base = "Singer - Song"

        def run_case(existing, **overrides):
            out = tmp_path / ("out-" + str(abs(hash(tuple(sorted(existing))))))
            out.mkdir(exist_ok=True)
            res = _run(_wav_request(src, out, existingNames=list(existing), **overrides))
            return res, out

        # (a) only the .wav exists -> (1) pair.
        res, out = run_case([f"{base}.wav"])
        assert res["status"] == "ok"
        assert res["outputRelPath"] == f"{base} (1).wav"
        assert res["sidecarRelPath"] == f"{base} (1).lrc"
        assert (out / f"{base} (1).wav").exists() is False  # Kotlin writes the WAV; bridge only sidecar
        assert (out / f"{base} (1).lrc").read_text(encoding="utf-8") == "[00:00.00]lyric"
        assert not (out / f"{base}.lrc").exists()

        # (b) only the .lrc exists -> the pair still moves to (1).
        res, out = run_case([f"{base}.lrc"])
        assert res["outputRelPath"] == f"{base} (1).wav"
        assert res["sidecarRelPath"] == f"{base} (1).lrc"

        # (c) .wav and .lrc at base -> (1) pair.
        res, out = run_case([f"{base}.wav", f"{base}.lrc"])
        assert res["outputRelPath"] == f"{base} (1).wav"
        assert res["sidecarRelPath"] == f"{base} (1).lrc"

        # (d) base .wav exists and "(1)"'s sidecar exists -> candidate (1) is not free -> (2).
        res, out = run_case([f"{base}.wav", f"{base} (1).lrc"])
        assert res["outputRelPath"] == f"{base} (2).wav"
        assert res["sidecarRelPath"] == f"{base} (2).lrc"
        assert (out / f"{base} (2).lrc").read_text(encoding="utf-8") == "[00:00.00]lyric"
        assert not (out / f"{base} (1).lrc").exists()

        # (e) no sidecar will be produced: an existing .lrc must not force a rename.
        res, out = run_case([f"{base}.lrc"], embedLyrics=False)
        assert res["status"] == "ok"
        assert res["outputRelPath"] == f"{base}.wav"
        assert res["sidecarRelPath"] is None

        # (f) nested baseRelDir + template subdirectory keep `.wav`/`.lrc` siblings.
        res, out = run_case(["Album/Disc/Song.wav"], baseRelDir="Album/Disc", template="{标题}")
        assert res["outputRelPath"] == "Album/Disc/Song (1).wav"
        assert res["sidecarRelPath"] == "Album/Disc/Song (1).lrc"
        assert (out / "Album" / "Disc" / "Song (1).lrc").read_text(encoding="utf-8") == "[00:00.00]lyric"
        assert _files(out) == sorted(["Album/Disc/Song (1).lrc", Path(res["wavSourcePath"]).name])

    def test_wav_skip_checks_audio_and_sidecar(self, tmp_path):
        src = _write_ncm(tmp_path / "song.ncm", lrc="[00:00.00]lyric")
        base = "Singer - Song"

        # existing .wav -> skipped, nothing written.
        out = tmp_path / "skip-wav"
        out.mkdir()
        res = _run(_wav_request(src, out, conflict="skip", existingNames=[f"{base}.wav"]))
        assert res["status"] == "skipped"
        assert res["reason"] == "目标已存在，按设置跳过"
        assert res["outputRelPath"] == ""
        assert res["outputPath"] == ""
        assert res["sidecarPath"] is None
        assert res["sidecarRelPath"] is None
        assert res["wavSourcePath"] is None
        assert _files(out) == []

        # existing .lrc only + sidecar will be produced -> skipped as well.
        out2 = tmp_path / "skip-lrc"
        out2.mkdir()
        res2 = _run(_wav_request(src, out2, conflict="skip", existingNames=[f"{base}.lrc"]))
        assert res2["status"] == "skipped"
        assert res2["outputRelPath"] == ""
        assert _files(out2) == []

        # existing .lrc only but no sidecar will be produced -> base .wav is free.
        out3 = tmp_path / "skip-lrc-nolyrics"
        out3.mkdir()
        res3 = _run(
            _wav_request(src, out3, conflict="skip", existingNames=[f"{base}.lrc"], embedLyrics=False)
        )
        assert res3["status"] == "ok"
        assert res3["outputRelPath"] == f"{base}.wav"
        assert res3["sidecarRelPath"] is None

    def test_wav_overwrite_keeps_base_names_for_audio_and_sidecar(self, tmp_path):
        src = _write_ncm(tmp_path / "song.ncm", lrc="[00:00.00]new lyric")
        out = tmp_path / "overwrite"
        out.mkdir()
        res = _run(
            _wav_request(
                src, out, conflict="overwrite",
                existingNames=["Singer - Song.wav", "Singer - Song.lrc"],
            )
        )
        assert res["status"] == "ok"
        assert res["outputRelPath"] == "Singer - Song.wav"
        assert res["sidecarRelPath"] == "Singer - Song.lrc"
        assert (out / "Singer - Song.lrc").read_text(encoding="utf-8") == "[00:00.00]new lyric"
        assert Path(res["wavSourcePath"]).is_file()

    def test_direct_mp3_and_flac_use_staged_source_as_decode_input(self, tmp_path):
        # Direct MP3: no tags -> template falls back to the source stem, extension `.wav`.
        mp3 = tmp_path / "song.mp3"
        mp3.write_bytes(MP3_AUDIO)
        mp3.with_suffix(".lrc").write_text("[00:00.00]mp3 lyric", encoding="utf-8")
        out = tmp_path / "out-mp3"
        out.mkdir()
        res = _run(_wav_request(mp3, out, template="{标题}"))
        assert res["status"] == "ok"
        assert res["fmt"] == "wav"
        assert res["outputRelPath"] == "song.wav"
        assert res["sidecarRelPath"] == "song.lrc"
        assert res["wavSourcePath"] == str(mp3)  # decode straight from the staged local file
        assert mp3.exists()
        assert _files(out) == ["song.lrc"]

        # Direct FLAC: format detected from the fLaC magic.
        flac = tmp_path / "track.flac"
        flac.write_bytes(FLAC_AUDIO)
        out2 = tmp_path / "out-flac"
        out2.mkdir()
        res2 = _run(_wav_request(flac, out2, template="{标题}"))
        assert res2["status"] == "ok"
        assert res2["outputRelPath"] == "track.wav"
        assert res2["wavSourcePath"] == str(flac)
        assert res2["sidecarPath"] is None
        assert res2["reason"] == "已转换为 WAV；未找到歌词"
        assert _files(out2) == []

    def test_wav_online_lyrics_used_when_no_local_lrc(self, tmp_path, fake_client):
        meta = dict(META, musicId=186016)
        src = _write_ncm(tmp_path / "online.ncm", meta=meta)
        fake_client.lyrics[186016] = "[00:00.00]在线歌词\n[00:01.00]译文"
        out = tmp_path / "out"
        out.mkdir()
        res = _run(_wav_request(src, out))
        assert res["status"] == "ok"
        assert res["reason"] == "已转换为 WAV；已生成歌词文件"
        assert res["sidecarRelPath"] == "Singer - Song.lrc"
        assert (out / "Singer - Song.lrc").read_text(encoding="utf-8") == "[00:00.00]在线歌词\n[00:01.00]译文"
        assert ("lyrics", 186016) in fake_client.calls

    def test_wav_online_lyrics_failure_is_informational_not_partial(self, tmp_path, fake_client):
        meta = dict(META, musicId=186016)
        src = _write_ncm(tmp_path / "online-fail.ncm", meta=meta)
        fake_client.lyrics[186016] = LyricsLookupError("网易云请求失败：timeout")
        out = tmp_path / "out"
        out.mkdir()
        res = _run(_wav_request(src, out))
        assert res["status"] == "ok"
        assert "在线歌词获取失败：网易云请求失败：timeout" in res["reason"]
        # Mirrors core.converter._maybe_embed_lyrics: the lookup error replaces "未找到歌词".
        assert res["reason"] == "已转换为 WAV；在线歌词获取失败：网易云请求失败：timeout"
        assert res["sidecarPath"] is None
        assert _files(out) == [Path(res["wavSourcePath"]).name]

    def test_to_wav_false_and_invalid_flag_keep_old_contract(self, tmp_path):
        # Explicit false keeps the classic response shape (no wavSourcePath, real output file).
        src = _write_ncm(tmp_path / "classic.ncm", lrc="[00:00.00]x")
        out = tmp_path / "out"
        out.mkdir()
        res = _run(_wav_request(src, out, toWav=False, conflict="rename"))
        assert set(res) == OLD_KEYS
        # The synthetic FLAC body cannot take mutagen tags, so the classic path may report partial
        # here; what matters is that it is the classic conversion (FLAC output, real file).
        assert res["status"] in ("ok", "partial")
        assert res["fmt"] == "flac"
        assert res["outputRelPath"] == "Singer - Song.flac"
        assert Path(res["outputPath"]).is_file()
        assert res["sidecarPath"] is None  # classic embed mode, not the WAV forced-sidecar path

        # Non-boolean toWav is rejected before any conversion.
        src2 = _write_ncm(tmp_path / "invalid.ncm")
        out2 = tmp_path / "out2"
        out2.mkdir()
        res2 = _run(_wav_request(src2, out2, toWav="yes"))
        assert set(res2) == OLD_KEYS
        assert res2["status"] == "failed"
        assert "toWav" in res2["reason"]
        assert _files(out2) == []
