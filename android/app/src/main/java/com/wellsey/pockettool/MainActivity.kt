package com.wellsey.pockettool

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ContentValues
import android.content.Intent
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import androidx.webkit.JavaScriptReplyProxy
import androidx.webkit.WebMessageCompat
import androidx.webkit.WebViewAssetLoader
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions
import com.google.mlkit.vision.documentscanner.GmsDocumentScanning
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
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
 * - Files shared from other apps, photos and scans are served to the page at /shared/<id>.
 * - Reel's MP4 and M4A jobs run on the phone's video hardware (Media3 Transformer); results at /media/.
 * - The page saves and shares files through window.PocketAndroid, or the faster window.PocketBin.
 */
@androidx.annotation.OptIn(markerClass = [UnstableApi::class])
class MainActivity : ComponentActivity() {

    private lateinit var web: WebView
    private lateinit var loader: WebViewAssetLoader
    private val main = Handler(Looper.getMainLooper())

    private data class SharedFile(val uri: Uri, val name: String, val mime: String)
    private val shared = ConcurrentHashMap<String, SharedFile>()
    private val sources = ConcurrentHashMap<String, String>()     // "name|size" -> shared id, for Reel's hardware path
    private val saves = ConcurrentHashMap<String, File>()
    private val jobs = HashMap<String, Transformer>()
    @Volatile private var pageReady = false
    private val pendingJs = mutableListOf<String>()
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var photoFile: File? = null
    private var binaryOk = false
    private var binFile: File? = null
    private var binOut: FileOutputStream? = null

    // ---------- things the app opens for the page ----------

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
        uris.forEach { register(it, null) }      // so Reel can hand these to the video hardware
        callback.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    private val takePicture = registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val file = photoFile
        photoFile = null
        if (!ok || file == null || !file.exists() || file.length() == 0L) return@registerForActivityResult
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        offer(listOf(Triple(uri, "Photo ${stamp()}.jpg", "image/jpeg")), stay = true)
    }

    private val scanDoc = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        if (result.resultCode != RESULT_OK) return@registerForActivityResult
        val pdf = GmsDocumentScanningResult.fromActivityResultIntent(result.data)?.pdf ?: return@registerForActivityResult
        offer(listOf(Triple(pdf.uri, "Scan ${stamp()}.pdf", "application/pdf")), stay = true)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Opening.play(this, savedInstanceState, R.raw.opening, 0xFF2B3A9E.toInt())

        loader = WebViewAssetLoader.Builder()
            .addPathHandler("/assets/", WebViewAssetLoader.AssetsPathHandler(this))
            .addPathHandler("/shared/", WebViewAssetLoader.PathHandler { path -> sharedResponse(path) })
            .addPathHandler("/media/", WebViewAssetLoader.PathHandler { path -> mediaResponse(path) })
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

        // Fast saving: the page sends files as binary messages, where this phone's WebView supports it
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER) &&
            WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_ARRAY_BUFFER)) {
            try {
                WebViewCompat.addWebMessageListener(web, "PocketBin", setOf("https://$HOST")) { _, message, _, _, reply ->
                    onBinary(message, reply)
                }
                binaryOk = true
            } catch (_: Exception) { binaryOk = false }
        }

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
        jobs.values.forEach { try { it.cancel() } catch (_: Exception) {} }
        jobs.clear()
        web.destroy()
        super.onDestroy()
    }

    /** Runs JavaScript once the page is ready (straight away if it already is). */
    private fun runJs(js: String) {
        main.post {
            if (pageReady) web.evaluateJavascript(js, null) else pendingJs.add(js)
        }
    }

    private fun stamp(): String = SimpleDateFormat("d MMM yyyy HH.mm", Locale.UK).format(Date())

    // ---------- files shared to PocketTool, opened with it, and home-screen shortcuts ----------

    private fun handleIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == ACTION_OPEN_APP) {
            val app = intent.getStringExtra("app")?.takeIf { it.matches(Regex("[a-z]+")) }
            if (app != null) runJs("window.PT && PT.androidOpenApp && PT.androidOpenApp('$app')")
            if (intent.getStringExtra("do") == "scan") startScan()
            intent.action = null
            return
        }
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            Intent.ACTION_SEND -> streamExtra(intent)?.let { uris.add(it) }
            Intent.ACTION_SEND_MULTIPLE -> uris.addAll(streamListExtra(intent))
            Intent.ACTION_VIEW -> intent.data?.let { uris.add(it) }
        }
        if (uris.isEmpty()) return
        offer(uris.map { Triple(it, displayName(it), contentResolver.getType(it) ?: intent.type ?: "application/octet-stream") }, stay = false)
        intent.action = null      // don't open the same files again after the screen rotates
    }

    /** Makes files available to the page at /shared/<id>, then hands them to it. */
    private fun offer(files: List<Triple<Uri, String, String>>, stay: Boolean) {
        val list = JSONArray()
        for ((uri, name, mime) in files) {
            val id = register(uri, SharedFile(uri, name, mime))
            list.put(JSONObject().put("url", "https://$HOST/shared/$id").put("name", name).put("type", mime))
        }
        runJs("window.__pocketShared && window.__pocketShared($list, {stay: $stay})")
    }

    /** Remembers a file the user chose, by name and size, so Reel can give it to the video hardware. */
    private fun register(uri: Uri, known: SharedFile?): String {
        val file = known ?: SharedFile(uri, displayName(uri), contentResolver.getType(uri) ?: "application/octet-stream")
        val id = UUID.randomUUID().toString()
        shared[id] = file
        val size = sizeOf(uri)
        if (size >= 0) sources["${file.name}|$size"] = id
        return id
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

    private fun sizeOf(uri: Uri): Long {
        try {
            contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst() && !c.isNull(0)) return c.getLong(0)
            }
        } catch (_: Exception) {}
        if (uri.scheme == "file") uri.path?.let { return File(it).length() }
        return -1
    }

    private fun sharedResponse(path: String): WebResourceResponse? {
        val file = shared[path.trim('/')] ?: return null
        return try {
            val stream = contentResolver.openInputStream(file.uri) ?: return null
            WebResourceResponse(file.mime, null, stream)
        } catch (_: Exception) { null }
    }

    // ---------- camera and document scanner ----------

    private fun startPhoto() {
        val dir = File(cacheDir, "camera").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "photo-${System.currentTimeMillis()}.jpg")
        photoFile = file
        try {
            takePicture.launch(FileProvider.getUriForFile(this, "$packageName.files", file))
        } catch (_: ActivityNotFoundException) {
            photoFile = null
            toast("No camera app was found.")
        }
    }

    private fun startScan() {
        val options = GmsDocumentScannerOptions.Builder()
            .setGalleryImportAllowed(true)
            .setPageLimit(30)
            .setResultFormats(GmsDocumentScannerOptions.RESULT_FORMAT_PDF)
            .setScannerMode(GmsDocumentScannerOptions.SCANNER_MODE_FULL)
            .build()
        GmsDocumentScanning.getClient(options).getStartScanIntent(this)
            .addOnSuccessListener { sender -> scanDoc.launch(IntentSenderRequest.Builder(sender).build()) }
            .addOnFailureListener { toast("The document scanner needs Google Play services. Try again in a moment.") }
    }

    private fun toast(msg: String) = main.post { Toast.makeText(this, msg, Toast.LENGTH_LONG).show() }

    // ---------- Reel on the phone's video hardware (Media3 Transformer) ----------

    private fun startMedia(job: String, p: JSONObject) {
        val src = shared[p.optString("source")] ?: return mediaEvent(job, JSONObject().put("error", "the file isn’t available any more"))
        val ext = if (p.optString("ext") == "m4a") "m4a" else "mp4"
        val dir = File(cacheDir, "media").apply { mkdirs() }
        dir.listFiles()?.forEach { if (it.name.startsWith("out-")) it.delete() }
        val out = File(dir, "out-$job.$ext")

        val item = MediaItem.Builder().setUri(src.uri)
        val start = p.optLong("startMs", 0)
        val end = p.optLong("endMs", 0)
        if (end > start) {
            item.setClippingConfiguration(
                MediaItem.ClippingConfiguration.Builder().setStartPositionMs(start).setEndPositionMs(end).build()
            )
        }
        val removeVideo = p.optBoolean("removeVideo")
        val videoEffects = mutableListOf<Effect>()
        val height = p.optInt("height", 0)
        if (height > 0 && !removeVideo) videoEffects.add(Presentation.createForHeight(height))
        val edited = EditedMediaItem.Builder(item.build())
            .setRemoveAudio(p.optBoolean("removeAudio"))
            .setRemoveVideo(removeVideo)
            .setEffects(Effects(listOf(), videoEffects))
            .build()

        val builder = Transformer.Builder(this).setAudioMimeType(MimeTypes.AUDIO_AAC)
        if (!removeVideo) builder.setVideoMimeType(MimeTypes.VIDEO_H264)
        val bitrate = p.optInt("bitrate", 0)
        if (bitrate > 0 && !removeVideo) {
            builder.setEncoderFactory(
                DefaultEncoderFactory.Builder(this)
                    .setRequestedVideoEncoderSettings(VideoEncoderSettings.Builder().setBitrate(bitrate).build())
                    .build()
            )
        }
        val transformer = builder.addListener(object : Transformer.Listener {
            override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                jobs.remove(job)
                mediaEvent(job, JSONObject().put("done", true).put("url", "https://$HOST/media/${out.name}").put("size", out.length()))
            }

            override fun onError(composition: Composition, exportResult: ExportResult, exportException: ExportException) {
                jobs.remove(job)
                out.delete()
                mediaEvent(job, JSONObject().put("error", exportException.errorCodeName))
            }
        }).build()
        jobs[job] = transformer
        try {
            transformer.start(edited, out.absolutePath)
        } catch (e: Exception) {
            jobs.remove(job)
            return mediaEvent(job, JSONObject().put("error", e.message ?: "couldn’t start"))
        }
        val holder = ProgressHolder()
        main.post(object : Runnable {
            override fun run() {
                val t = jobs[job] ?: return
                if (t.getProgress(holder) == Transformer.PROGRESS_STATE_AVAILABLE) {
                    mediaEvent(job, JSONObject().put("progress", holder.progress))
                }
                main.postDelayed(this, 300)
            }
        })
    }

    private fun cancelMedia(job: String) {
        val t = jobs.remove(job) ?: return
        try { t.cancel() } catch (_: Exception) {}
        mediaEvent(job, JSONObject().put("cancelled", true).put("error", "stopped"))
    }

    private fun mediaEvent(job: String, ev: JSONObject) {
        runJs("window.__pocketMedia && window.__pocketMedia(${JSONObject.quote(job)}, $ev)")
    }

    private fun mediaResponse(path: String): WebResourceResponse? {
        val name = path.trim('/')
        if (!name.matches(Regex("out-[A-Za-z0-9-]+\\.(mp4|m4a)"))) return null
        val file = File(File(cacheDir, "media"), name)
        if (!file.exists()) return null
        return WebResourceResponse(if (name.endsWith(".m4a")) "audio/mp4" else "video/mp4", null, file.inputStream())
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

    // ---------- saving and sharing what the page made ----------

    /** Binary route: {"op":"begin"}, then ArrayBuffer pieces, then {"op":"end",name,mime,mode}; replies with where it went. */
    private fun onBinary(message: WebMessageCompat, reply: JavaScriptReplyProxy) {
        try {
            if (message.type == WebMessageCompat.TYPE_ARRAY_BUFFER) {
                binOut?.write(message.arrayBuffer)
                return
            }
            val o = JSONObject(message.data ?: return)
            when (o.optString("op")) {
                "begin" -> {
                    try { binOut?.close() } catch (_: Exception) {}
                    binFile?.delete()
                    binFile = File(cacheDir, "bin-${UUID.randomUUID()}").also { binOut = FileOutputStream(it) }
                }
                "end" -> {
                    try { binOut?.close() } catch (_: Exception) {}
                    val file = binFile
                    binOut = null; binFile = null
                    if (file == null) { reply.postMessage("error:the file went missing"); return }
                    val name = o.optString("name"); val mime = o.optString("mime"); val mode = o.optString("mode")
                    Thread {
                        val result = finish(file, name, mime, mode)
                        main.post { reply.postMessage(result) }
                    }.start()
                }
            }
        } catch (e: Exception) {
            try { binOut?.close() } catch (_: Exception) {}
            binOut = null; binFile?.delete(); binFile = null
            reply.postMessage("error:" + (e.message ?: "something went wrong"))
        }
    }

    /** Saves to Pictures, Movies, Music or Download (in a PocketTool folder), or opens the share sheet. */
    private fun finish(file: File, name: String, mime: String, mode: String): String {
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

    inner class Bridge {
        @JavascriptInterface
        fun version(): String = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) { "" }

        @JavascriptInterface
        fun openingOn(): Boolean = Opening.isOn(this@MainActivity)

        @JavascriptInterface
        fun setOpening(on: Boolean) = Opening.setOn(this@MainActivity, on)

        @JavascriptInterface
        fun pageReady() {
            main.post {
                pageReady = true
                val waiting = pendingJs.toList()
                pendingJs.clear()
                waiting.forEach { web.evaluateJavascript(it, null) }
            }
        }

        /** The colour of the bar at the top, to match the app that's open. */
        @JavascriptInterface
        fun setBars(colour: String) {
            main.post {
                try {
                    @Suppress("DEPRECATION")
                    window.statusBarColor = Color.parseColor(colour)
                } catch (_: Exception) {}
            }
        }

        @JavascriptInterface
        fun isMetered(): Boolean = try {
            (getSystemService(CONNECTIVITY_SERVICE) as ConnectivityManager).isActiveNetworkMetered
        } catch (_: Exception) { false }

        @JavascriptInterface
        fun binarySaves(): Boolean = binaryOk

        @JavascriptInterface
        fun takePhoto() { main.post { startPhoto() } }

        @JavascriptInterface
        fun scanDocument() { main.post { startScan() } }

        /** The id of a file the user chose (by name and size), if Reel can give it to the video hardware. */
        @JavascriptInterface
        fun mediaSource(name: String, size: Double): String = sources["$name|${size.toLong()}"] ?: ""

        @JavascriptInterface
        fun mediaRun(json: String): String {
            val job = UUID.randomUUID().toString()
            val p = try { JSONObject(json) } catch (_: Exception) { JSONObject() }
            main.post { startMedia(job, p) }
            return job
        }

        @JavascriptInterface
        fun mediaCancel(job: String) { main.post { cancelMedia(job) } }

        // Text route: a file arrives from the page in pieces, written straight to a temporary file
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

        @JavascriptInterface
        fun saveEnd(id: String, name: String, mime: String, mode: String): String {
            val file = saves.remove(id) ?: return "error:the file went missing"
            return finish(file, name, mime, mode)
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
        main.post {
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
        private const val ACTION_OPEN_APP = "com.wellsey.pockettool.OPEN_APP"
        // Image types the phone's photo library accepts; others (SVG, ICO) go to Download
        private val MEDIA_IMAGES = setOf("image/jpeg", "image/png", "image/webp", "image/gif", "image/heic", "image/heif", "image/avif", "image/bmp")
    }
}
