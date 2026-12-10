package com.wellsey.pockettool

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.webkit.WebViewAssetLoader
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * PocketTool for Android: runs the same PocketTool page as the desktop and web versions, from the
 * app's own files. Everything happens on the phone; nothing is uploaded.
 *
 * - The page and its bundled libraries are served from the app at https://appassets.androidplatform.net,
 *   a private address that only this app can load (androidx.webkit's WebViewAssetLoader).
 * - Libraries the page asks jsDelivr, unpkg or Google Fonts for are answered from the bundled copies,
 *   so the tools work offline. Anything not bundled (the AI models) goes to the network as normal.
 * - Files shared from other apps are served to the page at /shared/<id>.
 * - The page saves and shares files through window.PocketAndroid.
 */
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private lateinit var loader: WebViewAssetLoader

    private data class SharedFile(val uri: Uri, val name: String, val mime: String)
    private val shared = ConcurrentHashMap<String, SharedFile>()
    private val saves = ConcurrentHashMap<String, File>()
    @Volatile private var pageReady = false
    private var pendingShare: String? = null
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    private val pickFiles = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = fileCallback ?: return@registerForActivityResult
        fileCallback = null
        val data = result.data
        val uris = mutableListOf<Uri>()
        if (result.resultCode == RESULT_OK && data != null) {
            val clip = data.clipData
            if (clip != null) for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
            else data.data?.let { uris.add(it) }
        }
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/shared/", WebViewAssetLoader.PathHandler { path -> sharedResponse(path) })
            .build()

        web = WebView(this)
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            setSupportZoom(false)
        }
        web.addJavascriptInterface(Bridge(), "PocketAndroid")

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? {
                return loader.shouldInterceptRequest(request.url) ?: bundled(request)
            }

            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val url = request.url
                if (url.host == HOST) return false
                // Links (release pages, downloads, help) open in the phone's browser
                try { startActivity(Intent(Intent.ACTION_VIEW, url)) } catch (_: ActivityNotFoundException) {}
                return true
            }
        }

        web.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                view: WebView, callback: ValueCallback<Array<Uri>>, params: FileChooserParams
            ): Boolean {
                fileCallback?.onReceiveValue(null)
                fileCallback = callback
                val types = params.acceptTypes
                    .flatMap { it.split(",") }
                    .map { it.trim() }
                    .filter { it.contains("/") }
                    .distinct()
                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    if (types.isNotEmpty() && !types.contains("*/*")) putExtra(Intent.EXTRA_MIME_TYPES, types.toTypedArray())
                    if (params.mode == FileChooserParams.MODE_OPEN_MULTIPLE) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
                return try {
                    pickFiles.launch(intent); true
                } catch (_: ActivityNotFoundException) {
                    fileCallback = null; false
                }
            }
        }

        // Back: the page goes back a step (tool > app > PocketTool home); at the start, leave the app
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.PT && PT.androidBack) ? PT.androidBack() : false") { handled ->
                    if (handled != "true") moveTaskToBack(true)
                }
            }
        })

        if (savedInstanceState != null) web.restoreState(savedInstanceState)
        if (web.url == null) web.loadUrl(START_URL)
        handleIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        web.saveState(outState)
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }

    // ---------- files shared to PocketTool, or opened with it ----------

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> streamExtra(intent)?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> uris.addAll(streamListExtra(intent))
            Intent.ACTION_VIEW -> intent.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        val list = JSONArray()
        for (uri in uris) {
            val id = UUID.randomUUID().toString()
            val file = SharedFile(uri, displayName(uri), contentResolver.getType(uri) ?: intent.type ?: "application/octet-stream")
            shared[id] = file
            list.put(JSONObject().put("url", "https://$HOST/shared/$id").put("name", file.name).put("type", file.mime))
        }
        val json = list.toString()
        if (pageReady) deliver(json) else pendingShare = json
        intent.action = null      // don't open the same files again after the screen rotates
    }

    @Suppress("DEPRECATION")
    private fun streamExtra(intent: Intent): Uri? =
        if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableExtra(Intent.EXTRA_STREAM)

    @Suppress("DEPRECATION")
    private fun streamListExtra(intent: Intent): List<Uri> =
        (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
        else intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM)) ?: emptyList()

    private fun displayName(uri: Uri): String {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.let { if (it.isNotBlank()) return it }
            }
        } catch (_: Exception) {}
        return uri.lastPathSegment?.substringAfterLast('/') ?: "shared file"
    }

    private fun deliver(json: String) {
        web.evaluateJavascript("window.__pocketShared && window.__pocketShared($json)", null)
    }

    private fun sharedResponse(path: String): WebResourceResponse? {
        val file = shared[path.trim('/')] ?: return null
        return try {
            val stream = contentResolver.openInputStream(file.uri) ?: return null
            WebResourceResponse(file.mime, null, stream)
        } catch (_: Exception) { null }
    }

    // ---------- bundled libraries and fonts (so the tools work offline) ----------

    private fun bundled(request: WebResourceRequest): WebResourceResponse? {
        if (request.method != "GET") return null
        val url = request.url
        val path = url.path ?: return null
        val asset = when (url.host) {
            "cdn.jsdelivr.net" -> if (path.startsWith("/npm/")) npmAsset(path.removePrefix("/npm/")) else null
            "unpkg.com" -> npmAsset(path.removePrefix("/"))
            "fonts.googleapis.com" -> "www/offline/fonts/" + sha256(url.toString()) + ".css"
            "fonts.gstatic.com" -> "www/offline/fonts/gstatic" + path
            else -> null
        } ?: return null
        if (asset.contains("..")) return null
        return try {
            val stream = assets.open(asset)
            val mime = mimeOf(asset)
            WebResourceResponse(mime, if (mime.startsWith("text/") || mime.endsWith("json")) "utf-8" else null, 200, "OK",
                mapOf("Access-Control-Allow-Origin" to "*", "Cache-Control" to "max-age=31536000"), stream)
        } catch (_: Exception) { null }       // not bundled: let it go to the network
    }

    /** "pdf-lib@1.17.1/dist/pdf-lib.min.js" -> its bundled copy. Only exact, versioned addresses are bundled. */
    private fun npmAsset(rest: String): String? {
        val m = Regex("^((?:@[^/@]+/)?[^/@]+)(?:@([^/]*))?(?:/(.*))?$").find(rest) ?: return null
        val pkg = m.groupValues[1]
        val version = m.groupValues[2].takeIf { it.isNotEmpty() } ?: return null
        val dir = "www/offline/cdn/$pkg@$version"
        var file = m.groupValues[3]
        if (file.isEmpty() || file.endsWith("/")) {
            // A bare package address: the default file jsDelivr reported when the bundle was made
            file = try {
                JSONObject(assets.open("$dir/.pockettool.json").bufferedReader().use { it.readText() }).optString("default")
            } catch (_: Exception) { "" }
            if (file.isEmpty()) return null
        }
        return dir + "/" + file.trimStart('.', '/')
    }

    private fun sha256(s: String): String =
        MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "js", "mjs" -> "text/javascript"
        "wasm" -> "application/wasm"
        "json", "map" -> "application/json"
        "css" -> "text/css"
        "woff2" -> "font/woff2"
        "woff" -> "font/woff"
        "ttf" -> "font/ttf"
        "txt" -> "text/plain"
        else -> "application/octet-stream"
    }

    // ---------- what the page can ask the app to do ----------

    inner class Bridge {
        @JavascriptInterface
        fun version(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) { "" }

        @JavascriptInterface
        fun pageReady() {
            runOnUiThread {
                pageReady = true
                pendingShare?.let { pendingShare = null; deliver(it) }
            }
        }

        /** The colour of the bar at the top, to match the app that's open. */
        @JavascriptInterface
        fun setBars(colour: String) {
            runOnUiThread {
                try {
                    @Suppress("DEPRECATION")
                    window.statusBarColor = Color.parseColor(colour)
                } catch (_: Exception) {}
            }
        }

        // A file arrives from the page in pieces, written straight to a temporary file
        @JavascriptInterface
        fun saveBegin(): String {
            val id = UUID.randomUUID().toString()
            val file = File(cacheDir, "save-$id")
            file.delete()
            saves[id] = file
            return id
        }

        @JavascriptInterface
        fun saveChunk(id: String, base64: String) {
            val file = saves[id] ?: return
            FileOutputStream(file, true).use { it.write(Base64.decode(base64, Base64.DEFAULT)) }
        }

        @JavascriptInterface
        fun saveCancel(id: String) {
            saves.remove(id)?.delete()
        }

        /** Saves to Pictures, Movies, Music or Download (in a PocketTool folder), or opens the share sheet. */
        @JavascriptInterface
        fun saveEnd(id: String, name: String, mime: String, mode: String): String {
            val file = saves.remove(id) ?: return "error:the file went missing"
            if (!file.exists()) file.createNewFile()
            val safeName = name.replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "PocketTool file" }
            return try {
                if (mode == "share") { share(file, safeName, mime); "shared" } else store(file, safeName, mime)
            } catch (e: Exception) {
                "error:" + (e.message ?: "something went wrong")
            } finally {
                file.delete()
            }
        }
    }

    private fun store(file: File, name: String, mime: String): String {
        val (collection, folder) = when {
            mime.startsWith("image/") && mime in MEDIA_IMAGES -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "Pictures/PocketTool"
            mime.startsWith("video/") -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "Movies/PocketTool"
            mime.startsWith("audio/") -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "Music/PocketTool"
            else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to "Download/PocketTool"
        }
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, folder)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(collection, values) ?: throw IllegalStateException("the phone refused to save it")
        try {
            contentResolver.openOutputStream(uri)?.use { out -> file.inputStream().use { it.copyTo(out) } }
                ?: throw IllegalStateException("the phone refused to save it")
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            contentResolver.update(uri, values, null, null)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
        return folder
    }

    private fun share(file: File, name: String, mime: String) {
        val dir = File(cacheDir, "share").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }      // only the latest shared file is kept
        val out = File(dir, name)
        file.copyTo(out, overwrite = true)
        val uri = FileProvider.getUriForFile(this, "$packageName.files", out)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        runOnUiThread {
            try {
                startActivity(Intent.createChooser(send, getString(R.string.share_with)))
            } catch (_: ActivityNotFoundException) {
                Toast.makeText(this, "No app can share this file.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    companion object {
        private const val HOST = "appassets.androidplatform.net"
        private const val START_URL = "https://$HOST/assets/www/index.html?platform=android"
        // Image types the phone's photo library accepts; others (SVG, ICO) go to Download
        private val MEDIA_IMAGES = setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif", "image/avif", "image/bmp")
    }
}
