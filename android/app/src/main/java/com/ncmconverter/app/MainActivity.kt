package com.ncmconverter.app

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import com.ncmconverter.app.ui.AppRoot

/**
 * Single-activity host. Owns the SAF pickers (files, import folder, output folder) and applies
 * persistable URI permissions before handing results to the ViewModel.
 */
class MainActivity : ComponentActivity() {

    private val vm: AppViewModel by viewModels()
    private var outputTargetForPicker: OutputTarget = OutputTarget.SAVED

    /**
     * ACTION_OPEN_DOCUMENT for audio + paired `.lrc` files. Unlike
     * [ActivityResultContracts.OpenMultipleDocuments] this asks for write access too (needed by
     * "删除原文件") and starts in Download so fixtures/real files are easy to find.
     */
    private val pickFiles = registerForActivityResult(OpenAudioDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { persistFilePermission(it) }
            vm.importFileUris(uris)
        }
    }

    private val pickFolder = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            persistTreePermission(uri)
            vm.importTree(uri)
        }
    }

    private val pickOutputTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            persistTreePermission(uri)
            vm.onOutputTreePicked(uri, outputTargetForPicker)
        }
    }

    private val pickLyricsTree = registerForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            persistTreePermission(uri)
            vm.onLyricsTreePicked(uri)
        } else {
            vm.onLyricsTreePickCancelled()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Pick the window background/theme before the first frame so a persisted dark theme does
        // not flash white on cold start.
        val dark = AppPrefs(this).loadDark()
        setTheme(if (dark) R.style.Theme_NcmConverter_Dark else R.style.Theme_NcmConverter)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.auto(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
            window.isStatusBarContrastEnforced = false
        }
        setContent {
            AppRoot(
                vm = vm,
                onPickFiles = { launchSaf { pickFiles.launch(downloadDocumentUri()) } },
                onPickFolder = { launchSaf { pickFolder.launch(downloadDocumentUri()) } },
                onPickOutputTree = { target, initialTree ->
                    outputTargetForPicker = target
                    launchSaf { pickOutputTree.launch(initialTreeDocumentUri(initialTree)) }
                },
                onPickLyricsTree = { launchSaf { pickLyricsTree.launch(musicDocumentUri() ?: downloadDocumentUri()) } },
            )
        }
    }

    /**
     * Launches a SAF picker; devices without a documents UI (e.g. Android Test Device images)
     * throw ActivityNotFoundException synchronously — surface a toast instead of crashing.
     */
    private fun launchSaf(block: () -> Unit) {
        try {
            block()
        } catch (_: ActivityNotFoundException) {
            vm.onPickerUnavailable()
        }
    }

    /** Document URI for `Download` on the primary external storage, used as picker start location. */
    private fun downloadDocumentUri(): Uri? = runCatching {
        DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Download")
    }.getOrNull()

    /**
     * The tree picker starts at the current output folder (so re-selecting lands in the folder
     * already in use) and falls back to `Download`.
     */
    private fun initialTreeDocumentUri(treeUri: String?): Uri? {
        if (treeUri.isNullOrBlank()) return downloadDocumentUri()
        return runCatching {
            val uri = Uri.parse(treeUri)
            val docId = DocumentsContract.getTreeDocumentId(uri)
            DocumentsContract.buildDocumentUriUsingTree(uri, docId)
        }.getOrNull() ?: downloadDocumentUri()
    }

    /** Document URI for `Music` on the primary external storage (standalone lyrics destination). */
    private fun musicDocumentUri(): Uri? = runCatching {
        DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Music")
    }.getOrNull()

    private fun persistTreePermission(uri: Uri) {
        val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (!runCatching { contentResolver.takePersistableUriPermission(uri, rw) }.isSuccess) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    private fun persistFilePermission(uri: Uri) {
        val rw = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        if (!runCatching { contentResolver.takePersistableUriPermission(uri, rw) }.isSuccess) {
            runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        }
    }

    private class OpenAudioDocuments : ActivityResultContract<Uri?, List<Uri>>() {
        override fun createIntent(context: Context, input: Uri?): Intent {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType("*/*")
                .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            if (input != null) intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, input)
            return intent
        }

        override fun parseResult(resultCode: Int, intent: Intent?): List<Uri> {
            if (resultCode != Activity.RESULT_OK || intent == null) return emptyList()
            val out = ArrayList<Uri>()
            val clip = intent.clipData
            if (clip != null) {
                for (i in 0 until clip.itemCount) {
                    clip.getItemAt(i)?.uri?.let { out.add(it) }
                }
            } else {
                intent.data?.let { out.add(it) }
            }
            return out
        }
    }
}
