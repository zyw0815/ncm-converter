# core/naming.py
import os
import posixpath
from typing import Iterable, Optional

_ILLEGAL = '<>:"/\\|?*'
_FIELD_MAP = {"{标题}": "title", "{歌手}": "artists", "{专辑}": "album"}


def _sanitize(name: str) -> str:
    name = name.replace("..", "_")  # 防止路径注入
    for ch in _ILLEGAL:
        name = name.replace(ch, "_")
    name = name.strip() or "untitled"
    # macOS NAME_MAX = 255 字节；文件名过长会导致 Errno 63 (File name too long)
    # 保留 30 字节给扩展名（如 .flac、.lrc）和冲突后缀（如 " (999)"）
    LIMIT = 220
    if len(name.encode("utf-8")) > LIMIT:
        # 逐字符截断到 LIMIT 字节以内
        encoded = name.encode("utf-8")[:LIMIT]
        name = encoded.decode("utf-8", errors="ignore")
    return name


def render_name(template: str, tags: dict) -> str:
    parts = template.split("/")
    rendered = []
    for part in parts:
        text = part
        for token, key in _FIELD_MAP.items():
            value = tags.get(key, "")
            if isinstance(value, list):
                value = ", ".join(value)
            text = text.replace(token, str(value))
        rendered.append(_sanitize(text))
    return os.sep.join(rendered)


def resolve_conflict(path: str, policy: str):
    """返回最终写入路径；policy='skip' 且已存在时返回 None。"""
    if not os.path.exists(path):
        return path
    if policy == "skip":
        return None
    if policy == "overwrite":
        return path
    # rename: song.flac -> song (1).flac -> song (2).flac ...
    root, ext = os.path.splitext(path)
    for i in range(1, 1000):
        candidate = f"{root} ({i}){ext}"
        if not os.path.exists(candidate):
            return candidate
    raise OSError(f"重命名超过上限：{path}")


def _normalize_rel(path: str) -> str:
    """相对路径统一成 `/` 分隔（Android SAF 的命名空间与桌面 os.sep 无关）。"""
    return (path or "").replace("\\", "/")


def normalize_relative_dir(base_rel_dir: str) -> str:
    """规范化保留目录结构的前缀：'/' 分隔，去掉空段、'.' 与 '..'（防目录穿越）。"""
    if not base_rel_dir:
        return ""
    parts = []
    for part in str(base_rel_dir).replace("\\", "/").split("/"):
        if part in ("", ".") or part == "..":
            continue
        parts.append(part)
    return "/".join(parts)


def conflict_suffix_name(relative_path: str, index: int) -> str:
    """rename 冲突候选名（纯字符串函数）。

    index=0 返回原名；index>=1 在扩展名前追加 ` (index)`：
    conflict_suffix_name("song.flac", 1) == "song (1).flac"，与桌面规则一致。
    """
    name = _normalize_rel(relative_path)
    if index <= 0:
        return name
    root, ext = posixpath.splitext(name)
    return f"{root} ({index}){ext}"


def resolve_conflict_name(relative_path: str, policy: str,
                          existing_names: Iterable[str]) -> Optional[str]:
    """纯函数冲突决策：不访问文件系统，路径统一用 `/` 分隔。

    - 与 existing_names 不冲突时返回原名；
    - policy='skip' 且已存在返回 None；
    - policy='overwrite' 返回原名（调用方覆盖已有项）；
    - 其余（'rename'）与桌面规则一致：song.flac -> song (1).flac -> song (2).flac。
    """
    name = _normalize_rel(relative_path)
    existing = {_normalize_rel(item) for item in (existing_names or ())}
    if name not in existing:
        return name
    policy = (policy or "").lower()
    if policy == "skip":
        return None
    if policy == "overwrite":
        return name
    for i in range(1, 1000):
        candidate = conflict_suffix_name(name, i)
        if candidate not in existing:
            return candidate
    raise OSError(f"重命名超过上限：{name}")
