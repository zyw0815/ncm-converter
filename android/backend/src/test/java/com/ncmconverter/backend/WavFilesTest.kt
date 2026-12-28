package com.ncmconverter.backend

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream

/** Pure JVM tests for the WAV header helpers and PCM → 16-bit conversion (no Android codec). */
class WavFilesTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun writeSyntheticWav(
        channels: Int = 2,
        sampleRate: Int = 44100,
        pcm: ByteArray = byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0),
        patch: Boolean = true,
    ): File {
        val file = File(temp.root, "test-${System.nanoTime()}.wav")
        FileOutputStream(file).use { out ->
            WavFiles.writePlaceholderHeader(out, sampleRate, channels)
            out.write(pcm)
        }
        if (patch) assertTrue(WavFiles.patchHeader(file, pcm.size.toLong()))
        return file
    }

    @Test
    fun placeholderHeader_plusPatch_producesPlayablePcmWav() {
        val pcm = byteArrayOf(1, 0, 2, 0, 3, 0, 4, 0)
        val file = writeSyntheticWav(channels = 2, sampleRate = 48000, pcm = pcm)
        assertEquals((WavFiles.HEADER_BYTES + pcm.size).toLong(), file.length())
        val info = WavFiles.inspect(file)
        assertNotNull(info)
        info!!
        assertEquals(48000, info.sampleRate)
        assertEquals(2, info.channels)
        assertEquals(16, info.bitsPerSample)
        assertEquals(1, info.audioFormat)
        assertEquals(pcm.size.toLong(), info.dataBytes)
        assertEquals(2L, info.frames)
        assertEquals(0L, info.durationMs) // 2 frames at 48 kHz < 1 ms

        // Header fields read back directly.
        val bytes = file.readBytes()
        assertEquals("RIFF", String(bytes, 0, 4, Charsets.US_ASCII))
        assertEquals("WAVE", String(bytes, 8, 4, Charsets.US_ASCII))
        assertEquals("fmt ", String(bytes, 12, 4, Charsets.US_ASCII))
        assertEquals("data", String(bytes, 36, 4, Charsets.US_ASCII))
        val riffSize = leInt(bytes, 4)
        assertEquals(36 + pcm.size, riffSize)
        val dataSize = leInt(bytes, 40)
        assertEquals(pcm.size, dataSize)
        assertArrayEquals(pcm, bytes.copyOfRange(44, 44 + pcm.size))
    }

    @Test
    fun durationIsComputedFromFramesAndRate() {
        val pcm = ByteArray(44100 * 2 * 2) // 1 second stereo 16-bit
        val file = writeSyntheticWav(channels = 2, sampleRate = 44100, pcm = pcm)
        val info = WavFiles.inspect(file)!!
        assertEquals(44100L, info.frames)
        assertEquals(1000L, info.durationMs)
    }

    @Test
    fun patchHeader_refusesEmptyOrOversizedData() {
        val file = writeSyntheticWav(patch = false)
        assertTrue(!WavFiles.patchHeader(file, 0))
        assertTrue(!WavFiles.patchHeader(file, 0xFFFFFFFFL))
    }

    @Test
    fun inspect_rejectsNonWavAndBrokenFiles() {
        val notRiff = File(temp.root, "not-riff.wav").apply { writeBytes("ID3\u0004hello".toByteArray()) }
        assertNull(WavFiles.inspect(notRiff))
        val short = File(temp.root, "short.wav").apply { writeBytes(ByteArray(10)) }
        assertNull(WavFiles.inspect(short))
        assertNull(WavFiles.inspect(File(temp.root, "missing.wav")))

        val unpatched = writeSyntheticWav(patch = false)
        assertNull("zero data size must be rejected", WavFiles.inspect(unpatched))

        val truncated = writeSyntheticWav()
        val bytes = truncated.readBytes()
        truncated.writeBytes(bytes.copyOfRange(0, bytes.size - 2))
        assertNull("data chunk larger than file must be rejected", WavFiles.inspect(truncated))

        val badFormat = writeSyntheticWav()
        val fmtBytes = badFormat.readBytes()
        fmtBytes[20] = 3 // IEEE float, not PCM
        badFormat.writeBytes(fmtBytes)
        assertNull(WavFiles.inspect(badFormat))
    }

    @Test
    fun pcm16Converter_passesThrough16BitLittleEndian() {
        val data = byteArrayOf(0x34, 0x12, 0xFF.toByte(), 0x7F, 0x00, 0x80.toByte())
        assertArrayEquals(
            data,
            Pcm16Converter.convert(Pcm16Converter.ENCODING_PCM_16BIT, data),
        )
    }

    @Test
    fun pcm16Converter_converts8BitUnsigned() {
        // Unsigned 8-bit 0 -> -32768, 128 -> 0, 255 -> 32512.
        val data = byteArrayOf(0, 128.toByte(), 0xFF.toByte())
        assertArrayEquals(
            byteArrayOf(0x00, 0x80.toByte(), 0x00, 0x00, 0x00, 0x7F),
            Pcm16Converter.convert(Pcm16Converter.ENCODING_PCM_8BIT, data),
        )
    }

    @Test
    fun pcm16Converter_convertsFloatSamples() {
        fun floatBytes(vararg values: Float): ByteArray {
            val out = ByteArray(values.size * 4)
            for ((i, v) in values.withIndex()) {
                val bits = java.lang.Float.floatToIntBits(v)
                out[i * 4] = (bits and 0xFF).toByte()
                out[i * 4 + 1] = ((bits shr 8) and 0xFF).toByte()
                out[i * 4 + 2] = ((bits shr 16) and 0xFF).toByte()
                out[i * 4 + 3] = ((bits shr 24) and 0xFF).toByte()
            }
            return out
        }
        val data = floatBytes(1.0f, -1.0f, 0.0f, 2.0f, -2.0f, Float.NaN)
        assertArrayEquals(
            byteArrayOf(
                0xFF.toByte(), 0x7F, // 32767
                0x01, 0x80.toByte(), // -32767
                0x00, 0x00, // 0
                0xFF.toByte(), 0x7F, // clamped to +1.0 -> 32767
                0x01, 0x80.toByte(), // clamped to -1.0 -> -32767
                0x00, 0x00, // NaN -> 0
            ),
            Pcm16Converter.convert(Pcm16Converter.ENCODING_PCM_FLOAT, data),
        )
    }

    @Test
    fun pcm16Converter_converts24BitPackedSamples() {
        // 0x800000 (-8388608) -> -32768; 0x7FFFFF -> 32767; +256 -> 1; -1 -> -1.
        val data = byteArrayOf(
            0x00, 0x00, 0x80.toByte(),
            0xFF.toByte(), 0xFF.toByte(), 0x7F,
            0x00, 0x01, 0x00,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        )
        assertArrayEquals(
            byteArrayOf(
                0x00, 0x80.toByte(),
                0xFF.toByte(), 0x7F,
                0x01, 0x00,
                0xFF.toByte(), 0xFF.toByte(),
            ),
            Pcm16Converter.convert(Pcm16Converter.ENCODING_PCM_24BIT_PACKED, data),
        )
    }

    @Test
    fun pcm16Converter_converts32BitSamples() {
        // 0x7FFFFFFF -> 32767; 0x80000000 -> -32768; 0x00010000 -> 1; -1 -> -1.
        val data = byteArrayOf(
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0x7F,
            0x00, 0x00, 0x00, 0x80.toByte(),
            0x00, 0x00, 0x01, 0x00,
            0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte(),
        )
        assertArrayEquals(
            byteArrayOf(
                0xFF.toByte(), 0x7F,
                0x00, 0x80.toByte(),
                0x01, 0x00,
                0xFF.toByte(), 0xFF.toByte(),
            ),
            Pcm16Converter.convert(Pcm16Converter.ENCODING_PCM_32BIT, data),
        )
    }

    @Test
    fun pcm16Converter_unsupportedEncodingFailsExplicitly() {
        assertEquals(-1, Pcm16Converter.bytesPerSample(99))
        var thrown = false
        try {
            Pcm16Converter.convert(99, byteArrayOf(1, 2, 3, 4))
        } catch (e: WavTranscodeException) {
            thrown = true
            assertTrue(e.message!!.contains("不支持的 PCM 编码"))
        }
        assertTrue(thrown)
    }

    @Test
    fun pcm16Converter_supportsOffsetAndPartialSamples() {
        // Only whole samples are converted; a trailing partial sample is dropped by the caller
        // (the streaming layer keeps it as carry-over for the next buffer).
        val data = byteArrayOf(0x00, 0x7F, 0x00, 0x01) // sample 0x7F00=32512, then 0x0100=256
        assertArrayEquals(
            byteArrayOf(0x00, 0x7F),
            Pcm16Converter.convert(Pcm16Converter.ENCODING_PCM_16BIT, data, offset = 0, length = 3),
        )
        // With a non-zero offset the whole buffer is converted.
        assertArrayEquals(
            byteArrayOf(0x00, 0x01),
            Pcm16Converter.convert(Pcm16Converter.ENCODING_PCM_16BIT, data, offset = 2, length = 2),
        )
    }

    private fun leInt(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)
}
