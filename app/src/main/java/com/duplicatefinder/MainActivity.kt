package com.duplicatefinder

import android.Manifest
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.Settings
import android.app.Dialog
import android.graphics.Color
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.MediaController
import android.widget.Toast
import android.widget.VideoView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewAssetLoader
import com.duplicatefinder.bridge.AndroidBridge
import com.duplicatefinder.bridge.BridgeHost
import com.duplicatefinder.bridge.LocalMediaHandler
import com.duplicatefinder.model.ScanProgress
import com.duplicatefinder.model.ScanState
import com.duplicatefinder.prefs.AppPreferences
import com.duplicatefinder.service.ScanRepository
import com.duplicatefinder.storage.LastScanStore
import com.duplicatefinder.storage.RecycleBinManager
import com.duplicatefinder.storage.VolumeManager
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File

class MainActivity : AppCompatActivity(), BridgeHost {

    companion object {
        private const val ASSET_HOST = "appassets.androidplatform.net"
        private const val START_URL = "https://$ASSET_HOST/assets/index.html"
    }

    private lateinit var webView: WebView
    private lateinit var prefs: AppPreferences
    private lateinit var volumeManager: VolumeManager
    private lateinit var recycleBin: RecycleBinManager
    private lateinit var previewMediaHandler: LocalMediaHandler
    private lateinit var assetLoader: WebViewAssetLoader
    private var pendingPickerPurpose: String = "scan"

    private val progressListener: (ScanProgress) -> Unit = { progress ->
        updateKeepScreenOn()
        dispatchEvent("scanProgress", progressToJson(progress).toString())
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri: Uri? ->
        if (uri == null) return@registerForActivityResult
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }
        val resolvedPath = volumeManager.resolveTreeUriToPath(uri)
        val payload = JSONObject().apply {
            put("purpose", pendingPickerPurpose)
            put("path", resolvedPath ?: JSONObject.NULL)
            put("error", if (resolvedPath == null) "Please choose a folder on internal storage or SD card." else JSONObject.NULL)
        }
        dispatchEvent("folderPicked", payload.toString())
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* Scan continues regardless; notification is optional if user denies. */ }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        prefs = AppPreferences(applicationContext)
        applyNightMode(prefs.getThemeMode())
        super.onCreate(savedInstanceState)

        volumeManager = VolumeManager(applicationContext)
        recycleBin = RecycleBinManager(volumeRootsProvider = { volumeManager.volumeRoots() })

        // Restore last completed scan snapshot if process was reclaimed by Android.
        if (!ScanRepository.isRunning() && ScanRepository.groups.isEmpty()) {
            val snapshot = LastScanStore(applicationContext).load()
            if (snapshot != null) {
                ScanRepository.updateGroups(snapshot.groups)
                ScanRepository.updateProgress(snapshot.progress)
            }
        }

        previewMediaHandler = LocalMediaHandler(volumeManager, LocalMediaHandler.Mode.PREVIEW)
        val thumbHandler = LocalMediaHandler(
            volumeManager,
            LocalMediaHandler.Mode.THUMB,
            File(cacheDir, "thumbs")
        )

        assetLoader = WebViewAssetLoader.Builder()
            .setDomain(ASSET_HOST)
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/thumbs/", thumbHandler)
            .addPathHandler("/preview/", previewMediaHandler)
            .build()

        webView = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        setContentView(webView)

        ViewCompat.setOnApplyWindowInsetsListener(webView) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
        updateSystemBarAppearance(prefs.getThemeMode())

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            databaseEnabled = false
            mediaPlaybackRequiresUserGesture = true
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
        }

        webView.webChromeClient = WebChromeClient()

        val bridge = AndroidBridge(
            context = applicationContext,
            host = this,
            volumeManager = volumeManager,
            prefs = prefs,
            recycleBin = recycleBin
        )
        webView.addJavascriptInterface(bridge, "AndroidBridge")

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView,
                request: WebResourceRequest
            ): WebResourceResponse? {
                val uri = request.url
                if (uri.scheme == "https" && uri.host == ASSET_HOST) {
                    val encodedPath = uri.encodedPath ?: ""
                    if (encodedPath.startsWith("/preview/")) {
                        val token = encodedPath.removePrefix("/preview/")
                        return previewMediaHandler.handlePreview(
                            token,
                            request.requestHeaders,
                            request.method ?: "GET"
                        )
                    }
                    return assetLoader.shouldInterceptRequest(uri)
                }
                // Strictly block every external URL.
                return WebResourceResponse(
                    "text/plain",
                    "UTF-8",
                    403,
                    "Blocked",
                    emptyMap(),
                    ByteArrayInputStream(ByteArray(0))
                )
            }

            override fun shouldOverrideUrlLoading(
                view: WebView,
                request: WebResourceRequest
            ): Boolean {
                val uri = request.url
                return !(uri.scheme == "https" && uri.host == ASSET_HOST)
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                webView.evaluateJavascript("window.DuplicateFinderApp && window.DuplicateFinderApp.handleBack()") { result ->
                    if (result != "true") {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        isEnabled = true
                    }
                }
            }
        })

        webView.loadUrl(START_URL)
    }

    override fun onStart() {
        super.onStart()
        ScanRepository.addListener(progressListener)
    }

    override fun onResume() {
        super.onResume()
        volumeManager.invalidateCache()
        val granted = Environment.isExternalStorageManager()
        if (granted && prefs.getAutoExpireBin()) {
            runCatching { recycleBin.purgeExpired(30) }
        }
        updateKeepScreenOn()
        val payload = JSONObject().apply {
            put("hasPermission", granted)
            put("volumes", JSONObject().put("count", volumeManager.listVolumes().size))
        }
        dispatchEvent("permissionChanged", payload.toString())
        dispatchEvent("scanProgress", progressToJson(ScanRepository.progress).toString())
    }

    private fun progressToJson(p: ScanProgress): JSONObject {
        return JSONObject().apply {
            put("state", p.state.id)
            put("scanMode", p.scanMode.id)
            put("scanModeLabel", p.scanMode.label)
            put("stage", p.stage.id)
            put("stageLabel", p.stage.label)
            put("currentFolder", p.currentFolder)
            put("currentFile", p.currentFile)
            put("filesScanned", p.filesScanned)
            put("candidatesFound", p.candidatesFound)
            put("hashedCount", p.hashedCount)
            put("hashTotal", p.hashTotal)
            put("bytesProcessed", p.bytesProcessed)
            put("bytesTotal", p.bytesTotal)
            put("stageStep", p.stageStep)
            put("stageTotal", p.stageTotal)
            put("isIndeterminate", p.isIndeterminate)
            put("percent", p.percent)
            put("speedBytesPerSec", p.speedBytesPerSec)
            put("etaSeconds", p.etaSeconds)
            put("groupCount", p.groupCount)
            put("totalWastedBytes", p.totalWastedBytes)
            put("cacheHits", p.cacheHits)
            put("skippedCount", p.skippedCount)
            put("errorMessage", p.errorMessage ?: JSONObject.NULL)
        }
    }

    override fun onStop() {
        ScanRepository.removeListener(progressListener)
        super.onStop()
    }

    override fun onDestroy() {
        webView.destroy()
        super.onDestroy()
    }

    override fun requestAllFilesPermission() {
        runOnUiThread {
            try {
                val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Exception) {
                try {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                } catch (_: Exception) {
                    Toast.makeText(
                        this,
                        "Open Android Settings > Special app access > All files access to grant permission.",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
    }

    override fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                runOnUiThread {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
            }
        }
    }

    override fun openFolderPicker(purpose: String) {
        pendingPickerPurpose = purpose
        runOnUiThread {
            try {
                folderPickerLauncher.launch(null)
            } catch (_: Exception) {
                dispatchEvent(
                    "folderPicked",
                    JSONObject().apply {
                        put("purpose", purpose)
                        put("path", JSONObject.NULL)
                        put("error", "No folder picker is available on this device.")
                    }.toString()
                )
            }
        }
    }

    override fun openFileExternally(path: String, mimeType: String) {
        runOnUiThread {
            val file = File(path)
            if (!file.exists()) {
                Toast.makeText(this, "File no longer exists.", Toast.LENGTH_SHORT).show()
                return@runOnUiThread
            }
            try {
                val uri = FileProvider.getUriForFile(
                    this,
                    "${applicationContext.packageName}.fileprovider",
                    file
                )
                val intent = Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(uri, mimeType.ifBlank { "*/*" })
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                startActivity(Intent.createChooser(intent, "Open with"))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "No app available to open this file type.", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Cannot open file: ${e.message ?: "error"}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    override fun playMediaNative(path: String) {
        runOnUiThread {
            if (!volumeManager.isPathInsideKnownVolume(path)) {
                Toast.makeText(this, "Cannot access this path.", Toast.LENGTH_SHORT).show()
                return@runOnUiThread
            }
            val file = File(path)
            if (!file.exists() || !file.isFile) {
                Toast.makeText(this, "File no longer exists.", Toast.LENGTH_SHORT).show()
                return@runOnUiThread
            }

            val dialog = Dialog(this, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
            val root = FrameLayout(this).apply {
                setBackgroundColor(Color.BLACK)
                layoutParams = ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            }

            val videoView = VideoView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    Gravity.CENTER
                )
            }
            val controller = MediaController(this)
            controller.setAnchorView(videoView)
            videoView.setMediaController(controller)

            val closeBtn = Button(this).apply {
                text = "Close"
                setTextColor(Color.WHITE)
                setBackgroundColor(0x99000000.toInt())
                setPadding(36, 18, 36, 18)
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END
                ).apply {
                    topMargin = 48
                    rightMargin = 32
                }
                setOnClickListener { dialog.dismiss() }
            }

            videoView.setOnPreparedListener { mp ->
                mp.isLooping = false
                videoView.start()
            }
            videoView.setOnErrorListener { _, _, _ ->
                Toast.makeText(this, "Format not supported by device player.", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                true
            }
            dialog.setOnDismissListener {
                runCatching { videoView.stopPlayback() }
            }

            root.addView(videoView)
            root.addView(closeBtn)
            dialog.setContentView(root)
            dialog.show()

            val uri = try {
                FileProvider.getUriForFile(this, "${applicationContext.packageName}.fileprovider", file)
            } catch (_: Exception) {
                Uri.fromFile(file)
            }
            videoView.setVideoURI(uri)
        }
    }

    override fun applyThemeMode(mode: String) {
        runOnUiThread {
            applyNightMode(mode)
            updateSystemBarAppearance(mode)
        }
    }

    override fun updateKeepScreenOn() {
        runOnUiThread {
            val shouldKeepOn = prefs.getKeepScreenOn() &&
                ScanRepository.progress.state == ScanState.SCANNING
            if (shouldKeepOn) {
                window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            } else {
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        }
    }

    override fun dispatchEvent(eventName: String, jsonPayload: String) {
        runOnUiThread {
            val escapedName = JSONObject.quote(eventName)
            webView.evaluateJavascript(
                "window.DuplicateFinderApp && window.DuplicateFinderApp.onNativeEvent($escapedName, $jsonPayload);",
                null
            )
        }
    }

    private fun applyNightMode(mode: String) {
        val target = when (mode) {
            AppPreferences.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            AppPreferences.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(target)
    }

    private fun updateSystemBarAppearance(mode: String) {
        val systemDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val isDark = when (mode) {
            AppPreferences.THEME_DARK -> true
            AppPreferences.THEME_LIGHT -> false
            else -> systemDark
        }
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark
    }
}
