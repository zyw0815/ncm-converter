package com.ncmconverter.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class FileNamesTest {

    @Test
    fun extensionOf_handlesCommonAndEdgeCases() {
        assertEquals("ncm", FileNames.extensionOf("Song.ncm"))
        assertEquals("ncm", FileNames.extensionOf("Song.NCM"))
        assertEquals("flac", FileNames.extensionOf("a.b.flac"))
        assertEquals("mp3", FileNames.extensionOf("dir.with.dot/Song.MP3"))
        assertEquals("", FileNames.extensionOf("noext"))
        assertEquals("", FileNames.extensionOf(".hidden"))
        assertEquals("", FileNames.extensionOf("trailing."))
    }

    @Test
    fun stemOf_keepsInnerDotsAndPaths() {
        assertEquals("Song", FileNames.stemOf("Song.ncm"))
        assertEquals("a.b", FileNames.stemOf("a.b.flac"))
        assertEquals(".hidden", FileNames.stemOf(".hidden"))
        assertEquals("noext", FileNames.stemOf("noext"))
        assertEquals("Song", FileNames.stemOf("path/Song.mp3"))
    }

    @Test
    fun supportedAudioExtension_onlyNcmMp3Flac() {
        assertEquals("ncm", FileNames.supportedAudioExtension("Song.NCM"))
        assertEquals("mp3", FileNames.supportedAudioExtension("song.mp3"))
        assertEquals("flac", FileNames.supportedAudioExtension("song.FLAC"))
        assertNull(FileNames.supportedAudioExtension("song.lrc"))
        assertNull(FileNames.supportedAudioExtension("song.wav"))
        assertNull(FileNames.supportedAudioExtension("song.ncm.bak"))
        assertNull(FileNames.supportedAudioExtension("song"))
    }

    @Test
    fun sanitizeRelativeDir_stripsTraversalAndNormalizesSeparators() {
        assertEquals("", FileNames.sanitizeRelativeDir(""))
        assertEquals("", FileNames.sanitizeRelativeDir("   "))
        assertEquals("", FileNames.sanitizeRelativeDir("/"))
        assertEquals("Music/Album", FileNames.sanitizeRelativeDir("/Music/Album/"))
        assertEquals("Album/Disc", FileNames.sanitizeRelativeDir("Album/./Disc"))
        assertEquals("etc", FileNames.sanitizeRelativeDir("../../etc"))
        assertEquals("", FileNames.sanitizeRelativeDir(".."))
        assertEquals("a/b/c", FileNames.sanitizeRelativeDir("a\\b\\c"))
        assertEquals("a/b", FileNames.sanitizeRelativeDir("a//b"))
        assertEquals("Album/Disc", FileNames.sanitizeRelativeDir("  Album  / Disc "))
        assertEquals("Alb_um", FileNames.sanitizeRelativeDir("Alb\u0001um"))
        assertEquals("a..b", FileNames.sanitizeRelativeDir("a..b"))
        assertEquals("", FileNames.sanitizeRelativeDir("/../.."))
    }

    @Test
    fun normalizeRelativePath_acceptsSafePaths() {
        assertEquals("Album/Disc/song.flac", FileNames.normalizeRelativePath("Album/Disc/song.flac"))
        assertEquals("song.flac", FileNames.normalizeRelativePath("song.flac"))
        assertEquals("Album/song (1).flac", FileNames.normalizeRelativePath("Album/song (1).flac"))
        assertEquals("Album/中文 歌名.flac", FileNames.normalizeRelativePath("Album/中文 歌名.flac"))
        assertEquals("a/b.flac", FileNames.normalizeRelativePath("a\\b.flac"))
    }

    @Test
    fun normalizeRelativePath_rejectsUnsafePaths() {
        assertNull(FileNames.normalizeRelativePath(""))
        assertNull(FileNames.normalizeRelativePath("/abs.flac"))
        assertNull(FileNames.normalizeRelativePath("../x.flac"))
        assertNull(FileNames.normalizeRelativePath("a/../b.flac"))
        assertNull(FileNames.normalizeRelativePath("..\\x.flac"))
        assertNull(FileNames.normalizeRelativePath("a//b.flac"))
        assertNull(FileNames.normalizeRelativePath("a/"))
        assertNull(FileNames.normalizeRelativePath("."))
        assertNull(FileNames.normalizeRelativePath(".."))
        assertNull(FileNames.normalizeRelativePath("Album/song\u0000.flac"))
        assertNull(FileNames.normalizeRelativePath("Album/song\n.flac"))
        assertNull(FileNames.normalizeRelativePath("a".repeat(256)))
        assertNotNull(FileNames.normalizeRelativePath("a".repeat(255)))
    }

    private fun assertNotNull(value: Any?) = assertTrue("expected non-null", value != null)

    @Test
    fun sanitizeFileName_keepsStagedFilesInsideTheInputDirectory() {
        assertEquals("Song.ncm", FileNames.sanitizeFileName("Song.ncm"))
        assertEquals("Song.ncm", FileNames.sanitizeFileName("  Song.ncm  "))
        assertEquals(".._.._evil.ncm", FileNames.sanitizeFileName("../../evil.ncm"))
        assertEquals("a_b_c.ncm", FileNames.sanitizeFileName("a/b\\c.ncm"))
        assertEquals("a_b_c_.flac", FileNames.sanitizeFileName("a:b*c?.flac"))
        assertEquals("track", FileNames.sanitizeFileName(""))
        assertEquals("track", FileNames.sanitizeFileName("."))
        assertEquals("track", FileNames.sanitizeFileName(".."))
        assertEquals("track-1", FileNames.sanitizeFileName("...", fallbackStem = "track-1"))
        assertEquals("a..b.ncm", FileNames.sanitizeFileName("a..b.ncm"))
        assertEquals("name", FileNames.sanitizeFileName("name."))
        // Extensions longer than 17 chars are treated as part of the stem.
        assertEquals("Song.abcdefghijklmnopqrstuvwxyz", FileNames.sanitizeFileName("Song.abcdefghijklmnopqrstuvwxyz"))
        // No path separator can survive, whatever the provider reported.
        assertFalse(FileNames.sanitizeFileName("a/b/c").contains('/'))
        assertFalse(FileNames.sanitizeFileName("a\\b\\c").contains('\\'))
    }

    @Test
    fun sanitizeFileName_truncatesLongUnicodeNamesPreservingExtension() {
        val longName = "长".repeat(100) + ".ncm"
        val sanitized = FileNames.sanitizeFileName(longName)
        assertTrue(sanitized.endsWith(".ncm"))
        assertTrue(sanitized.toByteArray(Charsets.UTF_8).size <= 184 + 4)
        assertTrue(sanitized.toByteArray(Charsets.UTF_8).size <= 255)
        assertFalse(sanitized.contains('/'))
    }

    @Test
    fun stagedLyricsShareDirectoryAndStemWithStagedAudio() {
        assertEquals("Song.lrc", FileNames.lyricsStageName("Song.ncm"))
        assertEquals("a.b.lrc", FileNames.lyricsStageName("a.b.flac"))
    }

    @Test
    fun sidecarPaths_areSiblingLrcFiles() {
        assertEquals("Album/Disc/song.lrc", FileNames.sidecarPathFor("Album/Disc/song.flac"))
        assertEquals("song.lrc", FileNames.sidecarPathFor("song.flac"))
        assertEquals("Album/song (1).lrc", FileNames.sidecarPathFor("Album/song (1).mp3"))
        assertEquals("Album/a.b.lrc", FileNames.sidecarPathFor("Album/a.b.flac"))
        assertTrue(FileNames.isSidecarFor("Album/Disc/song.flac", "Album/Disc/song.lrc"))
        assertFalse(FileNames.isSidecarFor("Album/Disc/song.flac", "Album/Disc/other.lrc"))
        assertFalse(FileNames.isSidecarFor("Album/Disc/song.flac", "Other/song.lrc"))
        assertFalse(FileNames.isSidecarFor("Album/Disc/song.flac", "Album/Disc/song.lrc.bak"))
        assertFalse(FileNames.isSidecarFor("Album/Song.flac", "Album/song.lrc"))
    }

    @Test
    fun parentFileNameAndJoin() {
        assertEquals("", FileNames.parentDir("a.flac"))
        assertEquals("A/B", FileNames.parentDir("A/B/c.flac"))
        assertEquals("c.flac", FileNames.fileName("A/B/c.flac"))
        assertEquals("x", FileNames.join("", "x"))
        assertEquals("A/x", FileNames.join("A", "x"))
    }

    @Test
    fun baseRelDir_respectsKeepDirectoryStructureAndSanitizes() {
        assertEquals("Album/Disc", FileNames.baseRelDir("Album/Disc", keepDirectoryStructure = true))
        assertEquals("Album/Disc", FileNames.baseRelDir("../Album/./Disc/", keepDirectoryStructure = true))
        assertEquals("", FileNames.baseRelDir("Album", keepDirectoryStructure = false))
        assertEquals("", FileNames.baseRelDir("", keepDirectoryStructure = true))
        assertEquals("", FileNames.baseRelDir("../../..", keepDirectoryStructure = true))
    }

    @Test
    fun matchLrcByName_isCaseInsensitiveAndDeterministic() {
        assertEquals("Song.LRC", FileNames.matchLrcByName("Song.ncm", listOf("Song.LRC", "Other.lrc")))
        assertEquals("SONG.lrc", FileNames.matchLrcByName("song.mp3", listOf("SONG.lrc")))
        assertEquals("a.b.lrc", FileNames.matchLrcByName("a.b.flac", listOf("a.b.lrc")))
        assertNull(FileNames.matchLrcByName("Song.ncm", listOf("Song.lrc.bak")))
        assertNull(FileNames.matchLrcByName("Song.ncm", emptyList()))
        assertEquals("Song.lrc", FileNames.matchLrcByName("song.ncm", listOf("song.lrc", "Song.lrc")))
    }

    @Test
    fun mimeTypes_byExtensionAndFormat() {
        assertEquals("audio/flac", FileNames.mimeTypeFor("Album/song.flac"))
        assertEquals("audio/mpeg", FileNames.mimeTypeFor("Album/song.mp3"))
        // Sidecar .lrc uses a generic binary MIME so real SAF providers keep the exact name
        // (text/plain gets ".txt" appended by ExternalStorageProvider).
        assertEquals("application/octet-stream", FileNames.mimeTypeFor("Album/song.lrc"))
        assertEquals("application/octet-stream", FileNames.MIME_LYRICS)
        assertEquals("audio/mp4", FileNames.mimeTypeFor("Album/song.m4a"))
        assertEquals("audio/ogg", FileNames.mimeTypeFor("Album/song.ogg"))
        assertEquals("audio/wav", FileNames.mimeTypeFor("Album/song.wav"))
        assertEquals("application/octet-stream", FileNames.mimeTypeFor("Album/song.bin"))
        assertEquals("audio/flac", FileNames.mimeTypeFor("Album/song", format = "flac"))
    }

    @Test
    fun truncateUtf8_neverSplitsCodePoints() {
        assertEquals("ab", FileNames.truncateUtf8("abc", 2))
        assertEquals("", FileNames.truncateUtf8("abc", 0))
        assertEquals("中", FileNames.truncateUtf8("中文", 4))
        assertEquals("中文", FileNames.truncateUtf8("中文", 6))
        assertEquals("", FileNames.truncateUtf8("😀", 3))
        assertEquals("😀", FileNames.truncateUtf8("😀", 4))
        assertEquals("abc", FileNames.truncateUtf8("abc", 10))
    }

    @Test
    fun trackId_isStableSha256OfUri() {
        val id = FileNames.trackIdFor("content://test/document/song.ncm")
        assertEquals(64, id.length)
        assertTrue(id.all { it in "0123456789abcdef" })
        assertEquals(id, FileNames.trackIdFor("content://test/document/song.ncm"))
        assertNotEquals(id, FileNames.trackIdFor("content://test/document/other.ncm"))
    }

    @Test
    fun isSafeDisplayName_rejectsSeparatorsAndControlChars() {
        assertTrue(FileNames.isSafeDisplayName("Song.ncm"))
        assertTrue(FileNames.isSafeDisplayName("周杰伦 - 夜曲.flac"))
        assertFalse(FileNames.isSafeDisplayName(""))
        assertFalse(FileNames.isSafeDisplayName("."))
        assertFalse(FileNames.isSafeDisplayName(".."))
        assertFalse(FileNames.isSafeDisplayName("a/b"))
        assertFalse(FileNames.isSafeDisplayName("a\\b"))
        assertFalse(FileNames.isSafeDisplayName("a\u0000b"))
        assertFalse(FileNames.isSafeDisplayName("a\nb"))
    }
}
