package com.ncmconverter.backend

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import java.io.File
import java.util.Base64

/** Shared helpers for instrumented tests: synthetic fixtures and small assertions. */
internal object Fixtures {
    const val NCM_FLAC = "song_flac.ncm.b64.txt"
    const val NCM_MP3 = "song_mp3.ncm.b64.txt"
    const val SRC_FLAC = "src.flac.b64.txt"
    const val SRC_MP3 = "src.mp3.b64.txt"
    // Input written next to a staged NCM; core.lyrics.parse_lrc keeps time-tagged lines and drops
    // blank lines / trailing whitespace, so the sidecar written by the bridge has no trailing "\n".
    const val LRC_TEXT = "[00:00.00]测试歌词\n[00:01.00]第二行\n"
    const val LRC_SIDECAR_TEXT = "[00:00.00]测试歌词\n[00:01.00]第二行"

    // Expected names for the synthetic fixtures (metadata: 夜曲/周杰伦,方文山/十一月的萧邦; 晴天/周杰伦/叶惠美).
    const val FLAC_TITLE = "夜曲"
    const val FLAC_ALBUM = "十一月的萧邦"
    const val FLAC_OUTPUT_NAME = "周杰伦, 方文山 - 夜曲.flac"
    const val MP3_TITLE = "晴天"
    const val MP3_ALBUM = "叶惠美"
    const val MP3_OUTPUT_NAME = "周杰伦 - 晴天.mp3"

    fun context(): Context = ApplicationProvider.getApplicationContext()

    fun newWorkDir(context: Context): File {
        val dir = File(context.cacheDir, "instrumented-fixtures")
        dir.deleteRecursively()
        dir.mkdirs()
        return dir
    }

    /** Decodes a base64 asset (synthetic audio fixtures are stored as `.b64.txt`, never as media). */
    fun decodeAsset(context: Context, asset: String, target: File): File {
        val b64 = context.assets.open(asset).use { it.readBytes().toString(Charsets.UTF_8) }
        val bytes = Base64.getMimeDecoder().decode(b64)
        target.parentFile?.mkdirs()
        target.writeBytes(bytes)
        return target
    }

    fun bytesOfAsset(context: Context, asset: String): ByteArray =
        Base64.getMimeDecoder().decode(context.assets.open(asset).use { it.readBytes() })

    fun backend(): NcmBackend = NcmBackend.getInstance(context())

    fun backendCacheDir(context: Context): File = File(context.cacheDir, "ncm-backend")

    fun leftoverJobs(context: Context): List<File> =
        backendCacheDir(context).listFiles().orEmpty()
            .filter { it.name.startsWith("convert-") || it.name.startsWith("preview-") }

    fun assertNoLeftoverJobs(context: Context) {
        val leftovers = leftoverJobs(context)
        if (leftovers.isNotEmpty()) throw AssertionError("leftover cache job dirs: $leftovers")
    }

    fun trackFor(file: File, id: String = "track-${file.name}"): SourceTrack =
        SourceTrack(id = id, uri = Uri.fromFile(file), displayName = file.name, sizeBytes = file.length())
}
