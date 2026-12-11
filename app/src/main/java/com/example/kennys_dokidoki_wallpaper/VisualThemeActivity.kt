package com.example.kennys_dokidoki_wallpaper

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.security.MessageDigest
import java.io.FileOutputStream
import android.util.Log
import android.util.LruCache
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.util.Locale
import java.util.UUID
import kotlin.random.Random

/**
 * Drive 同期済みのカスタムビジュアルテーマ（Three.js 3D デスク等）を
 * 縦画面・フルスクリーン WebView でホストする Activity。
 *
 * - ローカルイラストをダウンサンプリングして `https://lunar.local/thumb?i=<idx>` で高速配信
 * - 常に画面上部に安全な脱出用バー（ホームへ戻る / デフォルト一覧UI / テーマ切替）を配置
 */
class VisualThemeActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private lateinit var topOverlayBar: LinearLayout
    private lateinit var errorBanner: LinearLayout
    private lateinit var errorBannerText: TextView

    private val imageDeletionRequester = ImageDeletionRequester(this)
    private var activeThemeId: String = LunarThemeManager.THEME_ID_DEFAULT
    @Volatile
    private var orderedImages: List<ImageEntry> = emptyList()
    @Volatile
    private var imagesByUid: Map<String, ImageEntry> = emptyMap()
    @Volatile
    private var cachedThumbDir: File? = null

    private val thumbMemCache = object : LruCache<String, ByteArray>(12 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        DataManager.loadData(this)
        TagManager.loadTags(this)
        PromptCardManager.loadCards(this)
        PresetManager.loadPresets(this)
        BaseModelManager.loadThumbs(this)
        refreshOrderedImages()

        activeThemeId = LunarThemeManager.getActiveVisualThemeId(this)
        if (!LunarThemeManager.hasActiveVisualTheme(this)) {
            openDefaultVisualAndFinish()
            return
        }

        val root = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0B0A10"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = WebView(this).apply {
            setBackgroundColor(Color.parseColor("#0B0A10"))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = false
                allowContentAccess = false
                useWideViewPort = true
                loadWithOverviewMode = true
            }
            addJavascriptInterface(VisualJsBridge(), "LunarVisual")
            webViewClient = createThemeWebViewClient()
            webChromeClient = object : WebChromeClient() {
                override fun onConsoleMessage(consoleMessage: ConsoleMessage?): Boolean {
                    if (consoleMessage?.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                        val msg = consoleMessage.message().orEmpty()
                        runOnUiThread {
                            errorBannerText.text = "テーマ実行エラー: ${msg.take(120)}"
                            errorBanner.visibility = View.VISIBLE
                        }
                    }
                    return super.onConsoleMessage(consoleMessage)
                }
            }
        }
        root.addView(webView)

        // 常時アクセス可能なネイティブ安全バー（戻る / 一覧UI / テーマ）
        topOverlayBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(12), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        topOverlayBar.addView(createOverlayPill("‹ ホーム") { finish() })
        topOverlayBar.addView(View(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })
        topOverlayBar.addView(createOverlayPill("一覧UI") { openDefaultVisual() }.apply {
            (layoutParams as LinearLayout.LayoutParams).marginEnd = dp(8)
        })
        topOverlayBar.addView(createOverlayPill("テーマ") { openThemePicker() })
        root.addView(topOverlayBar)

        // 万が一テーマJSが落ちた場合のフォールバックバナー
        errorBanner = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(Color.parseColor("#E62A1216"))
                setStroke(dp(1), Color.parseColor("#FA2D48"))
            }
            setPadding(dp(12), dp(10), dp(12), dp(10))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            ).apply {
                topMargin = dp(64)
                marginStart = dp(14)
                marginEnd = dp(14)
            }
        }
        errorBannerText = TextView(this).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#FFD6DC"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        errorBanner.addView(errorBannerText)
        errorBanner.addView(TextView(this).apply {
            text = "標準UIへ"
            textSize = 12f
            setTextColor(Color.WHITE)
            setTypeface(typeface, Typeface.BOLD)
            background = GradientDrawable().apply {
                cornerRadius = dp(10).toFloat()
                setColor(Color.parseColor("#FA2D48"))
            }
            setPadding(dp(10), dp(5), dp(10), dp(5))
            setOnClickListener { openDefaultVisualAndFinish() }
        })
        root.addView(errorBanner)

        setContentView(root)
        ViewCompat.setOnApplyWindowInsetsListener(topOverlayBar) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.setPadding(dp(12) + bars.left, dp(8) + bars.top, dp(12) + bars.right, dp(6))
            (errorBanner.layoutParams as FrameLayout.LayoutParams).topMargin = bars.top + dp(58)
            insets
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!::webView.isInitialized) {
                    isEnabled = false
                    finish()
                    return
                }
                webView.evaluateJavascript(
                    "(function(){ try { return (typeof window.handleLunarBack === 'function' && window.handleLunarBack()) ? '1' : '0'; } catch(e) { return '0'; } })()"
                ) { result ->
                    val handled = result != null && result.contains("1")
                    if (!handled) {
                        isEnabled = false
                        finish()
                    }
                }
            }
        })

        loadActiveTheme()
        pruneOrphanThumbCacheAsync()
    }

    private fun loadActiveTheme() {
        errorBanner.visibility = View.GONE
        activeThemeId = LunarThemeManager.getActiveVisualThemeId(this)
        if (!LunarThemeManager.hasActiveVisualTheme(this)) {
            openDefaultVisualAndFinish()
            return
        }
        webView.loadUrl("https://lunar.local/theme/index.html")
    }

    private fun buildImageUid(entry: ImageEntry): String {
        val raw = "${entry.uri}|${entry.displayUri}"
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(12)
        for (i in 0 until 6) sb.append(String.format(Locale.US, "%02x", digest[i]))
        return sb.toString()
    }

    private fun refreshOrderedImages() {
        val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
        val isSortAscending = prefs.getBoolean("sort_ascending", true)
        val list = DataManager.allImages.toMutableList()
        if (!isSortAscending) {
            list.reverse()
        }
        DataManager.pinCurrentWallpaperFirst(this, list)
        val snapshot = list.toList()
        val uidMap = HashMap<String, ImageEntry>(snapshot.size * 2)
        for (entry in snapshot) {
            uidMap[buildImageUid(entry)] = entry
        }
        imagesByUid = uidMap
        orderedImages = snapshot
    }

    private fun resolveEntryFromRequest(uri: Uri): ImageEntry? {
        val uid = uri.getQueryParameter("k")
        if (!uid.isNullOrBlank()) {
            // 安定ID (k) がある場合はインデックスずれによる別画像誤配信を防ぐため必ずIDで解決する
            return imagesByUid[uid]
        }
        val index = uri.getQueryParameter("i")?.toIntOrNull() ?: return null
        return orderedImages.getOrNull(index)
    }

    private fun createThemeWebViewClient(): WebViewClient {
        return object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return null
                if (uri.host != "lunar.local") {
                    return null
                }
                val path = uri.path.orEmpty()
                return when {
                    path.startsWith("/theme/") -> serveThemeFile(path.removePrefix("/theme/"))
                    path == "/thumb" -> serveImageThumb(uri)
                    path == "/full" -> serveOriginalImage(uri)
                    path == "/set-cover" -> serveSetCover(uri)
                    path == "/builder-thumb" -> serveBuilderThumb(uri)
                    else -> emptyNotFound()
                }
            }
        }
    }

    private fun serveThemeFile(relativePath: String): WebResourceResponse {
        val cleanRel = relativePath.trimStart('/').ifEmpty { "index.html" }
        if (cleanRel.contains("..")) return emptyNotFound()
        val themeDir = LunarThemeManager.getVisualThemeDir(this, activeThemeId)
        val file = File(themeDir, cleanRel)
        if (!file.isFile) return emptyNotFound()

        val mime = when (file.extension.lowercase(Locale.US)) {
            "html", "htm" -> "text/html"
            "js", "mjs" -> "application/javascript"
            "css" -> "text/css"
            "json" -> "application/json"
            "svg" -> "image/svg+xml"
            "png" -> "image/png"
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "application/octet-stream"
        }
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "no-cache"
        )
        return WebResourceResponse(mime, "UTF-8", 200, "OK", headers, FileInputStream(file))
    }

    /**
     * コンテンツの保存先（本体ストレージ or SDカード）配下に、クラウド非同期の
     * ローカル専用サムネイルキャッシュフォルダ (`MyDigitalRecord/visual/local_theme_thumbs`) を解決する。
     */
    private fun resolveLocalThumbCacheDir(): File {
        cachedThumbDir?.let { if (it.isDirectory && it.canWrite()) return it }
        val preferred = runCatching {
            val base = PersistentStorageResolver.resolveBaseDir(this, StorageDataCategory.VISUAL)
            val dir = File(File(base, "visual"), "local_theme_thumbs")
            if (!dir.exists()) dir.mkdirs()
            if (dir.isDirectory && dir.canWrite()) {
                val nomedia = File(dir, ".nomedia")
                if (!nomedia.exists()) runCatching { nomedia.createNewFile() }
                dir
            } else null
        }.getOrNull()
        val resolved = preferred ?: File(cacheDir, "local_theme_thumbs").apply { if (!exists()) mkdirs() }
        cachedThumbDir = resolved
        return resolved
    }

    private fun buildThumbCacheKey(entry: ImageEntry, maxDim: Int): String {
        val raw = "${entry.displayUri}|${entry.cropRect ?: ""}|${entry.updatedAtMs}|$maxDim"
        val digest = MessageDigest.getInstance("MD5").digest(raw.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(digest.size * 2)
        for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
        return sb.toString()
    }

    private fun deleteThumbFilesForEntries(entries: List<ImageEntry>) {
        if (entries.isEmpty()) return
        val keys = entries.flatMap { e ->
            listOf(buildThumbCacheKey(e, 320), buildThumbCacheKey(e, 640))
        }
        keys.forEach { thumbMemCache.remove(it) }
        Thread {
            runCatching {
                val dir = resolveLocalThumbCacheDir()
                keys.forEach { k ->
                    val f = File(dir, "$k.jpg")
                    if (f.exists()) f.delete()
                }
            }
        }.start()
    }

    private fun pruneOrphanThumbCacheAsync() {
        val snapshot = orderedImages
        Thread {
            runCatching {
                val dir = resolveLocalThumbCacheDir()
                val files = dir.listFiles()?.filter { it.isFile && it.name.endsWith(".jpg") } ?: return@runCatching
                if (files.isEmpty()) return@runCatching
                val validNames = HashSet<String>(snapshot.size * 3)
                for (entry in snapshot) {
                    validNames.add("${buildThumbCacheKey(entry, 320)}.jpg")
                    validNames.add("${buildThumbCacheKey(entry, 640)}.jpg")
                }
                val survivors = mutableListOf<File>()
                var totalBytes = 0L
                for (f in files) {
                    if (f.name !in validNames) {
                        f.delete()
                    } else {
                        survivors.add(f)
                        totalBytes += f.length()
                    }
                }
                // Safety cap: 150MB LRU eviction by lastModified
                val maxBytes = 150L * 1024L * 1024L
                if (totalBytes > maxBytes) {
                    survivors.sortBy { it.lastModified() }
                    for (f in survivors) {
                        if (totalBytes <= maxBytes) break
                        val len = f.length()
                        if (f.delete()) totalBytes -= len
                    }
                }
            }
        }.start()
    }

    private fun serveImageThumb(uri: Uri): WebResourceResponse {
        val maxSize = (uri.getQueryParameter("max")?.toIntOrNull() ?: 512).coerceIn(96, 2048)
        val entry = resolveEntryFromRequest(uri) ?: return emptyNotFound()
        return decodeEntryThumbCached(entry, maxSize)
    }

    /**
     * 全画面閲覧用：サムネイル変換や再圧縮を行わず、オリジナルの画像ファイルを無劣化でそのまま配信する。
     */
    private fun serveOriginalImage(uri: Uri): WebResourceResponse {
        val entry = resolveEntryFromRequest(uri) ?: return emptyNotFound()
        return try {
            val imageUri = entry.displayUri
            val stream = openImageStream(imageUri) ?: return emptyNotFound()
            val pathLower = imageUri.toString().lowercase(Locale.US)
            val mime = when {
                pathLower.endsWith(".png") -> "image/png"
                pathLower.endsWith(".webp") -> "image/webp"
                pathLower.endsWith(".gif") -> "image/gif"
                else -> contentResolver.getType(imageUri)?.takeIf { it.startsWith("image/") } ?: "image/jpeg"
            }
            val headers = mapOf(
                "Access-Control-Allow-Origin" to "*",
                "Cache-Control" to "no-store"
            )
            WebResourceResponse(mime, null, 200, "OK", headers, stream)
        } catch (_: Exception) {
            emptyNotFound()
        }
    }

    private fun serveSetCover(uri: Uri): WebResourceResponse {
        val setName = uri.getQueryParameter("name").orEmpty()
        val maxSize = (uri.getQueryParameter("max")?.toIntOrNull() ?: 384).coerceIn(128, 768)
        val set = DataManager.imageSetList.firstOrNull { it.name == setName } ?: return emptyNotFound()
        val firstMatch = set.filterImages(orderedImages).firstOrNull() ?: return emptyNotFound()
        return decodeEntryThumbCached(firstMatch, maxSize)
    }

    private fun serveBuilderThumb(uri: Uri): WebResourceResponse {
        val kind = uri.getQueryParameter("kind").orEmpty()
        val id = uri.getQueryParameter("id").orEmpty()
        val maxSize = (uri.getQueryParameter("max")?.toIntOrNull() ?: 256).coerceIn(96, 512)
        if (id.isBlank()) return emptyNotFound()
        val thumbUri: Uri = when (kind) {
            "card" -> PromptCardManager.promptCards.firstOrNull { it.id == id }?.thumbnailUri
            "preset" -> PresetManager.presets.firstOrNull { it.id == id }?.thumbnailUri
            "model" -> BaseModelManager.thumbnailFor(id)?.let { runCatching { Uri.parse(it) }.getOrNull() }
            else -> null
        } ?: return emptyNotFound()
        return decodeUriThumbCached(thumbUri, maxSize)
    }

    private fun decodeUriThumbCached(imageUri: Uri, maxDim: Int): WebResourceResponse {
        return try {
            val rawKey = "builder|$imageUri|$maxDim"
            val digest = MessageDigest.getInstance("MD5").digest(rawKey.toByteArray(Charsets.UTF_8))
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) sb.append(String.format(Locale.US, "%02x", b))
            val cacheKey = sb.toString()

            thumbMemCache.get(cacheKey)?.let { return jpegResponse(it) }

            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openImageStream(imageUri)?.use { BitmapFactory.decodeStream(it, null, boundsOpts) }
            val srcW = boundsOpts.outWidth
            val srcH = boundsOpts.outHeight
            if (srcW <= 0 || srcH <= 0) return emptyNotFound()

            var sample = 1
            while (srcW / sample > maxDim * 2 || srcH / sample > maxDim * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = openImageStream(imageUri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return emptyNotFound()

            val finalBitmap = if (decoded.width > maxDim || decoded.height > maxDim) {
                val scale = maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                val w = (decoded.width * scale).toInt().coerceAtLeast(1)
                val h = (decoded.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, w, h, true)
                if (scaled !== decoded) decoded.recycle()
                scaled
            } else {
                decoded
            }

            val baos = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
            finalBitmap.recycle()
            val bytes = baos.toByteArray()
            thumbMemCache.put(cacheKey, bytes)
            jpegResponse(bytes)
        } catch (_: Exception) {
            emptyNotFound()
        }
    }

    private fun jpegResponse(bytes: ByteArray): WebResourceResponse {
        val headers = mapOf(
            "Access-Control-Allow-Origin" to "*",
            "Cache-Control" to "public, max-age=86400"
        )
        return WebResourceResponse("image/jpeg", null, 200, "OK", headers, ByteArrayInputStream(bytes))
    }

    private fun decodeEntryThumbCached(entry: ImageEntry, maxDim: Int): WebResourceResponse {
        return try {
            val cacheKey = buildThumbCacheKey(entry, maxDim)

            // 1. RAMキャッシュ即返却
            thumbMemCache.get(cacheKey)?.let { return jpegResponse(it) }

            // 2. 永続ストレージキャッシュ（本体 or SDカード）から即返却
            val cacheDir = resolveLocalThumbCacheDir()
            val cacheFile = File(cacheDir, "$cacheKey.jpg")
            if (cacheFile.isFile && cacheFile.length() > 0L) {
                val diskBytes = runCatching { cacheFile.readBytes() }.getOrNull()
                if (diskBytes != null && diskBytes.isNotEmpty()) {
                    thumbMemCache.put(cacheKey, diskBytes)
                    return jpegResponse(diskBytes)
                }
            }

            // 3. 未キャッシュ時のみ原寸からサムネイル変換し、永続キャッシュへ保存
            val imageUri = entry.displayUri
            val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            openImageStream(imageUri)?.use { BitmapFactory.decodeStream(it, null, boundsOpts) }
            val srcW = boundsOpts.outWidth
            val srcH = boundsOpts.outHeight
            if (srcW <= 0 || srcH <= 0) return emptyNotFound()

            var sample = 1
            while (srcW / sample > maxDim * 2 || srcH / sample > maxDim * 2) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            }
            val decoded = openImageStream(imageUri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return emptyNotFound()

            val finalBitmap = if (decoded.width > maxDim || decoded.height > maxDim) {
                val scale = maxDim.toFloat() / maxOf(decoded.width, decoded.height).toFloat()
                val w = (decoded.width * scale).toInt().coerceAtLeast(1)
                val h = (decoded.height * scale).toInt().coerceAtLeast(1)
                val scaled = Bitmap.createScaledBitmap(decoded, w, h, true)
                if (scaled !== decoded) decoded.recycle()
                scaled
            } else {
                decoded
            }

            val baos = ByteArrayOutputStream()
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, 82, baos)
            finalBitmap.recycle()
            val bytes = baos.toByteArray()

            // アトミック書き込みで永続保存（クラウド非同期）
            runCatching {
                val tmp = File(cacheDir, "$cacheKey.${Thread.currentThread().id}.tmp")
                FileOutputStream(tmp).use { it.write(bytes) }
                if (!tmp.renameTo(cacheFile)) {
                    tmp.copyTo(cacheFile, overwrite = true)
                    tmp.delete()
                }
            }
            thumbMemCache.put(cacheKey, bytes)
            jpegResponse(bytes)
        } catch (_: Exception) {
            emptyNotFound()
        }
    }

    private fun openImageStream(uri: Uri) = when (uri.scheme?.lowercase(Locale.US)) {
        "file" -> uri.path?.let { File(it) }?.takeIf { it.isFile }?.let { FileInputStream(it) }
        else -> contentResolver.openInputStream(uri)
    }

    private fun emptyNotFound(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            404,
            "Not Found",
            mapOf("Access-Control-Allow-Origin" to "*"),
            ByteArrayInputStream(ByteArray(0))
        )
    }

    private fun createOverlayPill(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            textSize = 12.5f
            setTextColor(Color.parseColor("#F5F5F7"))
            setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD))
            background = GradientDrawable().apply {
                cornerRadius = dp(18).toFloat()
                setColor(Color.parseColor("#AA14141A"))
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
            setPadding(dp(13), dp(7), dp(13), dp(7))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
            setOnClickListener { onClick() }
        }
    }

    private fun openDefaultVisual() {
        startActivity(
            Intent(this, MainActivity::class.java)
                .putExtra(HomeSection.EXTRA_KEY, HomeSection.VISUAL.name)
                .putExtra(MainActivity.EXTRA_SECTION_ID, R.id.nav_all_images)
                .putExtra(MainActivity.EXTRA_FORCE_DEFAULT_ALL_IMAGES, true)
        )
    }

    private fun openDefaultVisualAndFinish() {
        openDefaultVisual()
        finish()
    }

    private fun openThemePicker() {
        LunarThemeManager.showThemePickerDialog(this) {
            if (LunarThemeManager.hasActiveVisualTheme(this)) {
                loadActiveTheme()
            } else {
                openDefaultVisualAndFinish()
            }
        }
    }

    private fun dp(v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics).toInt()

    override fun onResume() {
        super.onResume()
        PromptCardManager.loadCards(this)
        PresetManager.loadPresets(this)
        BaseModelManager.loadThumbs(this)
        refreshOrderedImages()
        if (::webView.isInitialized) {
            webView.onResume()
            webView.resumeTimers()
            webView.evaluateJavascript(
                "if (window.onLunarVisualResume) window.onLunarVisualResume(); if (window.onLunarBuilderUpdated) window.onLunarBuilderUpdated('resume');",
                null
            )
        }
    }

    override fun onPause() {
        if (::webView.isInitialized) {
            webView.onPause()
            webView.pauseTimers()
        }
        super.onPause()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.removeJavascriptInterface("LunarVisual")
            webView.destroy()
        }
        super.onDestroy()
    }

    private inner class VisualJsBridge {

        @JavascriptInterface
        fun getVisualDataJson(): String {
            refreshOrderedImages()
            val root = JSONObject()
            val themeMeta = LunarThemeManager.getActiveThemeMeta(this@VisualThemeActivity)
            root.put("themeId", activeThemeId)
            root.put("themeName", themeMeta?.name ?: activeThemeId)
            root.put("totalImages", orderedImages.size)

            val activeWallpaperUri = DataManager.getActiveWallpaperImage(this@VisualThemeActivity, false)?.uri?.toString()
            val activeIndex = orderedImages.indexOfFirst { it.uri.toString() == activeWallpaperUri }.coerceAtLeast(0)
            root.put("activeWallpaperIndex", if (orderedImages.isEmpty()) -1 else activeIndex)

            val imagesArr = JSONArray()
            val limit = minOf(orderedImages.size, 150)
            for (i in 0 until limit) {
                val entry = orderedImages[i]
                val obj = JSONObject()
                obj.put("index", i)
                obj.put("thumbUrl", "https://lunar.local/thumb?i=$i&max=480")
                obj.put("description", entry.description.orEmpty())
                obj.put("isActive", entry.isActive)
                val tagsArr = JSONArray()
                entry.tags.sorted().forEach { tagsArr.put(it) }
                obj.put("tags", tagsArr)
                imagesArr.put(obj)
            }
            root.put("images", imagesArr)

            val setsArr = JSONArray()
            DataManager.imageSetList.forEach { set ->
                val matched = set.filterImages(orderedImages)
                val setObj = JSONObject()
                setObj.put("name", set.name)
                setObj.put("count", matched.size)
                setObj.put("isActive", set.isActive)
                setObj.put("usage", set.usage.name)
                setObj.put("coverUrl", "https://lunar.local/set-cover?name=${Uri.encode(set.name)}&max=384")
                val tagArr = JSONArray()
                set.targetTags.sorted().forEach { tagArr.put(it) }
                setObj.put("tags", tagArr)
                val sampleIdxArr = JSONArray()
                matched.take(24).forEach { m ->
                    val idx = orderedImages.indexOfFirst { it.uri == m.uri }
                    if (idx >= 0) sampleIdxArr.put(idx)
                }
                setObj.put("sampleIndices", sampleIdxArr)
                setsArr.put(setObj)
            }
            root.put("sets", setsArr)
            root.put("pins", runCatching { JSONObject(LunarThemeManager.getDeskPinsJson(this@VisualThemeActivity)) }.getOrDefault(JSONObject()))
            return root.toString()
        }

        @JavascriptInterface
        fun saveDeskPin(slotKey: String, imageIndex: Int) {
            LunarThemeManager.saveDeskPin(this@VisualThemeActivity, slotKey, imageIndex)
        }

        @JavascriptInterface
        fun openImagePreview(albumName: String, startIndex: Int) {
            runOnUiThread {
                val intent = Intent(this@VisualThemeActivity, ImagePreviewActivity::class.java).apply {
                    putExtra("ALBUM_NAME", albumName)
                    putExtra("START_INDEX", startIndex.coerceAtLeast(0))
                }
                startActivity(intent)
            }
        }

        @JavascriptInterface
        fun openDefaultVisual() {
            runOnUiThread {
                this@VisualThemeActivity.openDefaultVisual()
            }
        }

        @JavascriptInterface
        fun openThemePicker() {
            runOnUiThread {
                this@VisualThemeActivity.openThemePicker()
            }
        }

        @JavascriptInterface
        fun showToast(message: String) {
            runOnUiThread {
                Toast.makeText(this@VisualThemeActivity, message, Toast.LENGTH_SHORT).show()
            }
        }

        @JavascriptInterface
        fun getFullVisualDataJson(): String {
            refreshOrderedImages()
            TagManager.loadTags(this@VisualThemeActivity)
            val root = JSONObject()
            val themeMeta = LunarThemeManager.getActiveThemeMeta(this@VisualThemeActivity)
            root.put("themeId", activeThemeId)
            root.put("themeName", themeMeta?.name ?: activeThemeId)
            root.put("totalImages", orderedImages.size)

            val activeWallpaperUri = DataManager.getActiveWallpaperImage(this@VisualThemeActivity, false)?.uri?.toString()
            val activeIndex = orderedImages.indexOfFirst { it.uri.toString() == activeWallpaperUri }.coerceAtLeast(0)
            root.put("activeWallpaperIndex", if (orderedImages.isEmpty()) -1 else activeIndex)

            val catsArr = JSONArray()
            TagManager.categories.forEach { cat ->
                val cObj = JSONObject()
                cObj.put("name", cat.name)
                cObj.put("parentCategoryName", cat.parentCategoryName ?: "")
                val tArr = JSONArray()
                cat.tags.forEach { tArr.put(it) }
                cObj.put("tags", tArr)
                catsArr.put(cObj)
            }
            root.put("categories", catsArr)

            val imagesArr = JSONArray()
            for (i in orderedImages.indices) {
                val entry = orderedImages[i]
                val uid = buildImageUid(entry)
                val obj = JSONObject()
                obj.put("index", i)
                obj.put("uid", uid)
                obj.put("thumbUrl", "https://lunar.local/thumb?k=$uid&max=320")
                obj.put("hiThumbUrl", "https://lunar.local/thumb?k=$uid&max=640")
                obj.put("fullUrl", "https://lunar.local/full?k=$uid")
                obj.put("description", entry.description.orEmpty())
                obj.put("isActive", entry.isActive)
                obj.put("isCropped", entry.cropRect != null || entry.croppedUri != null)
                obj.put("hasLinkedChat", !entry.linkedChatId.isNullOrBlank())
                obj.put("createdAtMs", entry.createdAtMs)
                obj.put("updatedAtMs", entry.updatedAtMs)
                val tagsArr = JSONArray()
                entry.tags.sorted().forEach { tagsArr.put(it) }
                obj.put("tags", tagsArr)
                val effArr = JSONArray()
                TagManager.getEffectiveTags(entry.tags).sorted().forEach { effArr.put(it) }
                obj.put("effectiveTags", effArr)
                imagesArr.put(obj)
            }
            root.put("images", imagesArr)

            val setsArr = JSONArray()
            DataManager.imageSetList.forEach { set ->
                val matched = set.filterImages(orderedImages)
                val setObj = JSONObject()
                setObj.put("name", set.name)
                setObj.put("count", matched.size)
                setObj.put("isActive", set.isActive)
                setObj.put("usage", set.usage.name)
                setObj.put("coverUrl", "https://lunar.local/set-cover?name=${Uri.encode(set.name)}&max=384")
                val tagArr = JSONArray()
                set.targetTags.sorted().forEach { tagArr.put(it) }
                setObj.put("tags", tagArr)
                val sampleIdxArr = JSONArray()
                matched.take(24).forEach { m ->
                    val idx = orderedImages.indexOfFirst { it.uri == m.uri }
                    if (idx >= 0) sampleIdxArr.put(idx)
                }
                setObj.put("sampleIndices", sampleIdxArr)
                setsArr.put(setObj)
            }
            root.put("sets", setsArr)
            root.put("pins", runCatching { JSONObject(LunarThemeManager.getDeskPinsJson(this@VisualThemeActivity)) }.getOrDefault(JSONObject()))
            root.put("smartViews", runCatching { JSONArray(getSmartViewsJson()) }.getOrDefault(JSONArray()))
            return root.toString()
        }

        private fun openChatForEntry(entry: ImageEntry) {
            val intent = Intent(this@VisualThemeActivity, ChatOverlayActivity::class.java).apply {
                putExtra("IMAGE_URI", entry.uri.toString())
            }
            startActivity(intent)
        }

        private fun openTagEditorForEntry(entry: ImageEntry) {
            val intent = Intent(this@VisualThemeActivity, ImageTagEditorActivity::class.java).apply {
                putExtra("IMAGE_URI", entry.uri.toString())
            }
            startActivity(intent)
        }

        private fun toggleActiveForEntry(entry: ImageEntry): Boolean {
            entry.isActive = !entry.isActive
            DataManager.saveData(this@VisualThemeActivity)
            sendBroadcast(Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                setPackage(packageName)
            })
            return entry.isActive
        }

        private fun notifyWebViewImageDeleted(deletedUid: String) {
            val quoted = JSONObject.quote(deletedUid)
            webView.evaluateJavascript(
                "(function(){ if (typeof window.onLunarVisualImageDeleted === 'function') { window.onLunarVisualImageDeleted($quoted); } else if (typeof window.onLunarVisualForceReload === 'function') { window.onLunarVisualForceReload(); } else if (typeof window.onLunarVisualResume === 'function') { window.onLunarVisualResume(); } })();",
                null
            )
        }

        private fun confirmAndDeleteEntry(entry: ImageEntry) {
            val deletedUid = buildImageUid(entry)
            AlertDialog.Builder(this@VisualThemeActivity)
                .setTitle("画像の削除")
                .setMessage("選択した画像をどうしますか？")
                .setPositiveButton("リストから外す") { _, _ ->
                    GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, entry.uri)
                    DataManager.allImages.remove(entry)
                    DataManager.saveData(this@VisualThemeActivity)
                    deleteThumbFilesForEntries(listOf(entry))
                    refreshOrderedImages()
                    Toast.makeText(this@VisualThemeActivity, "リストから除外しました。", Toast.LENGTH_SHORT).show()
                    notifyWebViewImageDeleted(deletedUid)
                }
                .setNeutralButton("ファイルごと削除") { _, _ ->
                    imageDeletionRequester.request(listOf(entry)) { outcome ->
                        if (outcome.deleted.isNotEmpty()) {
                            GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, entry.uri)
                            DataManager.allImages.remove(entry)
                            DataManager.saveData(this@VisualThemeActivity)
                            deleteThumbFilesForEntries(listOf(entry))
                            refreshOrderedImages()
                            Toast.makeText(this@VisualThemeActivity, "ファイルを削除しました。", Toast.LENGTH_SHORT).show()
                            notifyWebViewImageDeleted(deletedUid)
                        } else {
                            Toast.makeText(
                                this@VisualThemeActivity,
                                ImageDeleteReportPolicy.singleFailure(outcome.userDeclined),
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
                .setNegativeButton("キャンセル", null)
                .show()
        }

        @JavascriptInterface
        fun openImageChat(imageIndex: Int) {
            runOnUiThread {
                val entry = orderedImages.getOrNull(imageIndex) ?: return@runOnUiThread
                openChatForEntry(entry)
            }
        }

        @JavascriptInterface
        fun openImageChatByUid(uid: String) {
            runOnUiThread {
                val entry = imagesByUid[uid] ?: return@runOnUiThread
                openChatForEntry(entry)
            }
        }

        @JavascriptInterface
        fun openTagEditor(imageIndex: Int) {
            runOnUiThread {
                val entry = orderedImages.getOrNull(imageIndex) ?: return@runOnUiThread
                openTagEditorForEntry(entry)
            }
        }

        @JavascriptInterface
        fun openTagEditorByUid(uid: String) {
            runOnUiThread {
                val entry = imagesByUid[uid] ?: return@runOnUiThread
                openTagEditorForEntry(entry)
            }
        }

        @JavascriptInterface
        fun toggleImageActive(imageIndex: Int): Boolean {
            val entry = orderedImages.getOrNull(imageIndex) ?: return false
            return toggleActiveForEntry(entry)
        }

        @JavascriptInterface
        fun toggleImageActiveByUid(uid: String): Boolean {
            val entry = imagesByUid[uid] ?: return false
            return toggleActiveForEntry(entry)
        }

        @JavascriptInterface
        fun deleteImage(imageIndex: Int) {
            runOnUiThread {
                val entry = orderedImages.getOrNull(imageIndex) ?: return@runOnUiThread
                confirmAndDeleteEntry(entry)
            }
        }

        @JavascriptInterface
        fun deleteImageByUid(uid: String) {
            runOnUiThread {
                val entry = imagesByUid[uid] ?: return@runOnUiThread
                confirmAndDeleteEntry(entry)
            }
        }

        @JavascriptInterface
        fun getLibraryRevision(): String {
            refreshOrderedImages()
            val list = orderedImages
            val activeWpUri = DataManager.getActiveWallpaperImage(this@VisualThemeActivity, false)?.uri?.toString().orEmpty()
            var hash = 17L
            for (e in list) {
                hash = hash * 31L + e.uri.toString().hashCode()
                hash = hash * 31L + (if (e.isActive) 1L else 0L)
                hash = hash * 31L + e.tags.size
                hash = hash * 31L + e.updatedAtMs
            }
            return "${list.size}|${activeWpUri.hashCode()}|$hash"
        }

        @JavascriptInterface
        fun toggleImageTagByUid(uid: String, tag: String): Boolean {
            val cleanTag = tag.trim()
            if (cleanTag.isEmpty()) return false
            val entry = imagesByUid[uid] ?: return false
            val added = if (entry.tags.contains(cleanTag)) {
                entry.tags.remove(cleanTag)
                false
            } else {
                entry.tags.add(cleanTag)
                true
            }
            entry.updatedAtMs = System.currentTimeMillis()
            DataManager.saveData(this@VisualThemeActivity)
            refreshOrderedImages()
            return added
        }

        private fun parseUidList(uidsJson: String): List<ImageEntry> {
            val arr = runCatching { JSONArray(uidsJson) }.getOrNull() ?: return emptyList()
            val map = imagesByUid
            val result = mutableListOf<ImageEntry>()
            val seen = HashSet<String>()
            for (i in 0 until arr.length()) {
                val u = arr.optString(i)
                if (u.isNotBlank() && seen.add(u)) {
                    map[u]?.let { result.add(it) }
                }
            }
            return result
        }

        @JavascriptInterface
        fun batchSetActiveByUids(uidsJson: String, isActive: Boolean): Int {
            val entries = parseUidList(uidsJson)
            if (entries.isEmpty()) return 0
            val now = System.currentTimeMillis()
            entries.forEach {
                it.isActive = isActive
                it.updatedAtMs = now
            }
            DataManager.saveData(this@VisualThemeActivity)
            refreshOrderedImages()
            sendBroadcast(Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                setPackage(packageName)
            })
            return entries.size
        }

        @JavascriptInterface
        fun batchAddTagByUids(uidsJson: String, tag: String): Int {
            val cleanTag = tag.trim()
            if (cleanTag.isEmpty()) return 0
            val entries = parseUidList(uidsJson)
            if (entries.isEmpty()) return 0
            val now = System.currentTimeMillis()
            var changed = 0
            entries.forEach {
                if (it.tags.add(cleanTag)) {
                    it.updatedAtMs = now
                    changed++
                }
            }
            if (changed > 0) {
                DataManager.saveData(this@VisualThemeActivity)
                refreshOrderedImages()
            }
            return changed
        }

        @JavascriptInterface
        fun batchDeleteByUids(uidsJson: String) {
            runOnUiThread {
                val entries = parseUidList(uidsJson)
                if (entries.isEmpty()) return@runOnUiThread
                val count = entries.size
                AlertDialog.Builder(this@VisualThemeActivity)
                    .setTitle("${count}枚の画像を削除")
                    .setMessage("選択した${count}枚の画像をどうしますか？")
                    .setPositiveButton("リストから外す") { _, _ ->
                        entries.forEach { e ->
                            GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, e.uri)
                            DataManager.allImages.remove(e)
                        }
                        DataManager.saveData(this@VisualThemeActivity)
                        deleteThumbFilesForEntries(entries)
                        refreshOrderedImages()
                        Toast.makeText(this@VisualThemeActivity, "${count}枚をリストから除外しました。", Toast.LENGTH_SHORT).show()
                        notifyWebViewImageDeleted("")
                    }
                    .setNeutralButton("ファイルごと削除") { _, _ ->
                        imageDeletionRequester.request(entries) { outcome ->
                            if (outcome.deleted.isNotEmpty()) {
                                outcome.deleted.forEach { e ->
                                    GeneratedImageDraftStore.deleteImageAndMaybeChat(this@VisualThemeActivity, e.uri)
                                    DataManager.allImages.remove(e)
                                }
                                DataManager.saveData(this@VisualThemeActivity)
                                deleteThumbFilesForEntries(outcome.deleted)
                                refreshOrderedImages()
                                Toast.makeText(this@VisualThemeActivity, "${outcome.deleted.size}枚のファイルを削除しました。", Toast.LENGTH_SHORT).show()
                                notifyWebViewImageDeleted("")
                            } else {
                                Toast.makeText(
                                    this@VisualThemeActivity,
                                    ImageDeleteReportPolicy.singleFailure(outcome.userDeclined),
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }
                    .setNegativeButton("キャンセル", null)
                    .show()
            }
        }

        @JavascriptInterface
        fun getSmartViewsJson(): String {
            val prefs = getSharedPreferences("lunar_theme_prefs", Context.MODE_PRIVATE)
            return prefs.getString("smart_prism_views_json", "[]")?.takeIf { it.isNotBlank() } ?: "[]"
        }

        @JavascriptInterface
        fun saveSmartViewsJson(json: String) {
            val clean = runCatching { JSONArray(json).toString() }.getOrDefault("[]")
            getSharedPreferences("lunar_theme_prefs", Context.MODE_PRIVATE)
                .edit()
                .putString("smart_prism_views_json", clean)
                .apply()
        }

        // ===== Prompt Builder Bridge =====

        private fun loadBuilderGenSettings(): BuilderGenSettingPolicy.Settings {
            val prefs = getSharedPreferences("settings", Context.MODE_PRIVATE)
            return BuilderGenSettingPolicy.sanitize(
                BuilderGenSettingPolicy.Settings(
                    width = prefs.getInt("gen_width", BuilderGenSettingPolicy.DEFAULT_WIDTH),
                    height = prefs.getInt("gen_height", BuilderGenSettingPolicy.DEFAULT_HEIGHT),
                    steps = prefs.getInt("gen_steps", BuilderGenSettingPolicy.DEFAULT_STEPS),
                    batch = prefs.getInt("gen_batch_count", BuilderGenSettingPolicy.DEFAULT_BATCH),
                    sampler = prefs.getString("gen_sampler", BuilderGenSettingPolicy.DEFAULT_SAMPLER)
                        ?: BuilderGenSettingPolicy.DEFAULT_SAMPLER
                )
            )
        }

        private fun saveBuilderGenSettings(settings: BuilderGenSettingPolicy.Settings) {
            val clean = BuilderGenSettingPolicy.sanitize(settings)
            getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
                .putInt("gen_width", clean.width)
                .putInt("gen_height", clean.height)
                .putInt("gen_steps", clean.steps)
                .putInt("gen_batch_count", clean.batch)
                .putString("gen_sampler", clean.sampler)
                .apply()
        }

        private fun notifyBuilderUpdated(reason: String) {
            runOnUiThread {
                if (::webView.isInitialized) {
                    val safe = reason.replace("'", "")
                    webView.evaluateJavascript(
                        "if (window.onLunarBuilderUpdated) window.onLunarBuilderUpdated('$safe');",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun getBuilderDataJson(): String {
            val root = JSONObject()

            val modelsArr = JSONArray()
            BaseModelManager.models.forEach { m ->
                modelsArr.put(JSONObject().apply {
                    put("name", m.name)
                    put("displayName", BaseModelManager.displayName(m.name))
                    put("hasThumb", !BaseModelManager.thumbnailFor(m.name).isNullOrBlank())
                })
            }
            root.put("baseModels", JSONObject().apply {
                put("activeName", BaseModelManager.activeName ?: "")
                put("activeDisplayName", BaseModelManager.activeName?.let { BaseModelManager.displayName(it) } ?: "")
                put("models", modelsArr)
            })

            val presetsArr = JSONArray()
            PresetManager.presets.forEach { p ->
                val statesObj = JSONObject()
                p.activePromptStates.forEach { (k, v) -> statesObj.put(k, v) }
                val randArr = JSONArray()
                p.randomEnabledCategories.forEach { randArr.put(it) }
                presetsArr.put(JSONObject().apply {
                    put("id", p.id)
                    put("name", p.name)
                    put("category", p.category)
                    put("activePromptStates", statesObj)
                    put("width", p.width)
                    put("height", p.height)
                    put("steps", p.steps)
                    put("batchCount", p.batchCount)
                    put("sampler", p.sampler)
                    put("randomEnabledCategories", randArr)
                    put("hasThumb", p.thumbnailUri != null)
                })
            }
            root.put("presets", presetsArr)
            root.put("presetCategories", JSONArray(PresetManager.categoryOrder.toList()))
            root.put("presetCollapsed", JSONArray(PresetManager.collapsedCategories.toList()))

            val cardsArr = JSONArray()
            PromptCardManager.promptCards.forEach { c ->
                cardsArr.put(JSONObject().apply {
                    put("id", c.id)
                    put("label", c.label)
                    put("mainPrompt", c.mainPrompt)
                    put("negativePrompt", c.negativePrompt)
                    put("category", c.category)
                    put("appliedTags", JSONArray(c.appliedTags.toList()))
                    put("useIndividualRandomizer", c.useIndividualRandomizer)
                    put("randomizerProbability", c.randomizerProbability)
                    put("hasThumb", c.thumbnailUri != null)
                })
            }
            root.put("cards", cardsArr)
            root.put("cardCategories", JSONArray(PromptCardManager.categoryOrder.toList()))
            root.put("cardCollapsed", JSONArray(PromptCardManager.collapsedCategories.toList()))

            val levelsObj = JSONObject()
            PromptCardManager.selectionLevels.forEach { (id, lv) ->
                if (lv > 0) levelsObj.put(id, lv)
            }
            root.put("selectionLevels", levelsObj)
            root.put("randomEnabledCategories", JSONArray(PromptCardManager.randomEnabledCategories.toList()))
            root.put("randomizerIncludedIds", JSONArray(PromptCardManager.randomizerIncludedIds.toList()))

            val gen = loadBuilderGenSettings()
            root.put("settings", JSONObject().apply {
                put("width", gen.width)
                put("height", gen.height)
                put("steps", gen.steps)
                put("batchCount", gen.batch)
                put("sampler", gen.sampler)
            })
            root.put("samplers", JSONArray(BuilderGenSettingPolicy.SAMPLERS))
            val sizePresetsArr = JSONArray()
            BuilderGenSettingPolicy.SIZE_PRESETS.forEach { sp ->
                sizePresetsArr.put(JSONObject().apply {
                    put("label", sp.label)
                    put("width", sp.width)
                    put("height", sp.height)
                })
            }
            root.put("sizePresets", sizePresetsArr)

            val isGenerating = GenerationProgressManager.state.value.isGenerating ||
                GenerationAgentClient.hasPendingJob(this@VisualThemeActivity) ||
                GenerationAgentClient.hasPendingInsertion(this@VisualThemeActivity)
            root.put("isGenerating", isGenerating)
            return root.toString()
        }

        @JavascriptInterface
        fun refreshBaseModels() {
            lifecycleScope.launch {
                runCatching {
                    BaseModelManager.load(this@VisualThemeActivity)
                }.onFailure { err ->
                    if (err is CancellationException) throw err
                    runOnUiThread {
                        Toast.makeText(
                            this@VisualThemeActivity,
                            "PCからベースモデルを取得できませんでした",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                }
                notifyBuilderUpdated("models")
            }
        }

        @JavascriptInterface
        fun selectBaseModel(name: String) {
            if (name.isBlank()) return
            lifecycleScope.launch {
                val switched = runCatching {
                    BaseModelManager.select(this@VisualThemeActivity, name)
                }.getOrNull()
                runOnUiThread {
                    val msg = if (switched != null) {
                        "モデル切替: ${BaseModelManager.displayName(switched)}"
                    } else {
                        "モデル切替に失敗しました"
                    }
                    Toast.makeText(this@VisualThemeActivity, msg, Toast.LENGTH_SHORT).show()
                }
                notifyBuilderUpdated("models")
            }
        }

        @JavascriptInterface
        fun setCardLevel(cardId: String, level: Int): Boolean {
            if (cardId.isBlank()) return false
            if (level <= 0) {
                PromptCardManager.selectionLevels.remove(cardId)
            } else {
                PromptCardManager.selectionLevels[cardId] = level.coerceIn(1, 3)
            }
            PromptCardManager.saveInteractiveState(this@VisualThemeActivity)
            return true
        }

        @JavascriptInterface
        fun toggleCategoryRandom(category: String): Boolean {
            if (category.isBlank()) return false
            PromptCardManager.toggleRandom(this@VisualThemeActivity, category)
            return PromptCardManager.randomEnabledCategories.contains(category)
        }

        @JavascriptInterface
        fun toggleCardCategoryCollapsed(category: String): Boolean {
            if (category.isBlank()) return false
            PromptCardManager.toggleCollapsed(this@VisualThemeActivity, category)
            return PromptCardManager.collapsedCategories.contains(category)
        }

        @JavascriptInterface
        fun togglePresetCategoryCollapsed(category: String): Boolean {
            if (category.isBlank()) return false
            PresetManager.toggleCollapsed(this@VisualThemeActivity, category)
            return PresetManager.collapsedCategories.contains(category)
        }

        @JavascriptInterface
        fun resetBuilderSelection() {
            PromptCardManager.selectionLevels.clear()
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.saveInteractiveState(this@VisualThemeActivity)
        }

        @JavascriptInterface
        fun applyBuilderPreset(presetId: String): Boolean {
            val preset = PresetManager.presets.firstOrNull { it.id == presetId } ?: return false
            val validCardIds = PromptCardManager.promptCards.mapTo(mutableSetOf()) { it.id }
            PromptCardManager.selectionLevels.clear()
            preset.activePromptStates.forEach { (id, lv) ->
                if (id in validCardIds && lv > 0) {
                    PromptCardManager.selectionLevels[id] = lv.coerceIn(1, 3)
                }
            }
            PromptCardManager.randomEnabledCategories.clear()
            PromptCardManager.randomEnabledCategories.addAll(preset.randomEnabledCategories)
            PromptCardManager.saveInteractiveState(this@VisualThemeActivity)
            saveBuilderGenSettings(
                BuilderGenSettingPolicy.Settings(
                    width = preset.width,
                    height = preset.height,
                    steps = preset.steps,
                    batch = preset.batchCount,
                    sampler = preset.sampler
                )
            )
            return true
        }

        @JavascriptInterface
        fun saveBuilderPreset(name: String, category: String): String {
            val cleanName = name.trim()
            if (cleanName.isEmpty()) return ""
            val cleanCat = category.trim().ifEmpty { PresetManager.categoryOrder.firstOrNull() ?: "未分類" }
            val gen = loadBuilderGenSettings()
            val preset = Preset(
                id = UUID.randomUUID().toString(),
                name = cleanName,
                category = cleanCat,
                activePromptStates = PromptCardManager.selectionLevels.filterValues { it > 0 }.toMap(),
                width = gen.width,
                height = gen.height,
                steps = gen.steps,
                batchCount = gen.batch,
                sampler = gen.sampler,
                randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
                thumbnailUri = null
            )
            PresetManager.addPreset(this@VisualThemeActivity, preset)
            return preset.id
        }

        @JavascriptInterface
        fun deleteBuilderPreset(presetId: String): Boolean {
            val preset = PresetManager.presets.firstOrNull { it.id == presetId } ?: return false
            PresetManager.deletePreset(this@VisualThemeActivity, preset)
            return true
        }

        @JavascriptInterface
        fun updateGenSettings(width: Int, height: Int, steps: Int, batchCount: Int, sampler: String) {
            saveBuilderGenSettings(
                BuilderGenSettingPolicy.Settings(
                    width = width,
                    height = height,
                    steps = steps,
                    batch = batchCount,
                    sampler = sampler
                )
            )
        }

        @JavascriptInterface
        fun openGeneratedViewer() {
            runOnUiThread {
                startActivity(Intent(this@VisualThemeActivity, GeneratedFolderPickerActivity::class.java))
            }
        }

        @JavascriptInterface
        fun openGenerationProgress() {
            runOnUiThread {
                startActivity(
                    Intent(this@VisualThemeActivity, GenerationProgressActivity::class.java).apply {
                        flags = Intent.FLAG_ACTIVITY_REORDER_TO_FRONT
                    }
                )
            }
        }

        @JavascriptInterface
        fun startPcGeneration() {
            runOnUiThread {
                if (GenerationProgressManager.state.value.isGenerating ||
                    GenerationAgentClient.hasPendingJob(this@VisualThemeActivity) ||
                    GenerationAgentClient.hasPendingInsertion(this@VisualThemeActivity)
                ) {
                    AlertDialog.Builder(this@VisualThemeActivity)
                        .setTitle("生成中の操作")
                        .setItems(arrayOf("進捗画面を開く", "この1枚で終了", "今すぐ中断")) { _, action ->
                            when (action) {
                                0 -> openGenerationProgress()
                                1 -> GenerationProgressManager.shouldStopGracefully = true
                                2 -> GenerationProgressManager.shouldInterrupt = true
                            }
                        }
                        .show()
                    return@runOnUiThread
                }

                val selectedCards = PromptCardManager.promptCards.mapNotNull { card ->
                    val lv = PromptCardManager.selectionLevels[card.id] ?: 0
                    if (lv > 0) card to lv else null
                }
                if (selectedCards.isEmpty() && PromptCardManager.randomEnabledCategories.isEmpty()) {
                    Toast.makeText(
                        this@VisualThemeActivity,
                        "プロンプトカードを選ぶか、カテゴリランダムをONにしてください。",
                        Toast.LENGTH_SHORT
                    ).show()
                    return@runOnUiThread
                }

                val gen = loadBuilderGenSettings()
                val startSnapshot = GeneratedImageTagBinding.snapshotAtStart(
                    selected = selectedCards,
                    roster = PromptCardManager.promptCards.toList(),
                    randomEnabledCategories = PromptCardManager.randomEnabledCategories.toSet(),
                    randomizerIncludedIds = PromptCardManager.randomizerIncludedIds.toSet(),
                    width = gen.width,
                    height = gen.height,
                    steps = gen.steps,
                    sampler = gen.sampler,
                    batchCount = gen.batch
                )
                val preparedImages = GeneratedImageTagBinding.buildPreparedImages(
                    startSnapshot,
                    chance = { Random.nextInt(100) },
                    pickIndex = { size -> Random.nextInt(size) }
                )
                val totalImages = preparedImages.size

                GenerationProgressManager.startGeneration(batchMode = true, total = totalImages.coerceAtLeast(1))
                notifyBuilderUpdated("gen_start")
                startActivity(Intent(this@VisualThemeActivity, GenerationProgressActivity::class.java))

                lifecycleScope.launch {
                    val requests = preparedImages.map { prepared ->
                        AgentGenerationRequest(
                            prompt = prepared.prompt,
                            negativePrompt = prepared.negativePrompt,
                            width = startSnapshot.width,
                            height = startSnapshot.height,
                            steps = startSnapshot.steps,
                            samplerName = startSnapshot.sampler,
                            tags = TagManager.minimizeTags(prepared.tags.toSet()).toList(),
                            cardStates = prepared.cardStates,
                            randomPickedIds = prepared.randomPickedIds,
                            randomEnabledCategories = prepared.randomEnabledCategories
                        )
                    }

                    if (requests.isEmpty()) {
                        GenerationProgressManager.endGeneration(force = true)
                        notifyBuilderUpdated("gen_end")
                        Toast.makeText(
                            this@VisualThemeActivity,
                            "生成できるプロンプトがありません。",
                            Toast.LENGTH_LONG
                        ).show()
                        return@launch
                    }

                    val probe = GenerationAgentClient.probe(this@VisualThemeActivity)
                    if (probe.code == AgentConnectionClassifier.OK ||
                        probe.code == AgentConnectionClassifier.SD_DOWN
                    ) {
                        if (probe.code == AgentConnectionClassifier.SD_DOWN) {
                            Toast.makeText(
                                this@VisualThemeActivity,
                                "エージェントには届いたがSDが応答していない。キューには載せる。",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                        try {
                            val accepted = GenerationAgentClient.submit(this@VisualThemeActivity, requests)
                            LiveBatchCoordinator.recordInitial(
                                accepted.id,
                                preparedImages,
                                LiveBatchPromptPolicy.fingerprint(startSnapshot)
                            )
                            val completed = GenerationAgentClient.monitor(this@VisualThemeActivity, accepted)
                            val preparedForUrls = LiveBatchCoordinator.currentPrepared().ifEmpty { preparedImages }
                            val tagsByUrl = GeneratedImageTagBinding.tagsForCompletedUrls(completed.legacyImageUrls, preparedForUrls).toMap()
                            val cardsByUrl = GeneratedImageTagBinding.cardStatesForCompletedUrls(completed.legacyImageUrls, preparedForUrls).toMap()
                            completed.legacyImageUrls.forEachIndexed { order, url ->
                                val prepared = GeneratedImageTagBinding.taskIndexFromUrl(url)
                                    ?.let { preparedForUrls.getOrNull(it - 1) }
                                    ?: preparedForUrls.getOrNull(order)
                                GeneratedImageDraftStore.seedGeneratedSource(
                                    this@VisualThemeActivity,
                                    Uri.parse(url),
                                    tagsByUrl[url] ?: prepared?.tags.orEmpty(),
                                    cardsByUrl[url] ?: prepared?.cardStates.orEmpty(),
                                    prepared?.width?.takeIf { it > 0 } ?: startSnapshot.width,
                                    prepared?.height?.takeIf { it > 0 } ?: startSnapshot.height,
                                    prepared?.steps?.takeIf { it > 0 } ?: startSnapshot.steps,
                                    prepared?.sampler?.takeIf { it.isNotBlank() } ?: startSnapshot.sampler,
                                    prepared?.prompt,
                                    prepared?.randomPickedIds.orEmpty(),
                                    prepared?.randomEnabledCategories.orEmpty()
                                )
                            }
                            notifyBuilderUpdated("gen_done")
                            Toast.makeText(
                                this@VisualThemeActivity,
                                "PC生成完了: ${completed.completed}/${completed.total}枚（閲覧から確認できます）",
                                Toast.LENGTH_LONG
                            ).show()
                        } catch (error: Exception) {
                            if (error is CancellationException) throw error
                            GenerationProgressManager.endGeneration(force = true)
                            notifyBuilderUpdated("gen_end")
                            Log.e("VisualThemeBuilder", "PC agent job failed", error)
                            AgentConnectionUi.showDiagnosis(
                                this@VisualThemeActivity,
                                AgentConnectionLog.last ?: AgentConnectionClassifier.fromException(error),
                                "PC生成エージェントとの通信に失敗"
                            )
                        }
                    } else {
                        GenerationProgressManager.endGeneration(force = true)
                        notifyBuilderUpdated("gen_end")
                        AgentConnectionUi.showDiagnosis(
                            this@VisualThemeActivity,
                            probe,
                            "PC生成エージェントに接続できない"
                        )
                    }
                }
            }
        }

        // ===== Image Sets & Tags Management Bridge =====

        private fun notifyWallpaperChanged() {
            sendBroadcast(Intent("com.example.kennys_dokidoki_wallpaper.ACTION_WALLPAPER_CHANGED").apply {
                setPackage(packageName)
            })
        }

        @JavascriptInterface
        fun getImageSetsJson(): String {
            val arr = JSONArray()
            val images = orderedImages
            DataManager.imageSetList.forEach { set ->
                val matched = set.filterImages(images)
                val matchedUids = JSONArray()
                matched.forEach { matchedUids.put(buildImageUid(it)) }
                arr.put(JSONObject().apply {
                    put("name", set.name)
                    put("targetTags", JSONArray(set.targetTags.toList()))
                    put("matchMode", set.matchMode.name)
                    put("isActive", set.isActive)
                    put("isAutoGenerated", set.isAutoGenerated)
                    put("usage", set.usage.name)
                    put("count", matched.size)
                    put("hasCover", matched.isNotEmpty())
                    put("matchingUids", matchedUids)
                })
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun toggleImageSetActive(name: String): Boolean {
            val target = DataManager.imageSetList.firstOrNull { it.name == name } ?: return false
            target.isActive = !target.isActive
            DataManager.saveData(this@VisualThemeActivity)
            notifyWallpaperChanged()
            return target.isActive
        }

        @JavascriptInterface
        fun upsertImageSet(
            oldName: String,
            name: String,
            tagsJson: String,
            matchMode: String,
            usage: String,
            isActive: Boolean
        ): Boolean {
            val cleanName = name.trim()
            if (cleanName.isEmpty()) return false
            val tags = mutableSetOf<String>()
            runCatching {
                val arr = JSONArray(tagsJson)
                for (i in 0 until arr.length()) {
                    val t = arr.optString(i).trim()
                    if (t.isNotEmpty()) tags.add(t)
                }
            }
            val modeEnum = runCatching { MatchMode.valueOf(matchMode) }.getOrDefault(MatchMode.ANY)
            val usageEnum = runCatching { ImageSetUsage.valueOf(usage) }.getOrDefault(ImageSetUsage.BOTH)

            val existing = if (oldName.isNotBlank()) {
                DataManager.imageSetList.firstOrNull { it.name == oldName }
            } else {
                null
            }
            if (existing != null) {
                existing.name = cleanName
                existing.targetTags.clear()
                existing.targetTags.addAll(tags)
                existing.matchMode = modeEnum
                existing.usage = usageEnum
                existing.isActive = isActive
            } else {
                DataManager.imageSetList.add(
                    ImageSet(
                        name = cleanName,
                        targetTags = tags,
                        matchMode = modeEnum,
                        isActive = isActive,
                        isAutoGenerated = false,
                        usage = usageEnum
                    )
                )
            }
            DataManager.saveData(this@VisualThemeActivity)
            notifyWallpaperChanged()
            return true
        }

        @JavascriptInterface
        fun deleteImageSet(name: String): Boolean {
            val removed = DataManager.imageSetList.removeAll { it.name == name }
            if (removed) {
                DataManager.saveData(this@VisualThemeActivity)
                notifyWallpaperChanged()
            }
            return removed
        }

        @JavascriptInterface
        fun addTagToCategory(tagName: String, categoryName: String): Boolean {
            val cleanTag = tagName.trim()
            if (cleanTag.isEmpty()) return false
            val cleanCat = categoryName.trim().ifEmpty { "その他" }
            if (TagManager.allTags.contains(cleanTag)) return false
            var cat = TagManager.categories.firstOrNull { it.name == cleanCat }
            if (cat == null) {
                cat = TagCategory(cleanCat)
                TagManager.categories.add(cat)
            }
            cat.tags.add(cleanTag)
            TagManager.saveTags(this@VisualThemeActivity)
            return true
        }

        @JavascriptInterface
        fun renameTagGlobal(oldName: String, newName: String): Boolean {
            val oldClean = oldName.trim()
            val newClean = newName.trim()
            if (oldClean.isEmpty() || newClean.isEmpty() || oldClean == newClean) return false
            TagManager.renameTag(this@VisualThemeActivity, oldClean, newClean)
            var dataChanged = false
            val now = System.currentTimeMillis()
            DataManager.allImages.forEach { img ->
                if (img.tags.remove(oldClean)) {
                    img.tags.add(newClean)
                    img.updatedAtMs = now
                    dataChanged = true
                }
            }
            DataManager.imageSetList.forEach { set ->
                if (set.targetTags.remove(oldClean)) {
                    set.targetTags.add(newClean)
                    dataChanged = true
                }
            }
            if (dataChanged) {
                DataManager.saveData(this@VisualThemeActivity)
                refreshOrderedImages()
            }
            return true
        }

        @JavascriptInterface
        fun moveTagToCategory(tagName: String, targetCategory: String): Boolean {
            val cleanTag = tagName.trim()
            val cleanCat = targetCategory.trim()
            if (cleanTag.isEmpty() || cleanCat.isEmpty()) return false
            TagManager.categories.forEach { it.tags.remove(cleanTag) }
            var dest = TagManager.categories.firstOrNull { it.name == cleanCat }
            if (dest == null) {
                dest = TagCategory(cleanCat)
                TagManager.categories.add(dest)
            }
            if (!dest.tags.contains(cleanTag)) {
                dest.tags.add(cleanTag)
            }
            TagManager.saveTags(this@VisualThemeActivity)
            return true
        }

        @JavascriptInterface
        fun deleteTagGlobal(tagName: String): Boolean {
            val cleanTag = tagName.trim()
            if (cleanTag.isEmpty()) return false
            TagManager.deleteTag(this@VisualThemeActivity, cleanTag)
            var dataChanged = false
            val now = System.currentTimeMillis()
            DataManager.allImages.forEach { img ->
                if (img.tags.remove(cleanTag)) {
                    img.updatedAtMs = now
                    dataChanged = true
                }
            }
            DataManager.imageSetList.forEach { set ->
                if (set.targetTags.remove(cleanTag)) {
                    dataChanged = true
                }
            }
            if (dataChanged) {
                DataManager.saveData(this@VisualThemeActivity)
                refreshOrderedImages()
            }
            return true
        }

        @JavascriptInterface
        fun addTagCategory(categoryName: String): Boolean {
            val clean = categoryName.trim()
            if (clean.isEmpty()) return false
            if (TagManager.categories.any { it.name == clean }) return false
            TagManager.addCategory(this@VisualThemeActivity, clean)
            return true
        }

        @JavascriptInterface
        fun deleteTagCategory(categoryName: String): Boolean {
            val clean = categoryName.trim()
            if (clean.isEmpty() || clean == "その他") return false
            if (TagManager.categories.none { it.name == clean }) return false
            TagManager.deleteCategory(this@VisualThemeActivity, clean)
            return true
        }

        @JavascriptInterface
        fun openNativeSection(section: String) {
            val sectionId = when (section.trim().lowercase(Locale.US)) {
                "sets", "image_sets" -> R.id.nav_sets
                "tags", "tag_prompts" -> R.id.nav_tag_prompts
                "builder", "generation" -> R.id.nav_builder
                else -> R.id.nav_all_images
            }
            runOnUiThread {
                val intent = Intent(this@VisualThemeActivity, MainActivity::class.java).apply {
                    putExtra(MainActivity.EXTRA_SECTION_ID, sectionId)
                    putExtra(MainActivity.EXTRA_FORCE_DEFAULT_ALL_IMAGES, false)
                    addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or Intent.FLAG_ACTIVITY_NO_ANIMATION)
                }
                startActivity(intent)
                @Suppress("DEPRECATION")
                overridePendingTransition(0, 0)
            }
        }

        @JavascriptInterface
        fun close() {
            runOnUiThread { finish() }
        }
    }
}
