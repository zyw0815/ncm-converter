package com.ncmconverter.backend

import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets

/** A WAV transcode failure with a readable, user-facing message. */
internal class WavTranscodeException(message: String, cause: Throwable? = null) : Exception(message, cause)

/** Turns one local FLAC/MP3 file into a real 16-bit PCM RIFF/WAVE file. */
internal interface WavTranscoder {
    /**
     * Decodes [source] and writes a complete PCM WAV to [target]. On any failure throws a
     * [WavTranscodeException] with a readable message and leaves no [target] file behind.
     */
    fun transcode(source: File, target: File)
}

/** Facts read back from a RIFF/WAVE file. */
internal data class WavInfo(
    val sampleRate: Int,
    val channels: Int,
    val bitsPerSample: Int,
    val audioFormat: Int,
    val dataBytes: Long,
) {
    val frames: Long get() = if (bitsPerSample > 0 && channels > 0) dataBytes / (bitsPerSample / 8 * channels) else 0L
    val durationMs: Long get() = if (sampleRate > 0) frames * 1000L / sampleRate else 0L
}

/**
 * Pure WAV header helpers (no Android dependencies, JVM-testable): used by the decoder to patch
 * the RIFF sizes after streaming PCM and by tests to verify the produced file.
 */
internal object WavFiles {
    const val HEADER_BYTES = 44

    /** Writes a 44-byte PCM header placeholder; returns the stream positioned after the header. */
    fun writePlaceholderHeader(out: FileOutputStream, sampleRate: Int, channels: Int) {
        val header = ByteArray(HEADER_BYTES)
        putAscii(header, 0, "RIFF")
        putAscii(header, 8, "WAVE")
        putAscii(header, 12, "fmt ")
        putIntLe(header, 16, 16)
        putShortLe(header, 20, 1) // PCM
        putShortLe(header, 22, channels)
        putIntLe(header, 24, sampleRate)
        putIntLe(header, 28, sampleRate * channels * 2)
        putShortLe(header, 32, channels * 2)
        putShortLe(header, 34, 16)
        putAscii(header, 36, "data")
        out.write(header)
    }

    /** Patches the RIFF chunk size and data size of a placeholder header written above. */
    fun patchHeader(target: File, dataBytes: Long): Boolean {
        if (dataBytes <= 0L || dataBytes > 0xFFFFFFFFL - 36L) return false
        return try {
            RandomAccessFile(target, "rw").use { raf ->
                raf.seek(4)
                raf.write(intLe((36L + dataBytes).toInt()))
                raf.seek(40)
                raf.write(intLe(dataBytes.toInt()))
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Parses a RIFF/WAVE file strictly enough to prove it is a playable PCM WAV: RIFF/WAVE magic,
     * `fmt ` chunk with PCM format, 16-bit samples, positive channels/sample rate, and a `data`
     * chunk with non-zero samples fully contained in the file. Returns `null` otherwise.
     */
    fun inspect(file: File): WavInfo? {
        if (!file.isFile) return null
        val length = file.length()
        if (length < HEADER_BYTES) return null
        return try {
            RandomAccessFile(file, "r").use { raf ->
                val head = ByteArray(12)
                raf.readFully(head)
                if (String(head, 0, 4, StandardCharsets.US_ASCII) != "RIFF") return null
                if (String(head, 8, 4, StandardCharsets.US_ASCII) != "WAVE") return null
                var audioFormat = -1
                var channels = -1
                var sampleRate = -1
                var bits = -1
                var dataBytes = -1L
                val chunkHeader = ByteArray(8)
                while (raf.filePointer + 8 <= length) {
                    raf.readFully(chunkHeader)
                    val id = String(chunkHeader, 0, 4, StandardCharsets.US_ASCII)
                    val size = intFromLe(chunkHeader, 4).toLong() and 0xFFFFFFFFL
                    val dataStart = raf.filePointer
                    if (id == "fmt ") {
                        if (size < 16 || dataStart + size > length) return null
                        val fmt = ByteArray(size.toInt())
                        raf.readFully(fmt)
                        audioFormat = shortFromLe(fmt, 0)
                        channels = shortFromLe(fmt, 2)
                        sampleRate = intFromLe(fmt, 4)
                        bits = shortFromLe(fmt, 14)
                    } else if (id == "data") {
                        if (dataStart + size > length) return null
                        dataBytes = size
                        raf.seek(dataStart + size)
                    } else {
                        raf.seek(dataStart + size)
                    }
                    if (size % 2L == 1L && raf.filePointer < length) raf.seek(raf.filePointer + 1)
                }
                if (audioFormat != 1 || channels <= 0 || sampleRate <= 0 || bits != 16) return null
                if (dataBytes <= 0L) return null
                WavInfo(sampleRate, channels, bits, audioFormat, dataBytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun putAscii(target: ByteArray, offset: Int, text: String) {
        val bytes = text.toByteArray(StandardCharsets.US_ASCII)
        System.arraycopy(bytes, 0, target, offset, bytes.size)
    }

    private fun putShortLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
    }

    private fun putIntLe(target: ByteArray, offset: Int, value: Int) {
        target[offset] = (value and 0xFF).toByte()
        target[offset + 1] = ((value shr 8) and 0xFF).toByte()
        target[offset + 2] = ((value shr 16) and 0xFF).toByte()
        target[offset + 3] = ((value shr 24) and 0xFF).toByte()
    }

    private fun intLe(value: Int): ByteArray = ByteArray(4) { i -> ((value shr (8 * i)) and 0xFF).toByte() }

    private fun intFromLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 8) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 3].toInt() and 0xFF) shl 24)

    private fun shortFromLe(bytes: ByteArray, offset: Int): Int =
        (bytes[offset].toInt() and 0xFF) or ((bytes[offset + 1].toInt() and 0xFF) shl 8)
}

/**
 * Converts the PCM encodings MediaCodec decoders may emit into 16-bit signed little-endian PCM.
 * Samples are independent, so the converter works on complete samples and the streaming layer
 * keeps any trailing partial sample for the next output buffer.
 */
internal object Pcm16Converter {
    // AudioFormat / MediaFormat PCM encoding constants (numeric, so no API-level lint issues for
    // constants added in API 31 while minSdk is 26).
    const val ENCODING_PCM_16BIT = 2
    const val ENCODING_PCM_8BIT = 3
    const val ENCODING_PCM_FLOAT = 4
    const val ENCODING_PCM_24BIT_PACKED = 21
    const val ENCODING_PCM_32BIT = 22

    /** Bytes per sample for [encoding], or -1 when the encoding is not supported. */
    fun bytesPerSample(encoding: Int): Int = when (encoding) {
        ENCODING_PCM_16BIT -> 2
        ENCODING_PCM_8BIT -> 1
        ENCODING_PCM_FLOAT -> 4
        ENCODING_PCM_24BIT_PACKED -> 3
        ENCODING_PCM_32BIT -> 4
        else -> -1
    }

    /**
     * Converts [length] bytes of [data] (at [offset]) from [encoding] into 16-bit LE PCM.
     * The byte count is rounded down to whole samples; callers pass only whole samples.
     */
    fun convert(encoding: Int, data: ByteArray, offset: Int = 0, length: Int = data.size - offset): ByteArray {
        val bps = bytesPerSample(encoding)
        if (bps < 0) {
            throw WavTranscodeException("无法解码为 WAV：不支持的 PCM 编码（$encoding）")
        }
        val samples = length / bps
        if (encoding == ENCODING_PCM_16BIT) {
            return data.copyOfRange(offset, offset + samples * 2)
        }
        val out = ByteArray(samples * 2)
        var p = offset
        var q = 0
        for (i in 0 until samples) {
            val sample: Int = when (encoding) {
                ENCODING_PCM_8BIT -> ((data[p].toInt() and 0xFF) - 128) shl 8
                ENCODING_PCM_FLOAT -> {
                    val bits = (data[p].toInt() and 0xFF) or
                        ((data[p + 1].toInt() and 0xFF) shl 8) or
                        ((data[p + 2].toInt() and 0xFF) shl 16) or
                        ((data[p + 3].toInt() and 0xFF) shl 24)
                    val f = Float.fromBits(bits)
                    val v = if (f.isNaN()) 0f else f.coerceIn(-1f, 1f)
                    Math.round(v * 32767f).coerceIn(-32768, 32767)
                }
                ENCODING_PCM_24BIT_PACKED -> {
                    val raw = (data[p].toInt() and 0xFF) or
                        ((data[p + 1].toInt() and 0xFF) shl 8) or
                        ((data[p + 2].toInt() and 0xFF) shl 16)
                    val signed = if (raw and 0x800000 != 0) raw or -0x1000000 else raw
                    (signed shr 8).coerceIn(-32768, 32767)
                }
                ENCODING_PCM_32BIT -> {
                    val raw = (data[p].toInt() and 0xFF) or
                        ((data[p + 1].toInt() and 0xFF) shl 8) or
                        ((data[p + 2].toInt() and 0xFF) shl 16) or
                        ((data[p + 3].toInt() and 0xFF) shl 24)
                    (raw shr 16).coerceIn(-32768, 32767)
                }
                else -> 0
            }
            out[q] = (sample and 0xFF).toByte()
            out[q + 1] = ((sample shr 8) and 0xFF).toByte()
            p += bps
            q += 2
        }
        return out
    }
}

/**
 * Production [WavTranscoder]: `MediaExtractor` + `MediaCodec` decode the local FLAC/MP3 into PCM
 * and stream it into a 16-bit PCM RIFF/WAVE file. No ffmpeg and no network are involved.
 *
 * Supported decoder output encodings: 16-bit PCM, 8-bit PCM, float PCM, 24-bit packed PCM and
 * 32-bit PCM (the last four are converted to 16-bit). Any other `KEY_PCM_ENCODING` fails with a
 * readable message. The WAV keeps the decoder's sample rate and channel count.
 *
 * Failure guarantees: on any error the partially written target is deleted and a
 * [WavTranscodeException] with a readable reason is thrown.
 */
internal class MediaCodecWavTranscoder : WavTranscoder {

    override fun transcode(source: File, target: File) {
        if (!source.isFile) {
            throw WavTranscodeException("无法解码为 WAV：源音频文件不存在（${source.name}）")
        }
        target.parentFile?.mkdirs()
        if (target.exists()) runCatching { target.delete() }
        var extractor: MediaExtractor? = null
        var codec: MediaCodec? = null
        var out: FileOutputStream? = null
        var completed = false
        try {
            extractor = MediaExtractor()
            try {
                extractor.setDataSource(source.absolutePath)
            } catch (e: Exception) {
                throw WavTranscodeException("无法解码为 WAV：无法读取源音频（${describe(e)}）", e)
            }
            val trackIndex = findAudioTrack(extractor)
            if (trackIndex < 0) {
                throw WavTranscodeException("无法解码为 WAV：源文件不包含音频轨道")
            }
            extractor.selectTrack(trackIndex)
            val inputFormat = try {
                extractor.getTrackFormat(trackIndex)
            } catch (e: Exception) {
                throw WavTranscodeException("无法解码为 WAV：无法读取音频格式（${describe(e)}）", e)
            }
            val mime = inputFormat.getString(MediaFormat.KEY_MIME)
                ?: throw WavTranscodeException("无法解码为 WAV：音频格式缺少 MIME 类型")
            codec = try {
                MediaCodec.createDecoderByType(mime).also { it.configure(inputFormat, null, null, 0); it.start() }
            } catch (e: Exception) {
                throw WavTranscodeException("无法解码为 WAV：设备不支持 $mime 解码（${describe(e)}）", e)
            }

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var idleRounds = 0
            var outputFormat: MediaFormat? = null
            var encoding = -1
            var dataBytes = 0L
            var carry = ByteArray(0)
            val pcmBuffer = java.io.ByteArrayOutputStream(64 * 1024)

            while (!outputDone) {
                if (!inputDone) {
                    val inIndex = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIndex >= 0) {
                        val inputBuffer = codec.getInputBuffer(inIndex)
                            ?: throw WavTranscodeException("无法解码为 WAV：解码器未提供输入缓冲区")
                        val sampleSize = extractor.readSampleData(inputBuffer, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIndex, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(inIndex, 0, sampleSize, extractor.sampleTime, 0)
                            extractor.advance()
                        }
                        idleRounds = 0
                    }
                }
                val outIndex = codec.dequeueOutputBuffer(info, TIMEOUT_US)
                when {
                    outIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                        idleRounds++
                        if (idleRounds > MAX_IDLE_ROUNDS) {
                            throw WavTranscodeException("无法解码为 WAV：解码超时，源文件可能已损坏")
                        }
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        outputFormat = codec.outputFormat
                        idleRounds = 0
                    }
                    outIndex == MediaCodec.INFO_OUTPUT_BUFFERS_CHANGED -> idleRounds = 0
                    outIndex >= 0 -> {
                        idleRounds = 0
                        val format = outputFormat ?: codec.outputFormat.also { outputFormat = it }
                        val outBuffer = codec.getOutputBuffer(outIndex)
                            ?: throw WavTranscodeException("无法解码为 WAV：解码器未提供输出缓冲区")
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        if (!config && info.size > 0) {
                            if (encoding < 0) {
                                encoding = pcmEncoding(format)
                                if (Pcm16Converter.bytesPerSample(encoding) < 0) {
                                    throw WavTranscodeException(
                                        "无法解码为 WAV：不支持的 PCM 输出编码（$encoding）"
                                    )
                                }
                                val sampleRate = format.intOr(MediaFormat.KEY_SAMPLE_RATE, 0)
                                val channels = format.intOr(MediaFormat.KEY_CHANNEL_COUNT, 0)
                                if (sampleRate <= 0 || channels <= 0) {
                                    throw WavTranscodeException("无法解码为 WAV：解码器未给出采样率或声道数")
                                }
                                out = FileOutputStream(target).also { stream ->
                                    WavFiles.writePlaceholderHeader(stream, sampleRate, channels)
                                }
                            }
                            val bps = Pcm16Converter.bytesPerSample(encoding)
                            val chunk = ByteArray(info.size)
                            outBuffer.position(info.offset)
                            outBuffer.limit(info.offset + info.size)
                            outBuffer.get(chunk)
                            val combined = if (carry.isEmpty()) chunk else carry + chunk
                            val usable = (combined.size / bps) * bps
                            carry = if (usable < combined.size) combined.copyOfRange(usable, combined.size) else ByteArray(0)
                            if (usable > 0) {
                                val pcm = Pcm16Converter.convert(encoding, combined, 0, usable)
                                pcmBuffer.write(pcm)
                                if (pcmBuffer.size() >= FLUSH_BYTES) {
                                    out!!.write(pcmBuffer.toByteArray())
                                    dataBytes += pcmBuffer.size()
                                    pcmBuffer.reset()
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                    else -> throw WavTranscodeException("无法解码为 WAV：解码器返回错误（$outIndex）")
                }
            }
            if (out == null || dataBytes + pcmBuffer.size() <= 0L) {
                throw WavTranscodeException("无法解码为 WAV：未解码出任何音频数据")
            }
            if (pcmBuffer.size() > 0) {
                out.write(pcmBuffer.toByteArray())
                dataBytes += pcmBuffer.size()
                pcmBuffer.reset()
            }
            out.flush()
            out.close()
            out = null
            if (!WavFiles.patchHeader(target, dataBytes)) {
                throw WavTranscodeException("无法解码为 WAV：输出超过 WAV 大小上限或无法写入文件头")
            }
            val inspected = WavFiles.inspect(target)
                ?: throw WavTranscodeException("无法解码为 WAV：生成的 WAV 文件校验失败")
            if (inspected.dataBytes <= 0L) {
                throw WavTranscodeException("无法解码为 WAV：未解码出任何音频数据")
            }
            completed = true
        } catch (e: WavTranscodeException) {
            throw e
        } catch (e: Exception) {
            throw WavTranscodeException("无法解码为 WAV：${describe(e)}", e)
        } finally {
            runCatching { out?.close() }
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            runCatching { extractor?.release() }
            if (!completed) runCatching { target.delete() }
        }
    }

    private fun findAudioTrack(extractor: MediaExtractor): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith("audio/")) return i
        }
        return -1
    }

    private fun pcmEncoding(format: MediaFormat): Int =
        if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
            runCatching { format.getInteger(MediaFormat.KEY_PCM_ENCODING) }
                .getOrDefault(Pcm16Converter.ENCODING_PCM_16BIT)
        } else {
            Pcm16Converter.ENCODING_PCM_16BIT
        }

    private fun MediaFormat.intOr(key: String, fallback: Int): Int =
        if (containsKey(key)) runCatching { getInteger(key) }.getOrDefault(fallback) else fallback

    private fun describe(t: Throwable): String =
        t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    internal companion object {
        const val TIMEOUT_US = 10_000L
        const val MAX_IDLE_ROUNDS = 1000
        const val FLUSH_BYTES = 64 * 1024
    }
}
