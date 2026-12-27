# android/backend/src/main/python/ncm_bridge.py
"""Kotlin (Chaquopy) 与共享 Python core 之间的桥接层。

纯 Python、不依赖 Android API，桌面 pytest 可直接 import。
所有业务错误都转成 JSON ``status``（failed/error），不向 Kotlin 抛业务异常。
"""
import json
import os
import posixpath
import sys

try:
    from core.converter import convert_file
    from core.metadata import extract_tags
    from core.naming import conflict_suffix_name, normalize_relative_dir, render_name
    from core.ncm import NcmNeedMoreData, NotNcmError, parse_ncm_header
except ImportError:  # 允许直接按文件路径加载 bridge（桌面调试/测试）
    _HERE = os.path.dirname(os.path.abspath(__file__))
    _REPO_ROOT = os.path.abspath(os.path.join(_HERE, "..", "..", "..", "..", ".."))
    if os.path.isdir(os.path.join(_REPO_ROOT, "core")) and _REPO_ROOT not in sys.path:
        sys.path.insert(0, _REPO_ROOT)
    from core.converter import convert_file
    from core.metadata import extract_tags
    from core.naming import conflict_suffix_name, normalize_relative_dir, render_name
    from core.ncm import NcmNeedMoreData, NotNcmError, parse_ncm_header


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


def _base_rel_path(template: str, base_rel_dir: str, res, source: str) -> str:
    """复现 core.converter._render_rel_path：冲突决策前的输出相对名（'/' 分隔）。

    res.artist 已是核心对 artists 的 ", " 拼接，render_name 对 [res.artist] 的结果相同。
    """
    rel_dir = normalize_relative_dir(base_rel_dir)
    if res.title:
        tags = {
            "title": res.title,
            "artists": [res.artist] if res.artist else [],
            "album": res.album,
        }
        name = render_name(template, tags)
    else:
        name = os.path.splitext(os.path.basename(source))[0]
    if os.sep != "/":
        name = name.replace(os.sep, "/")
    rel = f"{rel_dir}/{name}" if rel_dir else name
    return rel + "." + res.fmt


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
