package com.coptic.readingslibrary

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.charset.StandardCharsets

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var backupStream: OutputStream? = null
    private val backupLock = Any()

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback == null) return@registerForActivityResult

        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        val data = result.data!!
        val uris = mutableListOf<Uri>()
        val clipData = data.clipData
        if (clipData != null && clipData.itemCount > 0) {
            for (i in 0 until clipData.itemCount) {
                clipData.getItemAt(i).uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }

        if (uris.isEmpty()) {
            callback.onReceiveValue(null)
        } else {
            callback.onReceiveValue(uris.toTypedArray())
        }
    }

    private val createBackupLauncher = registerForActivityResult(
        ActivityResultContracts.CreateDocument("application/json")
    ) { uri ->
        if (uri == null) {
            notifyJs("window.__onBackupCancelled && window.__onBackupCancelled();")
            return@registerForActivityResult
        }
        try {
            val raw = contentResolver.openOutputStream(uri, "wt")
                ?: throw IllegalStateException("Cannot open output stream")
            synchronized(backupLock) {
                closeBackupStreamUnsafe()
                backupStream = BufferedOutputStream(raw, 65536)
            }
            notifyJs("window.__onBackupReady && window.__onBackupReady();")
        } catch (e: Exception) {
            synchronized(backupLock) {
                closeBackupStreamUnsafe()
            }
            notifyJs("window.__onBackupError && window.__onBackupError();")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = FrameLayout(this).apply {
            setBackgroundColor(getColor(R.color.coptic_brown))
        }

        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(getColor(R.color.coptic_cream))
        }

        root.addView(webView)
        setContentView(root)

        WindowInsetsControllerCompat(window, root).isAppearanceLightStatusBars = false
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        val assetLoader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .build()

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowFileAccess = false
            allowContentAccess = true
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            useWideViewPort = true
            loadWithOverviewMode = true
            builtInZoomControls = false
            displayZoomControls = false
            textZoom = 100
        }

        webView.addJavascriptInterface(AndroidBridge(), "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                return assetLoader.shouldInterceptRequest(request.url)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val url = request.url
                if (url.host == "appassets.androidplatform.net") {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, url))
                    true
                } catch (_: Exception) {
                    true
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView,
                callback: ValueCallback<Array<Uri>>,
                params: FileChooserParams
            ): Boolean {
                filePathCallback?.onReceiveValue(null)
                filePathCallback = callback

                val acceptTypes = params.acceptTypes
                    .filter { it.isNotBlank() }
                    .map { it.lowercase() }

                val wantsJson = acceptTypes.any { it.contains("json") }
                val wantsAudio = acceptTypes.any { it.contains("audio") || it.contains("mp3") }
                val allowMultiple = params.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
                    when {
                        wantsJson -> {
                            // Allow all files so file managers never grey out .json backups; JS validates format
                            type = "*/*"
                        }
                        wantsAudio -> {
                            type = "audio/*"
                            putExtra(
                                Intent.EXTRA_MIME_TYPES,
                                arrayOf("audio/*", "application/ogg", "application/octet-stream")
                            )
                        }
                        else -> {
                            type = "*/*"
                        }
                    }
                }

                return try {
                    fileChooserLauncher.launch(Intent.createChooser(intent, getString(R.string.choose_files)))
                    true
                } catch (_: Exception) {
                    filePathCallback = null
                    callback.onReceiveValue(null)
                    false
                }
            }

            override fun onJsAlert(
                view: WebView,
                url: String,
                message: String,
                result: JsResult
            ): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton(R.string.ok) { _, _ -> result.confirm() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(
                view: WebView,
                url: String,
                message: String,
                result: JsResult
            ): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setPositiveButton(R.string.ok) { _, _ -> result.confirm() }
                    .setNegativeButton(R.string.cancel) { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(
                view: WebView,
                url: String,
                message: String,
                defaultValue: String?,
                result: JsPromptResult
            ): Boolean {
                val input = EditText(this@MainActivity).apply {
                    setText(defaultValue ?: "")
                    setSelection(text.length)
                    textDirection = EditText.TEXT_DIRECTION_RTL
                }
                val container = FrameLayout(this@MainActivity).apply {
                    val pad = (20 * resources.displayMetrics.density).toInt()
                    setPadding(pad, pad / 2, pad, 0)
                    addView(input)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message)
                    .setView(container)
                    .setPositiveButton(R.string.ok) { _, _ -> result.confirm(input.text.toString()) }
                    .setNegativeButton(R.string.cancel) { _, _ -> result.cancel() }
                    .setOnCancelListener { result.cancel() }
                    .show()
                return true
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        webView.loadUrl("https://appassets.androidplatform.net/assets/index.html")
    }

    private fun notifyJs(script: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(script, null)
            }
        }
    }

    private fun closeBackupStreamUnsafe() {
        try {
            backupStream?.flush()
        } catch (_: Exception) {
        }
        try {
            backupStream?.close()
        } catch (_: Exception) {
        }
        backupStream = null
    }

    inner class AndroidBridge {
        @JavascriptInterface
        fun startBackup(suggestedName: String) {
            val safeName = suggestedName.ifBlank { "coptic_readings_backup.json" }
            runOnUiThread {
                try {
                    createBackupLauncher.launch(safeName)
                } catch (_: Exception) {
                    notifyJs("window.__onBackupError && window.__onBackupError();")
                }
            }
        }

        @JavascriptInterface
        fun writeBackupChunk(chunk: String): Boolean {
            return synchronized(backupLock) {
                val stream = backupStream ?: return@synchronized false
                try {
                    stream.write(chunk.toByteArray(StandardCharsets.UTF_8))
                    true
                } catch (_: Exception) {
                    closeBackupStreamUnsafe()
                    false
                }
            }
        }

        @JavascriptInterface
        fun finishBackup(): Boolean {
            return synchronized(backupLock) {
                val stream = backupStream ?: return@synchronized false
                try {
                    stream.flush()
                    stream.close()
                    backupStream = null
                    true
                } catch (_: Exception) {
                    closeBackupStreamUnsafe()
                    false
                }
            }
        }

        @JavascriptInterface
        fun abortBackup() {
            synchronized(backupLock) {
                closeBackupStreamUnsafe()
            }
        }
    }

    override fun onDestroy() {
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        synchronized(backupLock) {
            closeBackupStreamUnsafe()
        }
        webView.destroy()
        super.onDestroy()
    }
}
