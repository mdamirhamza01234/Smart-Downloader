package com.smartdownloader.app

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.provider.MediaStore
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.WebView
import android.webkit.WebViewClient
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * Shows index.html in a WebView and does the real work on the phone with yt-dlp
 * (via youtubedl-android) - no server needed, same idea as NewPipe.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private val pool = Executors.newCachedThreadPool()
    private val ready = CountDownLatch(1)

    @Volatile
    private var initError: String? = null
    @Volatile
    private var engineUp = false
    private var pageLoaded = false
    private var pendingShared: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#0F1115"))
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true
        web.addJavascriptInterface(Bridge(), "AndroidBridge")
        web.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                pageLoaded = true
                flushShared()
            }
        }
        setContentView(web)
        web.loadUrl("file:///android_asset/index.html")

        handleIntent(intent)
        pool.execute { initEngine() }
    }

    override fun onNewIntent(intent: Intent?) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    // ---------------------------------------------------------------- engine

    private fun initEngine() {
        try {
            YoutubeDL.getInstance().init(application)
            FFmpeg.getInstance().init(application)
            engineUp = true
            ready.countDown()
            emit("engine", "ready" to true)
        } catch (e: Throwable) {
            initError = e.message ?: e.toString()
            ready.countDown()
            emit("engine", "ready" to false, "error" to initError)
            return
        }
        // Sites change often; refresh yt-dlp in the background (ignore failures, e.g. offline).
        try {
            YoutubeDL.getInstance().updateYoutubeDL(application, YoutubeDL.UpdateChannel.STABLE)
        } catch (_: Throwable) {
        }
    }

    private fun waitReady(): Boolean {
        ready.await()
        val err = initError
        if (err != null) {
            emit("error", "text" to "Engine start nahi hua: $err")
            return false
        }
        return true
    }

    private fun doInfo(url: String) {
        if (!waitReady()) return
        try {
            val req = YoutubeDLRequest(url)
            req.addOption("--dump-single-json")
            req.addOption("--no-playlist")
            req.addOption("--no-warnings")
            val out = YoutubeDL.getInstance().execute(req).out ?: ""
            val line = out.trim().lineSequence().lastOrNull { it.startsWith("{") }
                ?: throw IllegalStateException("Is link se video info nahi mili")
            var d = JSONObject(line)
            val entries = d.optJSONArray("entries")
            if (entries != null && entries.length() > 0 && entries.optJSONObject(0) != null) {
                d = entries.getJSONObject(0)
            }

            val heights = sortedSetOf<Int>()
            val formats = d.optJSONArray("formats")
            if (formats != null) {
                for (i in 0 until formats.length()) {
                    val f = formats.optJSONObject(i) ?: continue
                    val h = f.optInt("height", 0)
                    val vcodec = if (f.isNull("vcodec")) "none" else f.optString("vcodec", "none")
                    if (h > 0 && vcodec != "none") heights.add(h)
                }
            }
            val hs = JSONArray()
            heights.toList().sortedDescending().forEach { hs.put(it) }

            emit(
                "info",
                "url" to url,
                "title" to d.optString("title", "").ifEmpty { null },
                "thumbnail" to d.optString("thumbnail", "").ifEmpty { null },
                "duration" to d.optDouble("duration", 0.0).toInt(),
                "uploader" to d.optString("uploader", "").ifEmpty { null },
                "platform" to d.optString("extractor_key", "").ifEmpty { null },
                "heights" to hs
            )
        } catch (e: Throwable) {
            emit("error", "text" to clean(e))
        }
    }

    private fun doDownload(url: String, kind: String, quality: String) {
        if (!waitReady()) return
        val dir = File(cacheDir, "dl_" + UUID.randomUUID())
        dir.mkdirs()
        try {
            emit("status", "text" to "Download ho raha hai… (bade video me time lagta hai, app khula rakho)")
            val req = YoutubeDLRequest(url)
            req.addOption("--no-playlist")
            req.addOption("--no-mtime")
            req.addOption("-o", dir.absolutePath + "/%(title).80s.%(ext)s")
            if (kind == "audio") {
                req.addOption("-f", "bestaudio/best")
                req.addOption("-x")
                req.addOption("--audio-format", "mp3")
                req.addOption("--audio-quality", if (quality.toIntOrNull() != null) "${quality}K" else "0")
            } else {
                val cap = quality.toIntOrNull()?.let { "[height<=$it]" } ?: ""
                req.addOption(
                    "-f",
                    "bestvideo$cap[ext=mp4]+bestaudio[ext=m4a]/bestvideo$cap+bestaudio/best$cap/best"
                )
                req.addOption("--merge-output-format", "mp4")
            }
            YoutubeDL.getInstance().execute(req)

            val file = dir.listFiles()
                ?.filter { it.isFile && !it.name.endsWith(".part") && !it.name.endsWith(".ytdl") }
                ?.maxByOrNull { it.length() }
                ?: throw IllegalStateException("Download file nahi bani")
            saveToDownloads(file)
            emit("done", "name" to file.name)
        } catch (e: Throwable) {
            emit("error", "text" to clean(e))
        } finally {
            dir.deleteRecursively()
        }
    }

    /** Copies the finished file into Downloads/SmartDownloader (visible in any file manager). */
    private fun saveToDownloads(file: File) {
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            ?: "application/octet-stream"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, file.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/SmartDownloader")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }
        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Downloads folder me save nahi ho paya")
        contentResolver.openOutputStream(uri)?.use { out ->
            file.inputStream().use { it.copyTo(out) }
        } ?: throw IllegalStateException("Downloads folder me save nahi ho paya")
        values.clear()
        values.put(MediaStore.MediaColumns.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
    }

    private fun clean(e: Throwable): String {
        val raw = (e.message ?: e.toString()).replace(Regex("\u001B\\[[0-9;]*m"), "")
        val line = raw.lineSequence().lastOrNull { it.contains("ERROR") } ?: raw.trim()
        return line.replace("ERROR: ", "").take(300)
    }

    // ---------------------------------------------------------- share intent

    private fun handleIntent(i: Intent?) {
        if (i?.action != Intent.ACTION_SEND) return
        val text = i.getStringExtra(Intent.EXTRA_TEXT) ?: return
        val m = Regex("https?://\\S+").find(text) ?: return
        pendingShared = m.value
        flushShared()
    }

    private fun flushShared() {
        val s = pendingShared ?: return
        if (!pageLoaded) return
        pendingShared = null
        emit("shared", "url" to s)
    }

    // ------------------------------------------------------------ JS bridge

    private fun emit(type: String, vararg kv: Pair<String, Any?>) {
        val o = JSONObject().put("type", type)
        kv.forEach { (k, v) -> o.put(k, v ?: JSONObject.NULL) }
        runOnUiThread {
            web.evaluateJavascript("window.nativeEvent && window.nativeEvent($o)", null)
        }
    }

    inner class Bridge {
        @JavascriptInterface
        fun status(): String =
            JSONObject().put("ready", engineUp).put("error", initError ?: JSONObject.NULL).toString()

        @JavascriptInterface
        fun getClipboard(): String {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            return cm.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString() ?: ""
        }

        @JavascriptInterface
        fun getInfo(url: String) {
            pool.execute { doInfo(url) }
        }

        @JavascriptInterface
        fun download(url: String, kind: String, quality: String) {
            pool.execute { doDownload(url, kind, quality) }
        }
    }
}
