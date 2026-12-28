package com.ncmconverter.backend

import java.security.MessageDigest
import java.util.Locale

/**
 * Pure naming / path helpers shared by the backend. No Android or filesystem access, so all of
 * this is unit-testable on the JVM.
 *
 * Two different rules are used on purpose:
 *  - [sanitizeRelativeDir] / [sanitizeFileName]: *lenient* cleaning of names that come from the
 *    user's storage or from [SourceTrack] fields, so they can be used for the local staging
 *    directory and as a base directory in the output tree.
 *  - [normalizeRelativePath]: *strict* validation of paths returned by the Python bridge. Any
 *    absolute path, `.`/`..` component, empty component or control character is rejected, so a
 *    buggy bridge can never make the backend write outside the output tree.
 */
internal object FileNames {
    private const val SUPPORTED_AUDIO_EXT = "ncm,mp3,flac"
    private const val LYRICS_EXT = "lrc"
    private const val MAX_STEM_BYTES = 180
    private const val MAX_SAFE_DISPLAY_NAME_BYTES = 255

    /** Characters that desktop naming also replaces; never valid in a staged file name. */
    private const val ILLEGAL_NAME_CHARS = "<>:\"/\\|?*"

    fun extensionOf(name: String): String {
        val file = fileName(name)
        val idx = file.lastIndexOf('.')
        if (idx <= 0 || idx == file.length - 1) return ""
        return file.substring(idx + 1).lowercase(Locale.ROOT)
    }

    fun stemOf(name: String): String {
        val file = fileName(name)
        val idx = file.lastIndexOf('.')
        if (idx <= 0) return file
        return file.substring(0, idx)
    }

    /** Match core.title_sort: split only a filename fallback, never a tagged title. */
    fun filenameSortTitle(name: String): String {
        val stem = stemOf(name).trim()
        return stem.substringAfter(" - ").trim().ifEmpty { stem }
    }

    /** Insert the counter before the extension, leaving room for an optional .lrc sibling. */
    fun numberedPath(path: String, index: Int): String {
        val name = fileName(path)
        val stem = stemOf(name)
        val ext = name.removePrefix(stem)
        val suffix = " ($index)"
        val budget = MAX_SAFE_DISPLAY_NAME_BYTES - suffix.length - maxOf(4, ext.toByteArray().size)
        return join(parentDir(path), truncateUtf8(stem, budget) + suffix + ext)
    }

    /** Returns `ncm`, `mp3` or `flac` (lowercase) when [displayName] is a supported audio file. */
    fun supportedAudioExtension(displayName: String): String? {
        val ext = extensionOf(displayName)
        return when (ext) {
            "ncm", "mp3", "flac" -> ext
            else -> null
        }
    }

    fun isLyricName(name: String): Boolean = extensionOf(name) == LYRICS_EXT

    fun isSupportedAudioName(name: String): Boolean = supportedAudioExtension(name) != null

    /**
     * Lenient cleaning for [SourceTrack.relativeDir] / `baseRelDir`:
     * backslashes become `/`, empty, `.` and `..` components are dropped, control characters are
     * replaced and the result never starts with `/`. Components are joined with `/`.
     */
    fun sanitizeRelativeDir(raw: String): String {
        if (raw.isBlank()) return ""
        val parts = ArrayList<String>()
        for (part in raw.replace('\\', '/').split('/')) {
            var cleaned = part.trim()
            if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") continue
            cleaned = cleaned.map { if (it.code < 0x20 || it.code == 0x7F) '_' else it }
                .joinToString("")
            cleaned = truncateUtf8(cleaned, MAX_STEM_BYTES)
            if (cleaned.isNotEmpty() && cleaned != "." && cleaned != "..") parts.add(cleaned)
        }
        return parts.joinToString("/")
    }

    /**
     * Strict validation of a bridge-produced relative output path (`/` separated). Returns the
     * normalized path, or `null` when anything about it is unsafe.
     */
    fun normalizeRelativePath(raw: String): String? {
        if (raw.isEmpty()) return null
        val unified = raw.replace('\\', '/')
        if (unified.startsWith("/")) return null
        if (unified.endsWith("/")) return null
        val out = ArrayList<String>()
        for (part in unified.split('/')) {
            if (part.isEmpty() || part == "." || part == "..") return null
            if (part.any { it.code < 0x20 || it.code == 0x7F }) return null
            if (part.toByteArray(Charsets.UTF_8).size > MAX_SAFE_DISPLAY_NAME_BYTES) return null
            out.add(part)
        }
        return if (out.isEmpty()) null else out.joinToString("/")
    }

    /** True when a provider-reported display name can safely be turned into a relative path. */
    fun isSafeDisplayName(name: String): Boolean {
        if (name.isEmpty() || name == "." || name == "..") return false
        if (name.any { it == '/' || it == '\\' || it.code < 0x20 || it.code == 0x7F }) return false
        return name.toByteArray(Charsets.UTF_8).size <= MAX_SAFE_DISPLAY_NAME_BYTES
    }

    /**
     * Lenient cleaning for a source display name used as the staged input file name.
     * Path separators and illegal characters are replaced; leading/trailing whitespace and
     * trailing dots are removed; long names are byte-truncated while keeping the extension.
     */
    fun sanitizeFileName(raw: String, fallbackStem: String = "track"): String {
        val cleaned = buildString {
            for (ch in raw) {
                when {
                    ch == '/' || ch == '\\' || ch in ILLEGAL_NAME_CHARS -> append('_')
                    ch.code < 0x20 || ch.code == 0x7F -> append('_')
                    else -> append(ch)
                }
            }
        }.trim()
        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") return fallbackStem

        val dot = cleaned.lastIndexOf('.')
        val hasExtension = dot > 0 && dot < cleaned.length - 1 && cleaned.length - dot <= 17
        val rawStem = if (hasExtension) cleaned.substring(0, dot) else cleaned
        val extension = if (hasExtension) cleaned.substring(dot) else ""
        var stem = rawStem.trim().trimEnd('.', ' ')
        if (stem.isEmpty() || stem == "." || stem == "..") stem = fallbackStem
        stem = truncateUtf8(stem, MAX_STEM_BYTES)
        if (stem.isEmpty()) stem = fallbackStem
        return stem + extension
    }

    /** Staged sidecar name: same directory & same stem as the staged audio file. */
    fun lyricsStageName(audioStageName: String): String = stemOf(audioStageName) + ".lrc"

    /** Output sidecar path derived from the audio output path (`/` separated). */
    fun sidecarPathFor(audioRelPath: String): String {
        val dir = parentDir(audioRelPath)
        val name = fileName(audioRelPath)
        val lrcName = stemOf(name) + ".lrc"
        return if (dir.isEmpty()) lrcName else "$dir/$lrcName"
    }

    /** True when [sidecarRelPath] is the sibling `.lrc` of [audioRelPath] (same dir and stem). */
    fun isSidecarFor(audioRelPath: String, sidecarRelPath: String): Boolean {
        if (extensionOf(sidecarRelPath) != LYRICS_EXT) return false
        if (parentDir(audioRelPath) != parentDir(sidecarRelPath)) return false
        return stemOf(fileName(audioRelPath)) == stemOf(fileName(sidecarRelPath))
    }

    fun parentDir(relPath: String): String {
        val idx = relPath.lastIndexOf('/')
        return if (idx < 0) "" else relPath.substring(0, idx)
    }

    fun fileName(relPath: String): String = relPath.substringAfterLast('/')

    fun join(dir: String, name: String): String = if (dir.isEmpty()) name else "$dir/$name"

    /** `baseRelDir` request value: sanitized relative dir when preserving structure, else `""`. */
    fun baseRelDir(relativeDir: String, keepDirectoryStructure: Boolean): String =
        if (keepDirectoryStructure) sanitizeRelativeDir(relativeDir) else ""

    /**
     * Finds the `.lrc` whose stem matches [audioName] (case-insensitive), among [lrcNames].
     * The lexicographically smallest match wins, so the result is deterministic.
     */
    fun matchLrcByName(audioName: String, lrcNames: Collection<String>): String? {
        val wanted = stemOf(audioName).lowercase(Locale.ROOT)
        return lrcNames
            .asSequence()
            .filter { isLyricName(it) && stemOf(it).lowercase(Locale.ROOT) == wanted }
            .minOrNull()
    }

    /**
     * MIME type used when creating `.lrc` documents.
     *
     * Deliberately generic binary instead of `text/plain`: the real ExternalStorageProvider (SAF)
     * appends `.txt` to `text/plain` documents whose name does not end in `.txt`, turning
     * `song.lrc` into `song.lrc.txt` (verified on a real provider; it broke sidecar lyrics and
     * would break the `[id].lrc` skip rule). With `application/octet-stream` the provider keeps
     * the exact `.lrc` display name. MediaStore shows the same rule (probe on API 36).
     */
    const val MIME_LYRICS = "application/octet-stream"

    /** MIME type for a document created in the output tree. */
    fun mimeTypeFor(relativePath: String, format: String = ""): String {
        val ext = extensionOf(relativePath).ifEmpty { format.lowercase(Locale.ROOT) }
        return when (ext) {
            "flac" -> "audio/flac"
            "mp3" -> "audio/mpeg"
            "m4a", "mp4" -> "audio/mp4"
            "ogg", "oga" -> "audio/ogg"
            "wav" -> "audio/wav"
            "lrc" -> MIME_LYRICS
            else -> "application/octet-stream"
        }
    }

    /** Truncates [value] so its UTF-8 encoding is at most [maxBytes], never splitting a code point. */
    fun truncateUtf8(value: String, maxBytes: Int): String {
        if (maxBytes <= 0) return ""
        if (value.toByteArray(Charsets.UTF_8).size <= maxBytes) return value
        val out = StringBuilder()
        var used = 0
        var i = 0
        while (i < value.length) {
            val cp = value.codePointAt(i)
            val chars = Character.charCount(cp)
            val bytes = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8).size
            if (used + bytes > maxBytes) break
            out.appendCodePoint(cp)
            used += bytes
            i += chars
        }
        return out.toString()
    }

    /** Stable track id: SHA-256 hex of the URI string. */
    fun trackIdFor(uri: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { b -> "%02x".format(b) }
    }
}
