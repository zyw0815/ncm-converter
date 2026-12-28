# android/backend/src/main/python/ncm_bridge.py
"""Kotlin (Chaquopy) 与共享 Python core 之间的桥接层。

纯 Python、不依赖 Android API，桌面 pytest 可直接 import。
所有业务错误都转成 JSON ``status``（failed/error），不向 Kotlin 抛业务异常。
"""
import json
import os
import posixpath
import sys
import uuid

try:
    from core.converter import convert_file
    from core.formats import detect_format
    from core.lyrics import read_lyrics
    from core.metadata import extract_tags
    from core.naming import conflict_suffix_name, normalize_relative_dir, render_name
    from core.ncm import (
        NcmNeedMoreData,
        NotNcmError,
        iter_decrypted_chunks,
        parse_ncm_header,
        read_ncm_header,
    )
    from core.metadata import read_audio_tags
    from core.online_lyrics import (
        LyricsLookupError,
        NeteaseLyricsClient,
        _SAVED_ID,
        _filename,
        parse_music_input,
    )
    from core.title_sort import title_sort_key
except ImportError:  # 允许直接按文件路径加载 bridge（桌面调试/测试）
    _HERE = os.path.dirname(os.path.abspath(__file__))
    _REPO_ROOT = os.path.abspath(os.path.join(_HERE, "..", "..", "..", "..", ".."))
    if os.path.isdir(os.path.join(_REPO_ROOT, "core")) and _REPO_ROOT not in sys.path:
        sys.path.insert(0, _REPO_ROOT)
    from core.converter import convert_file
    from core.formats import detect_format
    from core.lyrics import read_lyrics
    from core.metadata import extract_tags
    from core.naming import conflict_suffix_name, normalize_relative_dir, render_name
    from core.ncm import (
        NcmNeedMoreData,
        NotNcmError,
        iter_decrypted_chunks,
        parse_ncm_header,
        read_ncm_header,
    )
    from core.metadata import read_audio_tags
    from core.online_lyrics import (
        LyricsLookupError,
        NeteaseLyricsClient,
        _SAVED_ID,
        _filename,
        parse_music_input,
    )
    from core.title_sort import title_sort_key


def _dumps(payload: dict) -> str:
    return json.dumps(payload, ensure_ascii=False)


def _preview_error(reason: str) -> dict:
    return {"status": "error", "reason": reason}


def _failed_response(reason: str) -> dict:
    return {
        "status": "failed",
        "reason": reason,
        "title": "",
        "artist": "",
        "album": "",
        "fmt": "",
        "special": False,
        "passthrough": False,
        "outputPath": "",
        "outputRelPath": "",
        "sidecarPath": None,
        "sidecarRelPath": None,
    }


def _normalize_rel(path: str) -> str:
    return (path or "").replace("\\", "/")


def _sidecar_rel_for(audio_rel: str) -> str:
    """音频相对路径对应的同名 sidecar 相对路径（同目录、同 stem；与核心一致）。"""
    return posixpath.splitext(_normalize_rel(audio_rel))[0] + ".lrc"


def _rel_to_local(out_dir: str, rel_path: str) -> str:
    return os.path.join(out_dir, *[part for part in rel_path.split("/") if part])


def _remove_quietly(path: str) -> None:
    if not path:
        return
    try:
        os.unlink(path)
    except OSError:
        pass


def _prune_empty_dirs(start_dir: str, out_dir: str, remove_out_dir: bool) -> None:
    """删除本次转换产生、现已为空的目录；不触碰 out_dir 之外及预先存在的 out_dir。"""
    if not start_dir:
        return
    target = os.path.abspath(out_dir)
    current = os.path.abspath(start_dir)
    while True:
        if current == target:
            if not remove_out_dir:
                return
        elif not current.startswith(target + os.sep):
            return
        try:
            os.rmdir(current)
        except OSError:
            return
        if current == target:
            return
        parent = os.path.dirname(current)
        if parent == current:
            return
        current = parent


def _render_rel_path(template: str, base_rel_dir: str, title: str, artist: str,
                     album: str, source: str, fmt: str) -> str:
    """复现 core.converter._render_rel_path：冲突决策前的输出相对名（'/' 分隔）。

    artist 已是核心对 artists 的 ", " 拼接，render_name 对 [artist] 的结果相同。
    """
    rel_dir = normalize_relative_dir(base_rel_dir)
    if title:
        tags = {
            "title": title,
            "artists": [artist] if artist else [],
            "album": album,
        }
        name = render_name(template, tags)
    else:
        name = os.path.splitext(os.path.basename(source))[0]
    if os.sep != "/":
        name = name.replace(os.sep, "/")
    rel = f"{rel_dir}/{name}" if rel_dir else name
    return rel + "." + fmt


def _base_rel_path(template: str, base_rel_dir: str, res, source: str) -> str:
    return _render_rel_path(template, base_rel_dir, res.title, res.artist, res.album, source, res.fmt)


def _reconcile_sidecar_conflict(res, resp, conflict, existing_names, template,
                                base_rel_dir, source, out_dir, out_dir_existed) -> dict:
    """embedLyrics=true + lyricsMode=sidecar 且确实生成了 sidecar 时的冲突处理。

    核心只按音频相对名决策；这里在 existingNames 中同时检查音频与同名 `.lrc`：
    - overwrite：不改动，允许覆盖已有 `.lrc`；
    - skip：同名 `.lrc` 已存在时删除本次生成的本地输出/歌词并返回 skipped；
    - rename（及未知名策略）：选音频与 `.lrc` 都空闲的第一个后缀；若比核心选的
      音频名更靠后，把本地暂存的音频与 `.lrc` 一起改名到对应新名。
    未生成 sidecar（无歌词、特殊格式、embed 模式）时直接返回，音频决策不变。
    """
    if conflict == "overwrite" or not res.output_path:
        return resp

    local_sidecar = os.path.splitext(res.output_path)[0] + ".lrc"
    if not os.path.isfile(local_sidecar):
        return resp  # 没有 sidecar 产出：保持核心仅按音频的决策

    core_rel = _normalize_rel(res.output_rel_path)
    existing = {_normalize_rel(item) for item in existing_names}
    base_rel = _base_rel_path(template, base_rel_dir, res, source)
    old_audio = res.output_path
    old_sidecar = local_sidecar
    created_dirs_from = os.path.dirname(old_audio)

    if conflict == "skip":
        # 核心在 skip 下只会选择 base 名（若 base 音频已存在则核心早已返回 skipped）
        if _sidecar_rel_for(core_rel) not in existing:
            return resp
        _remove_quietly(old_audio)
        _remove_quietly(old_sidecar)
        _prune_empty_dirs(created_dirs_from, out_dir, not out_dir_existed)
        resp["status"] = "skipped"
        resp["reason"] = "目标已存在，按设置跳过"
        resp["outputPath"] = ""
        resp["outputRelPath"] = ""
        resp["sidecarPath"] = None
        resp["sidecarRelPath"] = None
        return resp

    # rename（含未知名策略）：同时检查音频与其同名 .lrc，取第一个两者都空闲的后缀
    target_rel = ""
    for i in range(0, 1000):
        candidate = conflict_suffix_name(base_rel, i)
        if candidate not in existing and _sidecar_rel_for(candidate) not in existing:
            target_rel = candidate
            break
    if not target_rel:
        _remove_quietly(old_audio)
        _remove_quietly(old_sidecar)
        _prune_empty_dirs(created_dirs_from, out_dir, not out_dir_existed)
        return _failed_response(f"重命名超过上限：{base_rel}")

    if target_rel == core_rel:
        return resp

    # 核心按仅音频规则选的名字不是两者都空闲的最优候选：把本地音频与 .lrc 一起改名
    new_audio = _rel_to_local(out_dir, target_rel)
    new_sidecar = os.path.splitext(new_audio)[0] + ".lrc"
    parent = os.path.dirname(new_audio)
    moved_sidecar = False
    try:
        if parent:
            os.makedirs(parent, exist_ok=True)
        os.replace(old_sidecar, new_sidecar)
        moved_sidecar = True
        os.replace(old_audio, new_audio)
    except OSError as exc:
        if moved_sidecar:
            try:
                os.replace(new_sidecar, old_sidecar)
            except OSError:
                _remove_quietly(new_sidecar)
        _remove_quietly(old_audio)
        _remove_quietly(old_sidecar)
        _remove_quietly(new_audio)
        _prune_empty_dirs(created_dirs_from, out_dir, not out_dir_existed)
        return _failed_response(f"重命名输出失败：{exc}")

    res.output_path = new_audio
    res.output_rel_path = target_rel
    resp["outputPath"] = new_audio
    resp["outputRelPath"] = target_rel
    return resp


def _preview_ncm(path, cover_out) -> dict:
    """只解析 header：不读音频、不解密音频。"""
    if not isinstance(path, str) or not path:
        return _preview_error("path 不能为空")
    try:
        stream = open(path, "rb")
    except OSError as exc:
        return _preview_error(f"无法读取文件：{exc}")

    with stream:
        buf = bytearray()
        while True:
            try:
                header = parse_ncm_header(bytes(buf))
                break
            except NcmNeedMoreData as exc:
                # 只按需把文件扩展到 required，绝不读取 header 之后的音频。
                want = exc.required - len(buf)
                if want <= 0:
                    return _preview_error("NCM header 解析未推进，文件可能已损坏")
                part = stream.read(want)
                if not part:
                    # 前缀文件到 EOF 仍未凑齐 header：让调用方按 required 扩张前缀。
                    return {"status": "need_more", "required": exc.required}
                buf.extend(part)
            except NotNcmError as exc:
                return _preview_error(str(exc))

    tags = extract_tags(header.metadata)
    cover_path = ""
    if header.cover:
        if not isinstance(cover_out, str) or not cover_out:
            return _preview_error("封面输出路径为空")
        try:
            parent = os.path.dirname(os.path.abspath(cover_out))
            if parent:
                os.makedirs(parent, exist_ok=True)
            with open(cover_out, "wb") as f:
                f.write(header.cover)
        except OSError as exc:
            return _preview_error(f"无法写入封面：{exc}")
        cover_path = cover_out

    return {
        "status": "ok",
        "title": tags["title"],
        "artists": list(tags["artists"]),
        "album": tags["album"],
        "format": header.metadata.get("format", "") or "?",
        "coverPath": cover_path,
    }


def preview_ncm(path: str, cover_out: str) -> str:
    """预览本地 NCM（或仅含 NCM 前缀的文件），返回 JSON 字符串。

    - ok：包含 title/artists/album/format/coverPath（无封面时 coverPath=""）；
      有封面时把原始封面字节写到 cover_out。
    - need_more：{"status":"need_more","required": <header 结束所需总字节数>}。
    - error：{"status":"error","reason":"..."}（含非 NCM、长度异常、IO 失败等）。
    """
    try:
        payload = _preview_ncm(path, cover_out)
    except Exception as exc:  # 预览绝不向 Kotlin 抛业务异常
        payload = _preview_error(f"预览失败：{exc}")
    return _dumps(payload)


# ---------------------------------------------------------------------------
# WAV mode（toWav=true）
#
# 命名/冲突/保留目录/模板/歌词仍由这里按 `.wav` + 同名 `.lrc` 决策；bridge 只负责解密 NCM
# 到本地 FLAC/MP3 并把 sidecar 写到本地输出目录。真正的 PCM 解码与 WAV 写出由 Kotlin
# （MediaExtractor + MediaCodec）完成。WAV 模式强制外嵌歌词，不内嵌标签/封面。
# ---------------------------------------------------------------------------


def _wav_failed_response(reason: str, title: str = "", artist: str = "",
                         album: str = "", status: str = "failed") -> dict:
    resp = _failed_response(reason)
    resp["status"] = status
    resp["title"] = title or ""
    resp["artist"] = artist or ""
    resp["album"] = album or ""
    resp["fmt"] = "wav"
    resp["wavSourcePath"] = None
    return resp


def _inspect_wav_source(source: str):
    """读取 WAV 模式所需的标签与源音频格式。

    返回 (meta, error)：meta 含 title/artist/album/fmt/song_id；
    error 为 None 或 (status, reason)，status ∈ {"failed", "skipped"}。
    """
    meta = {"title": "", "artist": "", "album": "", "fmt": "", "song_id": None}
    low = source.lower()
    if low.endswith((".mp3", ".flac")):
        ext = "flac" if low.endswith(".flac") else "mp3"
        try:
            with open(source, "rb") as handle:
                head = handle.read(16)
        except OSError as exc:
            return meta, ("failed", f"无法读取文件：{exc}")
        fmt = detect_format(head, ext)
        meta["fmt"] = fmt
        if fmt not in ("flac", "mp3"):
            return meta, ("failed", f"不支持转换为 WAV 的音频格式：{fmt}（仅支持 FLAC 与 MP3）")
        tags, _cover = read_audio_tags(source)
        meta["title"] = tags.get("title") or ""
        meta["artist"] = ", ".join(str(a) for a in tags.get("artists") or [])
        meta["album"] = tags.get("album") or ""
        return meta, None

    try:
        stream = open(source, "rb")
    except OSError as exc:
        return meta, ("failed", f"无法读取文件：{exc}")
    with stream:
        try:
            header = read_ncm_header(stream)
        except NotNcmError:
            return meta, ("skipped", "非 NCM 文件，已跳过")
        except Exception as exc:
            return meta, ("failed", f"文件损坏或格式异常：{exc}")
        if not isinstance(header.metadata, dict):
            return meta, ("failed", "文件损坏或格式异常：metadata 不是 JSON 对象")
        try:
            tags = extract_tags(header.metadata)
        except Exception as exc:
            return meta, ("failed", f"文件损坏或格式异常：{exc}")
        declared = header.metadata.get("format", "")
        if not isinstance(declared, str):
            declared = ""
        meta["title"] = tags.get("title") or ""
        meta["artist"] = ", ".join(str(a) for a in tags.get("artists") or [])
        meta["album"] = tags.get("album") or ""
        meta["song_id"] = header.metadata.get("musicId")
        chunks = iter_decrypted_chunks(stream, header.rc4_key)
        try:
            first = next(chunks, b"")
        except Exception as exc:
            return meta, ("failed", f"文件损坏或格式异常：{exc}")
        fmt = detect_format(first, declared)
        meta["fmt"] = fmt
        if fmt not in ("flac", "mp3"):
            return meta, ("failed", f"不支持转换为 WAV 的音频格式：{fmt}（仅支持 FLAC 与 MP3）")
        return meta, None


def _decrypt_ncm_to(source: str, out_dir: str, fmt: str):
    """把 NCM 解密成本地临时 `<uuid>.<flac|mp3>` 供 Kotlin 解码；返回 (path, error)。"""
    try:
        os.makedirs(out_dir, exist_ok=True)
    except OSError as exc:
        return None, f"无法创建输出目录：{exc}"
    tmp_path = os.path.join(out_dir, f".wavsrc-{uuid.uuid4().hex}.{fmt}")
    try:
        with open(source, "rb") as stream:
            header = read_ncm_header(stream)
            with open(tmp_path, "xb") as out_file:
                for chunk in iter_decrypted_chunks(stream, header.rc4_key):
                    out_file.write(chunk)
    except Exception as exc:
        _remove_quietly(tmp_path)
        return None, f"NCM 解密失败：{exc}"
    if not os.path.isfile(tmp_path) or os.path.getsize(tmp_path) <= 0:
        _remove_quietly(tmp_path)
        return None, "文件损坏或格式异常：未解密出音频数据"
    return tmp_path, None


def _convert_wav_request(source: str, out_dir: str, template: str, conflict: str,
                         base_rel_dir: str, existing_names, embed_lyrics: bool) -> dict:
    meta, error = _inspect_wav_source(source)
    if error is not None:
        status, reason = error
        return _wav_failed_response(
            reason, meta["title"], meta["artist"], meta["album"], status=status
        )

    title, artist, album, fmt = meta["title"], meta["artist"], meta["album"], meta["fmt"]
    base_rel = _render_rel_path(template, base_rel_dir, title, artist, album, source, "wav")
    existing = {_normalize_rel(item) for item in existing_names}

    def sidecar_for(rel: str) -> str:
        return posixpath.splitext(_normalize_rel(rel))[0] + ".lrc"

    # skip 且音频目标已存在：无需联网/解密，直接跳过。
    if conflict == "skip" and base_rel in existing:
        return _wav_failed_response(
            "目标已存在，按设置跳过", title, artist, album, status="skipped"
        )

    # WAV 强制外嵌歌词（忽略 lyricsMode）；embedLyrics=false 时不写歌词。
    lyrics = None
    lookup_error = ""
    if embed_lyrics:
        lyrics = read_lyrics(source)
        song_id = meta["song_id"]
        if not lyrics and str(song_id or "").isdecimal() and int(song_id) > 0:
            try:
                lyrics = NeteaseLyricsClient().song_lyrics(int(song_id))
            except Exception as exc:
                lookup_error = f"在线歌词获取失败：{exc}"
    has_sidecar = bool(lyrics)

    # 冲突决策同时检查 `.wav` 与同名 `.lrc`：rename 取两者都空闲的第一个后缀。
    if conflict == "overwrite":
        target_rel = base_rel
    elif conflict == "skip":
        if base_rel in existing or (has_sidecar and sidecar_for(base_rel) in existing):
            return _wav_failed_response(
                "目标已存在，按设置跳过", title, artist, album, status="skipped"
            )
        target_rel = base_rel
    else:
        target_rel = ""
        for i in range(0, 1000):
            candidate = conflict_suffix_name(base_rel, i)
            if candidate not in existing and (
                not has_sidecar or sidecar_for(candidate) not in existing
            ):
                target_rel = candidate
                break
        if not target_rel:
            return _wav_failed_response(f"重命名超过上限：{base_rel}", title, artist, album)

    # 解码源：NCM 解密到本地临时文件；MP3/FLAC 直接使用本地暂存源。
    if source.lower().endswith((".mp3", ".flac")):
        wav_source = source
    else:
        wav_source, decrypt_error = _decrypt_ncm_to(source, out_dir, fmt)
        if decrypt_error is not None:
            return _wav_failed_response(decrypt_error, title, artist, album)

    status = "ok"
    reason_parts = ["已转换为 WAV"]
    sidecar_path = None
    sidecar_rel = None
    target_local = _rel_to_local(out_dir, target_rel)
    if has_sidecar:
        sidecar_local = os.path.splitext(target_local)[0] + ".lrc"
        try:
            parent = os.path.dirname(sidecar_local)
            if parent:
                os.makedirs(parent, exist_ok=True)
            with open(sidecar_local, "w", encoding="utf-8") as handle:
                handle.write(lyrics)
            sidecar_path = sidecar_local
            sidecar_rel = sidecar_for(target_rel)
            reason_parts.append("已生成歌词文件")
        except OSError as exc:
            _remove_quietly(sidecar_local)
            status = "partial"
            reason_parts.append(f"歌词写入失败：{exc}")
    elif embed_lyrics:
        reason_parts.append(lookup_error or "未找到歌词")

    resp = _failed_response("")
    resp.update({
        "status": status,
        "reason": "；".join(part for part in reason_parts if part),
        "title": title,
        "artist": artist,
        "album": album,
        "fmt": "wav",
        "special": False,
        "passthrough": False,
        "outputPath": "",
        "outputRelPath": target_rel,
        "sidecarPath": sidecar_path,
        "sidecarRelPath": sidecar_rel,
        "wavSourcePath": wav_source,
    })
    return resp


def _convert_request(request) -> dict:
    if not isinstance(request, dict):
        return _failed_response("请求必须是 JSON 对象")

    source = request.get("sourcePath")
    out_dir = request.get("outDir")
    if not isinstance(source, str) or not source:
        return _failed_response("缺少 sourcePath")
    if not isinstance(out_dir, str) or not out_dir:
        return _failed_response("缺少 outDir")

    template = request.get("template")
    if template is None:
        template = "{歌手} - {标题}"
    elif not isinstance(template, str):
        return _failed_response("template 必须是字符串")

    conflict = request.get("conflict")
    if conflict is None:
        conflict = "rename"
    elif not isinstance(conflict, str):
        return _failed_response("conflict 必须是字符串")
    conflict = conflict.strip().lower() or "rename"

    base_rel_dir = request.get("baseRelDir")
    if base_rel_dir is None:
        base_rel_dir = ""
    elif not isinstance(base_rel_dir, str):
        return _failed_response("baseRelDir 必须是字符串")

    existing_raw = request.get("existingNames")
    if existing_raw is None:
        existing_raw = []
    if not isinstance(existing_raw, (list, tuple, set)):
        return _failed_response("existingNames 必须是字符串数组")
    existing_names = set()
    for item in existing_raw:
        if not isinstance(item, str):
            return _failed_response("existingNames 必须是字符串数组")
        existing_names.add(item)

    embed_lyrics = request.get("embedLyrics")
    if embed_lyrics is None:
        embed_lyrics = False
    elif not isinstance(embed_lyrics, bool):
        return _failed_response("embedLyrics 必须是布尔值")

    lyrics_mode = request.get("lyricsMode")
    if lyrics_mode is None:
        lyrics_mode = "embed"
    elif not isinstance(lyrics_mode, str):
        return _failed_response("lyricsMode 必须是字符串")
    lyrics_mode = lyrics_mode.strip().lower()
    if lyrics_mode not in ("embed", "sidecar"):
        lyrics_mode = "embed"

    to_wav = request.get("toWav")
    if to_wav is None:
        to_wav = False
    elif not isinstance(to_wav, bool):
        return _failed_response("toWav 必须是布尔值")

    if to_wav:
        return _convert_wav_request(
            source, out_dir, template, conflict, base_rel_dir, existing_names, embed_lyrics
        )

    out_dir_existed = os.path.isdir(out_dir)
    try:
        res = convert_file(
            source,
            out_dir,
            template,
            conflict,
            write_tags=True,
            embed_lyrics=embed_lyrics,
            lyrics_mode=lyrics_mode,
            existing_names=existing_names,
            base_rel_dir=base_rel_dir,
        )
    except Exception as exc:  # convert_file 本身不抛业务异常，这里兜底
        return _failed_response(f"转换异常：{exc}")

    status = res.status
    resp = {
        "status": status,
        "reason": res.reason or "",
        "title": res.title or "",
        "artist": res.artist or "",
        "album": res.album or "",
        "fmt": res.fmt or "",
        "special": bool(res.special),
        "passthrough": bool(res.passthrough),
        "outputPath": res.output_path or "",
        "outputRelPath": (res.output_rel_path or "").replace("\\", "/"),
        "sidecarPath": None,
        "sidecarRelPath": None,
    }

    if status in ("failed", "skipped"):
        # 失败/跳过不产生输出；输出字段一律置空
        resp["outputPath"] = ""
        resp["outputRelPath"] = ""
        return resp

    sidecar_mode = bool(embed_lyrics) and lyrics_mode == "sidecar"
    if sidecar_mode:
        try:
            resp = _reconcile_sidecar_conflict(
                res, resp, conflict, existing_names, template, base_rel_dir,
                source, out_dir, out_dir_existed,
            )
        except Exception as exc:
            _remove_quietly(res.output_path or "")
            if res.output_path:
                _remove_quietly(os.path.splitext(res.output_path)[0] + ".lrc")
                _prune_empty_dirs(os.path.dirname(res.output_path), out_dir,
                                  not out_dir_existed)
            return _failed_response(f"转换异常：{exc}")
        if resp["status"] in ("failed", "skipped"):
            return resp

    # sidecar 由核心按输出文件推导；只有确实生成时才回报本地路径与相对路径
    if sidecar_mode and res.output_path:
        sidecar_local = os.path.splitext(res.output_path)[0] + ".lrc"
        if os.path.isfile(sidecar_local):
            rel_base = res.output_rel_path or os.path.relpath(res.output_path, out_dir)
            rel_base = _normalize_rel(rel_base)
            resp["sidecarPath"] = sidecar_local
            resp["sidecarRelPath"] = _sidecar_rel_for(rel_base)
    return resp


def convert(request_json: str) -> str:
    """按请求 JSON 转换单个文件，返回响应 JSON 字符串。

    请求字段：sourcePath、outDir、template、conflict、baseRelDir、
    existingNames、embedLyrics、lyricsMode。
    响应 status 为 ok | partial | skipped | failed，不抛业务异常。
    """
    try:
        if isinstance(request_json, (bytes, bytearray)):
            request_json = request_json.decode("utf-8")
        if isinstance(request_json, str):
            try:
                request = json.loads(request_json)
            except Exception as exc:
                return _dumps(_failed_response(f"请求 JSON 解析失败：{exc}"))
        else:
            request = request_json
        return _dumps(_convert_request(request))
    except Exception as exc:
        return _dumps(_failed_response(f"转换异常：{exc}"))


# ---------------------------------------------------------------------------
# 标题排序（复用 core/title_sort.py）
# ---------------------------------------------------------------------------


def sort_title_indices(titles_json: str) -> str:
    """按桌面排序规则返回原下标顺序；同键稳定（保持原相对顺序）。

    返回 {"status":"ok","indices":[...]} 或 {"status":"error","reason":"..."}。
    """
    try:
        if isinstance(titles_json, (bytes, bytearray)):
            titles_json = titles_json.decode("utf-8")
        titles = json.loads(titles_json) if isinstance(titles_json, str) else titles_json
        if not isinstance(titles, list) or any(not isinstance(t, str) for t in titles):
            return _dumps({"status": "error", "reason": "titles 必须是字符串数组"})
        indices = sorted(range(len(titles)), key=lambda i: title_sort_key(titles[i]))
        return _dumps({"status": "ok", "indices": indices})
    except Exception as exc:
        return _dumps({"status": "error", "reason": f"排序失败：{exc}"})


# ---------------------------------------------------------------------------
# 独立歌词下载（复用 core/online_lyrics.py 的输入解析、文件名与跳过规则）
# ---------------------------------------------------------------------------


def _lyrics_plan(request) -> dict:
    if not isinstance(request, dict):
        return {"status": "error", "code": "invalid_input", "reason": "请求必须是 JSON 对象"}
    kind = request.get("kind")
    value = request.get("input")
    if kind not in ("song", "playlist"):
        return {"status": "error", "code": "invalid_input", "reason": "kind 必须是 song 或 playlist"}
    if not isinstance(value, str):
        return {"status": "error", "code": "invalid_input", "reason": "input 必须是字符串"}
    try:
        item_id = parse_music_input(value, kind)
    except LyricsLookupError as exc:
        message = str(exc)
        code = "lookup_failed" if message.startswith("分享链接解析失败") else "invalid_input"
        return {"status": "error", "code": code, "reason": message}

    if request.get("validateOnly") is True:
        # 仅校验输入（旧系统/不可用目标下仍要返回精确的无效输入文案），不查歌单/歌曲资料。
        return {"status": "ok", "items": []}

    existing_raw = request.get("existingNames")
    if existing_raw is None:
        existing_raw = []
    if not isinstance(existing_raw, (list, tuple)):
        return {"status": "error", "code": "invalid_input", "reason": "existingNames 必须是字符串数组"}
    existing_names = set()
    for name in existing_raw:
        if not isinstance(name, str):
            return {"status": "error", "code": "invalid_input", "reason": "existingNames 必须是字符串数组"}
        existing_names.add(name)
    existing_ids = set()
    for name in existing_names:
        match = _SAVED_ID.search(name)
        if match:
            existing_ids.add(int(match.group(1)))

    client = NeteaseLyricsClient()
    try:
        ids = [item_id] if kind == "song" else list(dict.fromkeys(client.playlist_song_ids(item_id)))
    except LyricsLookupError as exc:
        return {"status": "error", "code": "lookup_failed", "reason": str(exc)}
    try:
        details = client.song_details(ids)
    except LyricsLookupError:
        details = {}  # 歌曲 ID 仍足以命名文件，与 core.online_lyrics 一致

    items = []
    for song_id in ids:
        filename = _filename(song_id, details.get(song_id, {}))
        skip = song_id in existing_ids or filename in existing_names
        items.append({"id": int(song_id), "filename": filename, "skip": skip})
    return {"status": "ok", "items": items}


def lyrics_plan(request_json: str) -> str:
    """解析歌曲/歌单输入并给出逐首文件名与跳过标记，不写文件、不联网保存。

    返回 {"status":"ok","items":[{"id":..,"filename":..,"skip":..}]}，
    或 {"status":"error","code":"invalid_input"|"lookup_failed","reason":".."}。
    """
    try:
        if isinstance(request_json, (bytes, bytearray)):
            request_json = request_json.decode("utf-8")
        if isinstance(request_json, str):
            try:
                request = json.loads(request_json)
            except Exception as exc:
                return _dumps({
                    "status": "error", "code": "invalid_input",
                    "reason": f"请求 JSON 解析失败：{exc}",
                })
        else:
            request = request_json
        payload = _lyrics_plan(request)
    except Exception as exc:
        payload = {"status": "error", "code": "lookup_failed", "reason": f"歌词查询失败：{exc}"}
    return _dumps(payload)


def _lyrics_fetch(song_id) -> dict:
    try:
        if isinstance(song_id, bool):
            raise ValueError("bool")
        sid = int(song_id)
    except (TypeError, ValueError):
        return {"status": "error", "reason": "歌曲 ID 无效"}
    if sid <= 0:
        return {"status": "error", "reason": "歌曲 ID 无效"}
    try:
        lyrics = NeteaseLyricsClient().song_lyrics(sid)
    except LyricsLookupError as exc:
        return {"status": "error", "reason": str(exc)}
    except Exception as exc:
        return {"status": "error", "reason": f"歌词获取失败：{exc}"}
    if not lyrics:
        return {"status": "missing"}
    return {"status": "ok", "lyrics": lyrics}


def lyrics_fetch(song_id) -> str:
    """获取单首歌词（原文+译文合并后的 LRC 文本）。

    返回 {"status":"ok","lyrics":".."}、{"status":"missing"} 或
    {"status":"error","reason":".."}；不向 Kotlin 抛业务异常。
    """
    try:
        payload = _lyrics_fetch(song_id)
    except Exception as exc:
        payload = {"status": "error", "reason": f"歌词获取失败：{exc}"}
    return _dumps(payload)
