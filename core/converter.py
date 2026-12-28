# core/converter.py
import os
import shutil
import uuid
from dataclasses import dataclass, field
from typing import Iterable, Optional

from core.ncm import NotNcmError, iter_decrypted_chunks, read_ncm_header
from core.formats import detect_format, is_special
from core.metadata import extract_tags, read_audio_tags, write_flac_tags, write_mp3_tags, write_lyrics
from core.naming import normalize_relative_dir, render_name, resolve_conflict, resolve_conflict_name
from core.lyrics import read_lyrics
from core.online_lyrics import NeteaseLyricsClient


@dataclass
class ConvertResult:
    source: str
    status: str = "ok"          # ok | skipped | failed | partial
    reason: str = ""
    title: str = ""
    artist: str = ""
    album: str = ""
    fmt: str = ""
    special: bool = False
    passthrough: bool = False   # True 表示原样导出（如 mp3），未做转码
    output_path: str = ""
    cover: bytes = field(default=b"", repr=False)
    output_rel_path: str = ""   # 相对输出目录的路径，统一用 '/' 分隔


def _rel_to_local(out_dir: str, rel_path: str) -> str:
    """把 '/'-分隔的相对路径映射到 out_dir 下的本地文件系统路径。"""
    return os.path.join(out_dir, *[part for part in rel_path.split("/") if part])


def _render_rel_path(template: str, tags: dict, source: str, fmt: str,
                     base_rel_dir: str) -> str:
    """生成 Android 模式的最终相对名（含目录前缀与扩展名），'/' 分隔。"""
    rel_dir = normalize_relative_dir(base_rel_dir)
    if tags["title"]:
        name = render_name(template, tags)
    else:
        name = os.path.splitext(os.path.basename(source))[0]
    if os.sep != "/":
        name = name.replace(os.sep, "/")
    rel = f"{rel_dir}/{name}" if rel_dir else name
    return rel + "." + fmt


def _desktop_rel_path(template: str, tags: dict, source: str,
                      base_rel_dir: str) -> str:
    """桌面模式的相对名（os.sep 语义）；仅当传入 base_rel_dir 时追加目录前缀。"""
    rel = render_name(template, tags) if tags["title"] else os.path.splitext(os.path.basename(source))[0]
    rel_dir = normalize_relative_dir(base_rel_dir)
    if rel_dir:
        rel = os.path.join(*(rel_dir.split("/") + [rel]))
    return rel


def _maybe_embed_lyrics(src: str, out_path: str, fmt: str, res: "ConvertResult",
                        mode: str = "embed", song_id=None) -> None:
    """先用同名 .lrc；NCM 有歌曲 ID 时在线补全缺失歌词。
    mode='sidecar' 在输出旁生成同名 .lrc（外挂，兼容性好）；mode='embed' 写进音频标签（内嵌）。"""
    lyrics = read_lyrics(src)
    lookup_error = ""
    if not lyrics and str(song_id or "").isdecimal() and int(song_id) > 0:
        try:
            lyrics = NeteaseLyricsClient().song_lyrics(int(song_id))
        except Exception as exc:
            lookup_error = f"在线歌词获取失败：{exc}"
    if not lyrics:
        note = lookup_error or "未找到歌词"
        res.reason = (res.reason + "；" + note).lstrip("；")
        return
    try:
        if mode == "embed":
            write_lyrics(out_path, fmt, lyrics)
            note = "已嵌入歌词"
        else:
            sidecar = os.path.splitext(out_path)[0] + ".lrc"
            with open(sidecar, "w", encoding="utf-8") as f:
                f.write(lyrics)
            note = "已生成歌词文件"
        res.reason = (res.reason + "；" + note).lstrip("；") if res.reason else note
    except Exception as e:
        res.status = "partial"
        res.reason = (res.reason + f"；歌词写入失败：{e}").lstrip("；") if res.reason else f"歌词写入失败：{e}"


def _write_output(res: ConvertResult, out_dir: str, template: str,
                  tags: dict, cover: bytes, conflict: str,
                  embed_lyrics: bool, lyrics_mode: str,
                  existing_names: Optional[Iterable[str]] = None,
                  base_rel_dir: str = "") -> None:
    """公共后处理：填充标签、确定输出路径、冲突处理、歌词嵌入。
    调用方已完成音频写入（res.output_path 已设）或由本函数复制源文件（passthrough）。

    existing_names 非 None 时按相对路径纯函数决策（Android SAF），输出写到 out_dir 下
    对应相对路径；为 None 时保持桌面原有基于文件系统的冲突逻辑。"""
    res.title = tags["title"]
    res.artist = ", ".join(str(a) for a in tags["artists"])
    res.album = tags["album"]
    res.cover = cover

    if existing_names is not None:
        rel = _render_rel_path(template, tags, res.source, res.fmt, base_rel_dir)
        chosen = resolve_conflict_name(rel, conflict, existing_names)
        if chosen is None:
            res.status = "skipped"
            res.reason = "目标已存在，按设置跳过"
            return
        final_rel = chosen
        final = _rel_to_local(out_dir, final_rel)
    else:
        try:
            os.makedirs(out_dir, exist_ok=True)
            rel = _desktop_rel_path(template, tags, res.source, base_rel_dir)
            target = os.path.join(out_dir, rel + "." + res.fmt)
            os.makedirs(os.path.dirname(target), exist_ok=True)
        except OSError as e:
            res.status = "failed"
            res.reason = f"输出目录无法写入：{e}"
            return
        final = resolve_conflict(target, conflict)
        if final is None:
            res.status = "skipped"
            res.reason = "目标已存在，按设置跳过"
            return
        final_rel = os.path.relpath(final, out_dir).replace(os.sep, "/")

    # 如果调用方还没写文件（passthrough），在这里复制
    if not res.output_path:
        if os.path.abspath(final) == os.path.abspath(res.source):
            res.output_path = final
        else:
            try:
                parent = os.path.dirname(final)
                if parent:
                    os.makedirs(parent, exist_ok=True)
                shutil.copy2(res.source, final)
            except OSError as e:
                res.status = "failed"
                res.reason = f"输出目录无法写入：{e}"
                res.output_path = ""
                res.output_rel_path = ""
                return
            res.output_path = final
    elif res.output_path != final:
        # 调用方已写到临时位置，需要 rename 到最终路径
        try:
            parent = os.path.dirname(final)
            if parent:
                os.makedirs(parent, exist_ok=True)
            os.replace(res.output_path, final)
        except OSError as e:
            res.status = "failed"
            res.reason = f"重命名失败：{e}"
            res.output_path = ""
            res.output_rel_path = ""
            return
        res.output_path = final

    res.output_rel_path = final_rel

    if embed_lyrics and res.fmt in ("flac", "mp3"):
        _maybe_embed_lyrics(res.source, res.output_path, res.fmt, res, lyrics_mode)


def _passthrough(src: str, out_dir: str, template: str, conflict: str,
                 write_tags: bool = True,
                 embed_lyrics: bool = False, lyrics_mode: str = "embed",
                 existing_names: Optional[Iterable[str]] = None,
                 base_rel_dir: str = "") -> ConvertResult:
    """已是可播放格式（mp3 / flac）：不转码，按命名模板原样复制到输出目录。"""
    fmt = "flac" if src.lower().endswith(".flac") else "mp3"
    tags, cover = read_audio_tags(src)
    res = ConvertResult(source=src, fmt=fmt, passthrough=True)
    res.reason = f"{fmt.upper()} 原样导出（未转换）"
    _write_output(res, out_dir, template, tags, cover, conflict, embed_lyrics, lyrics_mode,
                  existing_names, base_rel_dir)
    if res.status == "ok" and write_tags:
        try:
            if fmt == "flac":
                write_flac_tags(res.output_path, tags, cover)
            else:
                write_mp3_tags(res.output_path, tags, cover)
        except Exception as e:
            res.status = "partial"
            res.reason = (res.reason + f"；标签写入失败：{e}").lstrip("；")
    if not res.reason:
        res.reason = f"{fmt.upper()} 原样导出（未转换）"
    return res


def convert_file(src: str, out_dir: str, template: str, conflict: str,
                 write_tags: bool = True, embed_lyrics: bool = False,
                 lyrics_mode: str = "embed",
                 existing_names: Optional[Iterable[str]] = None,
                 base_rel_dir: str = "") -> ConvertResult:
    """转换单个文件（NCM 流式解密；mp3/flac 原样导出）。

    existing_names 为 None 时保持桌面逻辑（文件系统冲突检查）；非 None 时按相对路径
    与 existing_names 决策，并把输出写到 out_dir 下对应的 '/' 分隔相对路径。
    """
    if src.lower().endswith((".mp3", ".flac")):
        return _passthrough(src, out_dir, template, conflict, write_tags,
                            embed_lyrics, lyrics_mode, existing_names, base_rel_dir)

    res = ConvertResult(source=src)
    try:
        stream = open(src, "rb")
    except OSError as e:
        res.status = "failed"
        res.reason = f"无法读取文件：{e}"
        return res

    with stream:
        try:
            header = read_ncm_header(stream)
        except NotNcmError:
            res.status = "skipped"
            res.reason = "非 NCM 文件，已跳过"
            return res
        except OSError as e:
            res.status = "failed"
            res.reason = f"无法读取文件：{e}"
            return res
        except Exception as e:
            res.status = "failed"
            res.reason = f"文件损坏或格式异常：{e}"
            return res

        if not isinstance(header.metadata, dict):
            res.status = "failed"
            res.reason = "文件损坏或格式异常：metadata 不是 JSON 对象"
            return res
        try:
            tags = extract_tags(header.metadata)
        except Exception as e:
            res.status = "failed"
            res.reason = f"文件损坏或格式异常：{e}"
            return res
        chunks = iter_decrypted_chunks(stream, header.rc4_key)
        try:
            first = next(chunks, b"")
        except OSError as e:
            res.status = "failed"
            res.reason = f"无法读取文件：{e}"
            return res
        except Exception as e:
            res.status = "failed"
            res.reason = f"文件损坏或格式异常：{e}"
            return res

        declared_format = header.metadata.get("format", "")
        if not isinstance(declared_format, str):
            declared_format = ""
        fmt = detect_format(first, declared_format)
        res.fmt = fmt
        res.special = is_special(fmt)

        # 决定最终输出路径（写入前完成，skip 时不会创建任何目录/文件）
        if existing_names is not None:
            rel = _render_rel_path(template, tags, src, fmt, base_rel_dir)
            chosen = resolve_conflict_name(rel, conflict, existing_names)
            if chosen is None:
                res.status = "skipped"
                res.reason = "目标已存在，按设置跳过"
                return res
            final_rel = chosen
            final = _rel_to_local(out_dir, final_rel)
        else:
            try:
                os.makedirs(out_dir, exist_ok=True)
                rel = _desktop_rel_path(template, tags, src, base_rel_dir)
                target = os.path.join(out_dir, rel + "." + fmt)
                os.makedirs(os.path.dirname(target), exist_ok=True)
            except OSError as e:
                res.status = "failed"
                res.reason = f"输出目录无法写入：{e}"
                return res
            final = resolve_conflict(target, conflict)
            if final is None:
                res.status = "skipped"
                res.reason = "目标已存在，按设置跳过"
                return res
            final_rel = os.path.relpath(final, out_dir).replace(os.sep, "/")

        # 流式分块写入目标目录下的临时文件，完成后原子替换，失败不留半成品。
        # 用 open(..., "xb") 而不是 mkstemp，保持与旧实现一致的默认文件权限（umask）。
        tmp_path = ""
        try:
            parent = os.path.dirname(final) or "."
            os.makedirs(parent, exist_ok=True)
            out_file = None
            for _ in range(8):
                candidate = os.path.join(parent, f".ncm-{uuid.uuid4().hex}.part")
                try:
                    out_file = open(candidate, "xb")
                except FileExistsError:
                    continue
                tmp_path = candidate
                break
            if out_file is None:
                raise OSError("无法创建临时文件")
            with out_file:
                if first:
                    out_file.write(first)
                for chunk in chunks:
                    out_file.write(chunk)
            os.replace(tmp_path, final)
            tmp_path = ""
        except OSError as e:
            res.status = "failed"
            res.reason = f"输出目录无法写入：{e}"
            return res
        except Exception as e:
            res.status = "failed"
            res.reason = f"文件损坏或格式异常：{e}"
            return res
        finally:
            if tmp_path:
                try:
                    os.unlink(tmp_path)
                except OSError:
                    pass

    res.output_path = final
    res.output_rel_path = final_rel
    res.title = tags["title"]
    res.artist = ", ".join(str(a) for a in tags["artists"])
    res.album = tags["album"]
    res.cover = header.cover

    if write_tags and not res.special:
        try:
            if fmt == "flac":
                write_flac_tags(final, tags, header.cover)
            elif fmt == "mp3":
                write_mp3_tags(final, tags, header.cover)
        except Exception as e:
            res.status = "partial"
            res.reason = f"标签写入失败：{e}"

    if embed_lyrics and not res.special and fmt in ("flac", "mp3"):
        _maybe_embed_lyrics(src, final, fmt, res, lyrics_mode,
                            header.metadata.get("musicId"))

    if res.special and not res.reason:
        res.reason = "特殊格式（如全景声），已原样导出"
    return res
