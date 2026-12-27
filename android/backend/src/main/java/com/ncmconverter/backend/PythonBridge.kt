package com.ncmconverter.backend

import android.content.Context
import com.chaquo.python.PyObject
import com.chaquo.python.Python
import com.chaquo.python.android.AndroidPlatform

/**
 * The two Python entry points defined by `android/backend/src/main/python/ncm_bridge.py`.
 * Transport / initialisation errors are allowed to propagate as exceptions; [ConversionEngine]
 * and [TrackPreviewLoader] catch them and turn them into failed results / fallback previews.
 */
internal interface NcmBridge {
    fun previewNcm(path: String, coverOut: String): String
    fun convert(requestJson: String): String
}

/** Starts Chaquopy Python once per process, from any caller thread. */
internal object PythonRuntime {
    @Synchronized
    fun ensureStarted(context: Context) {
        if (Python.isStarted()) return
        val appContext = context.applicationContext ?: context
        Python.start(AndroidPlatform(appContext))
    }
}

/** [NcmBridge] implementation backed by Chaquopy's `ncm_bridge` module. */
internal class ChaquopyBridge(private val context: Context) : NcmBridge {
    override fun previewNcm(path: String, coverOut: String): String =
        call("preview_ncm", path, coverOut)

    override fun convert(requestJson: String): String =
        call("convert", requestJson)

    private fun call(function: String, vararg args: Any): String {
        PythonRuntime.ensureStarted(context)
        val module: PyObject = Python.getInstance().getModule(MODULE_NAME)
        val result: PyObject = module.callAttr(function, *args)
        return result.toJava(String::class.java)
    }

    companion object {
        const val MODULE_NAME = "ncm_bridge"
    }
}
