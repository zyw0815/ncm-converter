package com.ncmconverter.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.runtime.Composable
import androidx.compose.runtime.produceState
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

object CoverUtil {
    /** Only visible LazyColumn rows and the open details sheet own a decoded bitmap. */
    @Composable
    fun rememberCover(bytes: ByteArray?, maxEdge: Int = 160): ImageBitmap? {
        if (bytes == null || bytes.isEmpty()) return null
        return produceState<ImageBitmap?>(null, bytes, maxEdge) {
            value = null
            value = withContext(Dispatchers.Default) { decode(bytes, maxEdge)?.asImageBitmap() }
        }.value
    }

    private fun decode(bytes: ByteArray, maxEdge: Int): Bitmap? {
        return runCatching {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            val longest = maxOf(bounds.outWidth, bounds.outHeight)
            if (longest <= 0 || maxEdge <= 0) return null
            var sample = 1
            while (longest / sample / 2 >= maxEdge) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return null
            val edge = maxOf(decoded.width, decoded.height)
            if (edge <= maxEdge) return decoded
            val scaled = Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * maxEdge / edge).coerceAtLeast(1),
                (decoded.height * maxEdge / edge).coerceAtLeast(1),
                true,
            )
            if (scaled !== decoded) decoded.recycle()
            scaled
        }.getOrNull()
    }

    fun thumbnailBase64(bytes: ByteArray?): String? {
        val thumbnail = decode(bytes ?: return null, 96) ?: return null
        return try {
            val out = ByteArrayOutputStream()
            if (!thumbnail.compress(Bitmap.CompressFormat.JPEG, 72, out)) return null
            Base64.encodeToString(out.toByteArray(), Base64.NO_WRAP)
        } finally {
            thumbnail.recycle()
        }
    }

    fun decodeBase64(base64: String?): ImageBitmap? {
        if (base64.isNullOrEmpty()) return null
        return runCatching { decode(Base64.decode(base64, Base64.NO_WRAP), 96)?.asImageBitmap() }.getOrNull()
    }
}
