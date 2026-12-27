package com.turbobrowser.app

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.webkit.CookieManager
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.regex.Pattern

data class SaverMediaOption(
    val label: String,
    val url: String,
    val extension: String,
    val mimeType: String,
    val isAudio: Boolean = false,
    val isThumbnail: Boolean = false,
    val headers: Map<String, String> = emptyMap(),
    val pairedAudioUrl: String? = null,
    val pairedAudioHeaders: Map<String, String> = emptyMap(),
    val expectedBytes: Long = 0L,
    val allowCookieFallback: Boolean = false,
    val extractAudioOnly: Boolean = false,
    val useYtDlp: Boolean = false,
    val ytDlpMode: String = ""
)

data class SaverResolveResult(
    val sourceUrl: String,
    val platform: String,
    val title: String,
    val thumbnailUrl: String,
    val options: List<SaverMediaOption>,
    val fallbackMessage: String? = null,
    val needsBrowserExtraction: Boolean = false,
    val preferredSniffUrl: String = ""
)

data class SaverDownloadProgress(
    val title: String,
    val stage: String,
    val percent: Int, // 0..100, -1 if indeterminate
    val downloadedBytes: Long,
    val totalBytes: Long
)

data class SaverDownloadResult(
    val success: Boolean,
    val fileName: String = "",
    val savedUri: String = "",
    val sizeBytes: Long = 0L,
    val errorMessage: String = ""
)

object TurboSaverEngine {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()

    const val MOBILE_UA =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"
    const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"

    private const val YT_VR_UA =
        "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"
    private const val YT_ANDROID_UA =
        "com.google.android.youtube/20.10.38 (Linux; U; Android 14) gzip"
    private const val YT_IOS_UA =
        "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_1_0 like Mac OS X;)"

    private val initLock = Any()
    @Volatile private var ytDlpInitialized = false
    @Volatile private var ytDlpInitializing = false
    @Volatile private var activeYtDlpProcessId: String? = null

    fun isYtDlpReady(): Boolean = ytDlpInitialized

    fun warmUpEngineAsync(context: Context) {
        if (ytDlpInitialized || ytDlpInitializing) return
        val appCtx = context.applicationContext
        executor.execute {
            ensureYtDlpReady(appCtx)
        }
    }

    fun ensureYtDlpReady(context: Context): Boolean {
        if (ytDlpInitialized) return true
        synchronized(initLock) {
            if (ytDlpInitialized) return true
            ytDlpInitializing = true
            return try {
                val appCtx = context.applicationContext
                YoutubeDL.getInstance().init(appCtx)
                try {
                    FFmpeg.getInstance().init(appCtx)
                } catch (_: Exception) {
                }
                ytDlpInitialized = true
                true
            } catch (_: Exception) {
                false
            } finally {
                ytDlpInitializing = false
            }
        }
    }

    fun updateYtDlpEngine(context: Context, onDone: (success: Boolean, message: String) -> Unit) {
        val appCtx = context.applicationContext
        executor.execute {
            val ready = ensureYtDlpReady(appCtx)
            if (!ready) {
                mainHandler.post { onDone(false, "Universal engine init failed on this device.") }
                return@execute
            }
            try {
                val status = YoutubeDL.getInstance().updateYoutubeDL(appCtx, YoutubeDL.UpdateChannel.STABLE)
                val msg = when (status) {
                    YoutubeDL.UpdateStatus.DONE -> "Engine updated to latest yt-dlp!"
                    YoutubeDL.UpdateStatus.ALREADY_UP_TO_DATE -> "Engine is already up to date!"
                    else -> "Engine update finished."
                }
                mainHandler.post { onDone(true, msg) }
            } catch (e: Exception) {
                mainHandler.post { onDone(false, "Update failed: ${e.message ?: "Check internet connection"}") }
            }
        }
    }

    fun cancelActiveYtDlp() {
        val pid = activeYtDlpProcessId ?: return
        activeYtDlpProcessId = null
        executor.execute {
            try {
                YoutubeDL.getInstance().destroyProcessById(pid)
            } catch (_: Exception) {
            }
        }
    }

    fun detectPlatform(rawUrl: String): String {
        val u = rawUrl.lowercase()
        return when {
            u.contains("youtube.com") || u.contains("youtu.be") -> "YouTube"
            u.contains("instagram.com") || u.contains("instagr.am") -> "Instagram"
            u.contains("facebook.com") || u.contains("fb.watch") || u.contains("fb.com") -> "Facebook"
            u.contains("twitter.com") || u.contains("x.com") || u.contains("fxtwitter.com") || u.contains("vxtwitter.com") -> "X / Twitter"
            u.contains("tiktok.com") -> "TikTok"
            u.contains("reddit.com") || u.contains("redd.it") -> "Reddit"
            u.contains("pinterest.") || u.contains("pin.it") -> "Pinterest"
            u.contains("threads.net") || u.contains("threads.com") -> "Threads"
            u.contains("soundcloud.com") -> "SoundCloud"
            u.contains("vimeo.com") -> "Vimeo"
            u.contains("dailymotion.com") || u.contains("dai.ly") -> "Dailymotion"
            u.contains("snapchat.com") -> "Snapchat"
            u.contains("t.me/") || u.contains("telegram.me/") -> "Telegram"
            u.contains("sharechat.com") -> "ShareChat"
            u.contains("mojapp.in") -> "Moj"
            u.contains("myjosh.in") -> "Josh"
            u.contains("spotify.com") -> "Spotify"
            isDirectMediaUrl(u) -> "Direct Media"
            else -> "Web Media"
        }
    }

    fun isDirectMediaUrl(url: String): Boolean {
        val clean = url.lowercase().substringBefore("?").substringBefore("#")
        return listOf(".mp4", ".mov", ".mkv", ".webm", ".mp3", ".m4a", ".wav", ".jpg", ".jpeg", ".png", ".webp", ".gif", ".pdf")
            .any { clean.endsWith(it) }
    }

    fun extractFirstUrl(text: String): String {
        val matcher = Pattern.compile("(https?://[^\\s]+)").matcher(text)
        return if (matcher.find()) matcher.group(1).orEmpty().trimEnd('.', ',', ')') else text.trim()
    }

    /**
     * Strips streaming byte-range parameters from YouTube googlevideo and Instagram/Facebook CDN URLs
     * so we download the FULL video/audio file from byte 0 to completion.
     */
    fun cleanStreamUrl(rawUrl: String): String {
        return try {
            val lower = rawUrl.lowercase()
            val shouldStrip = lower.contains("googlevideo.com/videoplayback") ||
                lower.contains("cdninstagram.com") ||
                lower.contains("fbcdn.net")
            if (!shouldStrip) return rawUrl

            val uri = Uri.parse(rawUrl)
            val queryNames = uri.queryParameterNames
            if (queryNames.isEmpty()) return rawUrl

            val stripKeys = setOf("range", "rn", "rbuf", "bytestart", "byteend", "ump", "srfvp")
            if (queryNames.none { it.lowercase() in stripKeys }) return rawUrl

            val builder = uri.buildUpon().clearQuery()
            for (name in queryNames) {
                if (name.lowercase() in stripKeys) continue
                for (value in uri.getQueryParameters(name)) {
                    builder.appendQueryParameter(name, value)
                }
            }
            builder.build().toString()
        } catch (_: Exception) {
            rawUrl
        }
    }

    fun resolveLink(rawInput: String, onDone: (SaverResolveResult) -> Unit) {
        val trimmed = rawInput.trim()
        val url = extractFirstUrl(trimmed)
        if (url.isBlank() || (!url.startsWith("http://", true) && !url.startsWith("https://", true))) {
            onDone(
                SaverResolveResult(
                    sourceUrl = trimmed,
                    platform = "Link",
                    title = "Invalid Link",
                    thumbnailUrl = "",
                    options = emptyList(),
                    fallbackMessage = "Please paste a valid https:// link from YouTube, Instagram, X, Pinterest, Facebook, or direct media."
                )
            )
            return
        }

        val platform = detectPlatform(url)
        executor.execute {
            val baseResult = try {
                when {
                    isDirectMediaUrl(url) -> resolveDirectMedia(url, platform)
                    platform == "YouTube" -> resolveYouTube(url)
                    platform == "Instagram" -> resolveInstagram(url)
                    platform == "X / Twitter" -> resolveTwitter(url)
                    platform == "TikTok" -> resolveTikTok(url)
                    platform == "Reddit" -> resolveReddit(url)
                    platform == "Facebook" -> resolveFacebook(url)
                    else -> resolveWebOgMedia(url, platform)
                }
            } catch (_: Exception) {
                SaverResolveResult(
                    sourceUrl = url,
                    platform = platform,
                    title = "$platform Media",
                    thumbnailUrl = "",
                    options = emptyList(),
                    needsBrowserExtraction = false,
                    preferredSniffUrl = url
                )
            }
            val enriched = if (platform != "Direct Media" && platform != "Spotify") {
                appendUniversalEngineOptions(baseResult, url, platform)
            } else {
                baseResult
            }
            mainHandler.post { onDone(enriched) }
        }
    }

    /**
     * Appends embedded yt-dlp + FFmpeg universal download buttons so EVERY major platform
     * (YouTube, Instagram, X/Twitter, TikTok, Facebook, Reddit, SoundCloud, Threads, Vimeo, etc.)
     * always has guaranteed Best HD Video (MP4) + Music/Audio (MP3) downloads.
     */
    private fun appendUniversalEngineOptions(
        base: SaverResolveResult,
        sourceUrl: String,
        platform: String
    ): SaverResolveResult {
        val opts = base.options.toMutableList()
        val isAudioOnlyPlatform = platform == "SoundCloud"
        val hasYtDlp = opts.any { it.useYtDlp }
        if (!hasYtDlp) {
            if (!isAudioOnlyPlatform) {
                opts.add(
                    SaverMediaOption(
                        label = "Universal HD Video (Best MP4 · yt-dlp)",
                        url = sourceUrl,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        useYtDlp = true,
                        ytDlpMode = "video_best"
                    )
                )
                opts.add(
                    SaverMediaOption(
                        label = "Universal Video 720p (MP4 · Fast)",
                        url = sourceUrl,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        useYtDlp = true,
                        ytDlpMode = "video_720"
                    )
                )
            }
            opts.add(
                SaverMediaOption(
                    label = "Music / Audio MP3 (Best Quality · FFmpeg)",
                    url = sourceUrl,
                    extension = "mp3",
                    mimeType = "audio/mpeg",
                    isAudio = true,
                    useYtDlp = true,
                    ytDlpMode = "audio_mp3"
                )
            )
            if (isAudioOnlyPlatform) {
                opts.add(
                    SaverMediaOption(
                        label = "Music / Audio M4A (Original Stream)",
                        url = sourceUrl,
                        extension = "m4a",
                        mimeType = "audio/mp4",
                        isAudio = true,
                        useYtDlp = true,
                        ytDlpMode = "audio_m4a"
                    )
                )
            }
        }
        return base.copy(
            options = opts,
            // Do not force slow headless WebView sniffing when Universal yt-dlp options are already ready!
            needsBrowserExtraction = false,
            fallbackMessage = if (opts.any { !it.isThumbnail && !it.useYtDlp }) base.fallbackMessage else null
        )
    }

    private fun resolveDirectMedia(url: String, platform: String): SaverResolveResult {
        val cleaned = cleanStreamUrl(url)
        val cleanPath = cleaned.substringBefore("?").substringBefore("#")
        val fileName = cleanPath.substringAfterLast("/").ifBlank { "media_file" }
        val ext = cleanPath.substringAfterLast(".", "bin").lowercase()
        val mime = when (ext) {
            "mp4", "mov", "mkv", "webm" -> "video/$ext"
            "mp3" -> "audio/mpeg"
            "m4a" -> "audio/mp4"
            "wav" -> "audio/wav"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "gif" -> "image/gif"
            "pdf" -> "application/pdf"
            else -> "application/octet-stream"
        }
        val label = when {
            mime.startsWith("video/") -> "Download Video (${ext.uppercase()})"
            mime.startsWith("audio/") -> "Download Audio (${ext.uppercase()})"
            mime.startsWith("image/") -> "Download Image (${ext.uppercase()})"
            else -> "Download File (${ext.uppercase()})"
        }
        return SaverResolveResult(
            sourceUrl = url,
            platform = platform,
            title = fileName,
            thumbnailUrl = if (mime.startsWith("image/")) cleaned else "",
            options = listOf(SaverMediaOption(label, cleaned, ext, mime, isAudio = mime.startsWith("audio/"), allowCookieFallback = true))
        )
    }

    fun extractYouTubeVideoId(url: String): String {
        val patterns = listOf(
            "youtu\\.be/([A-Za-z0-9_-]{6,})",
            "youtube\\.com/watch\\?.*v=([A-Za-z0-9_-]{6,})",
            "youtube\\.com/shorts/([A-Za-z0-9_-]{6,})",
            "youtube\\.com/embed/([A-Za-z0-9_-]{6,})",
            "youtube\\.com/live/([A-Za-z0-9_-]{6,})"
        )
        for (p in patterns) {
            val m = Pattern.compile(p, Pattern.CASE_INSENSITIVE).matcher(url)
            if (m.find()) return m.group(1).orEmpty()
        }
        return ""
    }

    fun extractInstagramShortcode(url: String): String {
        val patterns = listOf(
            "instagram\\.com/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)",
            "instagr\\.am/(?:reel|reels|p|tv)/([A-Za-z0-9_-]+)"
        )
        for (p in patterns) {
            val m = Pattern.compile(p, Pattern.CASE_INSENSITIVE).matcher(url)
            if (m.find()) return m.group(1).orEmpty()
        }
        return ""
    }

    private fun fetchYouTubeOEmbedTitle(videoId: String): String {
        var conn: HttpURLConnection? = null
        return try {
            val watchUrl = URLEncoder.encode("https://www.youtube.com/watch?v=$videoId", "UTF-8")
            conn = (URL("https://www.youtube.com/oembed?url=$watchUrl&format=json").openConnection() as HttpURLConnection).apply {
                connectTimeout = 5000
                readTimeout = 6000
                setRequestProperty("User-Agent", DESKTOP_UA)
            }
            if (conn.responseCode in 200..299) {
                val txt = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                JSONObject(txt).optString("title", "").trim()
            } else ""
        } catch (_: Exception) {
            ""
        } finally {
            conn?.disconnect()
        }
    }

    private data class YtClientSpec(
        val name: String,
        val version: String,
        val clientId: String,
        val userAgent: String,
        val sendReferer: Boolean = false,
        val sendWebCookie: Boolean = false,
        val extraClientJson: JSONObject.() -> Unit = {}
    )

    private fun resolveYouTube(url: String): SaverResolveResult {
        val videoId = extractYouTubeVideoId(url)
        if (videoId.isBlank()) {
            return SaverResolveResult(
                sourceUrl = url,
                platform = "YouTube",
                title = "YouTube Link",
                thumbnailUrl = "",
                options = emptyList(),
                fallbackMessage = "Could not find a YouTube video ID in this link."
            )
        }

        val thumb = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg"
        var bestTitle = fetchYouTubeOEmbedTitle(videoId).ifBlank { "YouTube Video" }
        val options = mutableListOf<SaverMediaOption>()
        val seenUrls = HashSet<String>()

        // InnerTube clients in priority order. IMPORTANT: ANDROID_VR / IOS / ANDROID must NOT send WebView Referer/Cookie
        // to googlevideo.com or YouTube responds with HTTP 403 Forbidden!
        val clients = listOf(
            YtClientSpec("ANDROID_VR", "1.60.19", "28", YT_VR_UA) {
                put("androidSdkVersion", 32)
                put("deviceMake", "Oculus")
                put("deviceModel", "Quest 3")
                put("osName", "Android")
                put("osVersion", "12L")
            },
            YtClientSpec("IOS", "20.10.4", "5", YT_IOS_UA) {
                put("deviceMake", "Apple")
                put("deviceModel", "iPhone16,2")
                put("osName", "iPhone")
                put("osVersion", "18.1.0.22B83")
            },
            YtClientSpec("ANDROID", "20.10.38", "3", YT_ANDROID_UA) {
                put("androidSdkVersion", 34)
                put("osName", "Android")
                put("osVersion", "14")
            },
            YtClientSpec("TVHTML5_SIMPLY_EMBEDDED_PLAYER", "2.0", "85", DESKTOP_UA, sendReferer = true)
        )

        for (spec in clients) {
            val hasFullMp4WithAudio = options.any { !it.isAudio && !it.isThumbnail && (it.label.contains("MP4 + Audio") || it.pairedAudioUrl != null) }
            val hasAudio = options.any { it.isAudio }
            if (hasFullMp4WithAudio && hasAudio) break

            var conn: HttpURLConnection? = null
            try {
                val apiUrl = URL("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
                conn = (apiUrl.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 7000
                    readTimeout = 9000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                    setRequestProperty("User-Agent", spec.userAgent)
                    setRequestProperty("X-YouTube-Client-Name", spec.clientId)
                    setRequestProperty("X-YouTube-Client-Version", spec.version)
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                    if (spec.sendWebCookie) {
                        val cookie = getSafeCookie("https://www.youtube.com")
                        if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
                    }
                }

                val clientObj = JSONObject()
                    .put("clientName", spec.name)
                    .put("clientVersion", spec.version)
                    .put("hl", "en")
                    .put("gl", "IN")
                    .apply(spec.extraClientJson)

                val body = JSONObject()
                    .put("videoId", videoId)
                    .put("contentCheckOk", true)
                    .put("racyCheckOk", true)
                    .put("context", JSONObject().put("client", clientObj))

                if (spec.name == "TVHTML5_SIMPLY_EMBEDDED_PLAYER") {
                    body.put("thirdParty", JSONObject().put("embedUrl", "https://www.youtube.com/"))
                }

                OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use {
                    it.write(body.toString())
                    it.flush()
                }
                if (conn.responseCode !in 200..299) continue
                val respText = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val root = JSONObject(respText)
                val details = root.optJSONObject("videoDetails")
                if (details != null) {
                    val t = details.optString("title", "").trim()
                    if (t.isNotBlank()) bestTitle = t
                }
                val streaming = root.optJSONObject("streamingData") ?: continue

                // Exact matching headers ONLY (NO mismatched Referer/Cookie!)
                val streamHeaders = buildMap {
                    put("User-Agent", spec.userAgent)
                    put("Accept", "*/*")
                    put("Accept-Encoding", "identity")
                    if (spec.sendReferer) put("Referer", "https://www.youtube.com/")
                }

                // 1. Direct muxed MP4+Audio formats (e.g. itag 18 / 22)
                val formats = streaming.optJSONArray("formats")
                if (formats != null) {
                    val muxedList = mutableListOf<Pair<Int, SaverMediaOption>>()
                    for (i in 0 until formats.length()) {
                        val f = formats.optJSONObject(i) ?: continue
                        val rawUrl = f.optString("url", "")
                        if (rawUrl.isBlank()) continue
                        val cleanUrl = cleanStreamUrl(rawUrl)
                        if (!seenUrls.add(cleanUrl)) continue
                        val mime = f.optString("mimeType", "video/mp4").substringBefore(";")
                        if (!mime.contains("mp4")) continue
                        val height = f.optInt("height", 0)
                        val bytes = f.optLong("contentLength", 0L)
                        val quality = f.optString("qualityLabel", "").ifBlank { if (height > 0) "${height}p" else "MP4" }
                        val sizeMb = approxSizeLabel(bytes)
                        muxedList.add(
                            height to SaverMediaOption(
                                label = "Full Video $quality (MP4 + Audio$sizeMb)",
                                url = cleanUrl,
                                extension = "mp4",
                                mimeType = "video/mp4",
                                headers = streamHeaders,
                                expectedBytes = bytes
                            )
                        )
                    }
                    muxedList.sortedByDescending { it.first }.forEach { options.add(it.second) }
                }

                // 2. Adaptive streams — pick best M4A audio (mp4a) AND pair it with best H.264 (avc1) video so MediaMuxer merges Video+Audio cleanly!
                val adaptive = streaming.optJSONArray("adaptiveFormats")
                if (adaptive != null) {
                    var bestM4a: Pair<Int, Triple<String, Long, Int>>? = null // bitrate -> (url, bytes, kbps)
                    var bestWebm: Pair<Int, Triple<String, Long, Int>>? = null

                    data class AdaptVideo(val height: Int, val isAvc: Boolean, val url: String, val bytes: Long)
                    val adaptVideos = mutableListOf<AdaptVideo>()

                    for (i in 0 until adaptive.length()) {
                        val f = adaptive.optJSONObject(i) ?: continue
                        val rawUrl = f.optString("url", "")
                        if (rawUrl.isBlank()) continue
                        val fullMime = f.optString("mimeType", "").lowercase()
                        val baseMime = fullMime.substringBefore(";").trim()
                        val bitrate = f.optInt("bitrate", 0)
                        val bytes = f.optLong("contentLength", 0L)
                        val cleanUrl = cleanStreamUrl(rawUrl)

                        when (baseMime) {
                            "audio/mp4" -> {
                                if (bestM4a == null || bitrate > bestM4a.first) {
                                    bestM4a = bitrate to Triple(cleanUrl, bytes, bitrate / 1000)
                                }
                            }
                            "audio/webm" -> {
                                if (bestWebm == null || bitrate > bestWebm.first) {
                                    bestWebm = bitrate to Triple(cleanUrl, bytes, bitrate / 1000)
                                }
                            }
                            "video/mp4" -> {
                                val h = f.optInt("height", 0)
                                if (h in listOf(1080, 720, 480, 360)) {
                                    val isAvc = fullMime.contains("avc1")
                                    adaptVideos.add(AdaptVideo(h, isAvc, cleanUrl, bytes))
                                }
                            }
                        }
                    }

                    // Prefer avc1 (H.264) because Android MediaMuxer supports avc1 + mp4a universally!
                    val pairAudio = bestM4a?.second
                    val bestByHeight = adaptVideos
                        .groupBy { it.height }
                        .mapNotNull { (_, list) ->
                            list.sortedWith(compareByDescending<AdaptVideo> { it.isAvc }.thenByDescending { it.bytes }).firstOrNull()
                        }
                        .sortedByDescending { it.height }

                    // Add merged HD video+audio options (prefer 1080p, 720p, 480p)
                    if (options.none { it.heightLabelEquals("1080") || it.heightLabelEquals("720") }) {
                        bestByHeight.filter { it.isAvc || pairAudio == null }.take(2).forEach { v ->
                            if (seenUrls.add(v.url)) {
                                val canMerge = v.isAvc && pairAudio != null
                                val totalEst = v.bytes + (if (canMerge) pairAudio!!.second else 0L)
                                val sizeStr = approxSizeLabel(totalEst)
                                val label = if (canMerge) {
                                    "Full Video ${v.height}p HD (MP4 + Audio$sizeStr)"
                                } else {
                                    "Video ${v.height}p HD (MP4 Video Only$sizeStr)"
                                }
                                options.add(
                                    SaverMediaOption(
                                        label = label,
                                        url = v.url,
                                        extension = "mp4",
                                        mimeType = "video/mp4",
                                        headers = streamHeaders,
                                        pairedAudioUrl = if (canMerge) pairAudio!!.first else null,
                                        pairedAudioHeaders = if (canMerge) streamHeaders else emptyMap(),
                                        expectedBytes = totalEst
                                    )
                                )
                            }
                        }
                    }

                    // Add best audio-only download option
                    if (options.none { it.isAudio }) {
                        val m4a = bestM4a?.second
                        val webm = bestWebm?.second
                        if (m4a != null && seenUrls.add(m4a.first)) {
                            val kbps = if (m4a.third > 0) " · ${m4a.third} kbps" else ""
                            options.add(
                                SaverMediaOption(
                                    label = "Full Audio (M4A$kbps${approxSizeLabel(m4a.second)})",
                                    url = m4a.first,
                                    extension = "m4a",
                                    mimeType = "audio/mp4",
                                    isAudio = true,
                                    headers = streamHeaders,
                                    expectedBytes = m4a.second
                                )
                            )
                        } else if (webm != null && seenUrls.add(webm.first)) {
                            val kbps = if (webm.third > 0) " · ${webm.third} kbps" else ""
                            options.add(
                                SaverMediaOption(
                                    label = "Full Audio (WEBM$kbps${approxSizeLabel(webm.second)})",
                                    url = webm.first,
                                    extension = "webm",
                                    mimeType = "audio/webm",
                                    isAudio = true,
                                    headers = streamHeaders,
                                    expectedBytes = webm.second
                                )
                            )
                        }
                    }
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }

        // Layer 2: Fast public Piped / Invidious JSON API fallback
        if (options.none { !it.isThumbnail }) {
            val apiResult = resolveYouTubeViaPublicApis(videoId, bestTitle)
            if (apiResult.first.isNotBlank()) bestTitle = apiResult.first
            apiResult.second.forEach { opt ->
                if (seenUrls.add(opt.url)) options.add(opt)
            }
        }

        val hasFullMedia = options.any { !it.isThumbnail }
        if (hasFullMedia) {
            options.add(
                SaverMediaOption(
                    label = "Save Thumbnail (JPG)",
                    url = thumb,
                    extension = "jpg",
                    mimeType = "image/jpeg",
                    isThumbnail = true
                )
            )
            return SaverResolveResult(
                sourceUrl = url,
                platform = "YouTube",
                title = bestTitle,
                thumbnailUrl = thumb,
                options = options
            )
        }

        return SaverResolveResult(
            sourceUrl = url,
            platform = "YouTube",
            title = bestTitle,
            thumbnailUrl = thumb,
            options = listOf(
                SaverMediaOption(
                    label = "Save Thumbnail (JPG)",
                    url = thumb,
                    extension = "jpg",
                    mimeType = "image/jpeg",
                    isThumbnail = true
                )
            ),
            needsBrowserExtraction = true,
            preferredSniffUrl = "https://m.youtube.com/watch?v=$videoId"
        )
    }

    private fun SaverMediaOption.heightLabelEquals(h: String): Boolean = label.contains("${h}p")

    private fun resolveYouTubeViaPublicApis(videoId: String, currentTitle: String): Pair<String, List<SaverMediaOption>> {
        var title = currentTitle
        val out = mutableListOf<SaverMediaOption>()

        val pipedBases = listOf(
            "https://pipedapi.kavin.rocks",
            "https://pipedapi.tokhmi.xyz",
            "https://pipedapi.syncpundit.io"
        )
        for (base in pipedBases) {
            if (out.isNotEmpty()) break
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("$base/streams/$videoId").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 4500
                    readTimeout = 5500
                    setRequestProperty("User-Agent", DESKTOP_UA)
                    setRequestProperty("Accept", "application/json")
                }
                if (conn.responseCode !in 200..299) continue
                val txt = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val root = JSONObject(txt)
                val t = root.optString("title", "").trim()
                if (t.isNotBlank()) title = t
                val vStreams = root.optJSONArray("videoStreams") ?: JSONArray()
                for (i in 0 until vStreams.length()) {
                    val v = vStreams.optJSONObject(i) ?: continue
                    val u = v.optString("url", "")
                    val videoOnly = v.optBoolean("videoOnly", true)
                    val format = v.optString("format", "").uppercase()
                    val q = v.optString("quality", "")
                    if (u.startsWith("http") && !videoOnly && format.contains("MP4")) {
                        out.add(
                            SaverMediaOption(
                                label = "Full Video $q (MP4 + Audio)",
                                url = cleanStreamUrl(u),
                                extension = "mp4",
                                mimeType = "video/mp4",
                                headers = mapOf("User-Agent" to DESKTOP_UA)
                            )
                        )
                    }
                }
                val aStreams = root.optJSONArray("audioStreams") ?: JSONArray()
                var bestBitrate = -1
                var bestAudio: SaverMediaOption? = null
                for (i in 0 until aStreams.length()) {
                    val a = aStreams.optJSONObject(i) ?: continue
                    val u = a.optString("url", "")
                    val mime = a.optString("mimeType", "").lowercase()
                    val bitrate = a.optInt("bitrate", 0)
                    if (u.startsWith("http") && mime.contains("audio/mp4") && bitrate > bestBitrate) {
                        bestBitrate = bitrate
                        bestAudio = SaverMediaOption(
                            label = "Full Audio (M4A · ${bitrate / 1000} kbps)",
                            url = cleanStreamUrl(u),
                            extension = "m4a",
                            mimeType = "audio/mp4",
                            isAudio = true,
                            headers = mapOf("User-Agent" to DESKTOP_UA)
                        )
                    }
                }
                if (bestAudio != null) out.add(bestAudio)
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }

        if (out.isEmpty()) {
            val invidiousBases = listOf(
                "https://inv.nadeko.net",
                "https://invidious.nerdvpn.de"
            )
            for (base in invidiousBases) {
                if (out.isNotEmpty()) break
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL("$base/api/v1/videos/$videoId").openConnection() as HttpURLConnection).apply {
                        connectTimeout = 4500
                        readTimeout = 5500
                        setRequestProperty("User-Agent", DESKTOP_UA)
                        setRequestProperty("Accept", "application/json")
                    }
                    if (conn.responseCode !in 200..299) continue
                    val txt = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val root = JSONObject(txt)
                    val t = root.optString("title", "").trim()
                    if (t.isNotBlank()) title = t
                    val fStreams = root.optJSONArray("formatStreams") ?: JSONArray()
                    for (i in 0 until fStreams.length()) {
                        val f = fStreams.optJSONObject(i) ?: continue
                        val u = f.optString("url", "")
                        val type = f.optString("type", "").lowercase()
                        val q = f.optString("qualityLabel", "MP4")
                        if (u.startsWith("http") && type.contains("video/mp4")) {
                            out.add(
                                SaverMediaOption(
                                    label = "Full Video $q (MP4 + Audio)",
                                    url = cleanStreamUrl(u),
                                    extension = "mp4",
                                    mimeType = "video/mp4",
                                    headers = mapOf("User-Agent" to DESKTOP_UA)
                                )
                            )
                        }
                    }
                    val aStreams = root.optJSONArray("adaptiveFormats") ?: JSONArray()
                    for (i in 0 until aStreams.length()) {
                        val f = aStreams.optJSONObject(i) ?: continue
                        val u = f.optString("url", "")
                        val type = f.optString("type", "").lowercase()
                        if (u.startsWith("http") && type.startsWith("audio/mp4")) {
                            out.add(
                                SaverMediaOption(
                                    label = "Full Audio (M4A)",
                                    url = cleanStreamUrl(u),
                                    extension = "m4a",
                                    mimeType = "audio/mp4",
                                    isAudio = true,
                                    headers = mapOf("User-Agent" to DESKTOP_UA)
                                )
                            )
                            break
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    conn?.disconnect()
                }
            }
        }
        return title to out
    }

    private fun resolveInstagram(url: String): SaverResolveResult {
        val code = extractInstagramShortcode(url)
        val igCookie = getSafeCookie("https://www.instagram.com")
        val headers = buildMap {
            put("User-Agent", DESKTOP_UA)
            put("Referer", "https://www.instagram.com/")
            if (igCookie.isNotBlank()) put("Cookie", igCookie)
        }

        val candidates = mutableListOf<String>()
        if (code.isNotBlank()) {
            candidates.add("https://www.instagram.com/reel/$code/embed/captioned/")
            candidates.add("https://www.instagram.com/p/$code/embed/captioned/")
            candidates.add("https://www.instagram.com/p/$code/embed/")
        }
        candidates.add(url)

        var bestTitle = "Instagram Reel / Post"
        var bestThumb = ""
        val videos = LinkedHashSet<String>()
        val images = LinkedHashSet<String>()

        for (candidate in candidates) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(candidate).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 7000
                    readTimeout = 9000
                    setRequestProperty("User-Agent", DESKTOP_UA)
                    setRequestProperty("Referer", "https://www.instagram.com/")
                    setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                    if (igCookie.isNotBlank()) setRequestProperty("Cookie", igCookie)
                }
                if (conn.responseCode !in 200..299) continue
                val html = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }

                val t = decodeHtmlEntities(
                    extractMeta(html, "og:title").ifBlank { extractTitleTag(html) }
                ).trim()
                if (t.isNotBlank() && !t.equals("Instagram", ignoreCase = true)) {
                    bestTitle = t.take(110)
                }

                extractAllVideoUrls(html).forEach { v ->
                    val cleaned = cleanStreamUrl(unescapeMediaUrl(v))
                    if (cleaned.startsWith("http") && !cleaned.endsWith(".jpg", true) && !cleaned.endsWith(".webp", true)) {
                        videos.add(cleaned)
                    }
                }

                val ogImg = unescapeMediaUrl(
                    extractMeta(html, "og:image:secure_url").ifBlank { extractMeta(html, "og:image") }
                )
                if (ogImg.startsWith("http")) {
                    if (bestThumb.isBlank()) bestThumb = ogImg
                    images.add(ogImg)
                }
                extractEmbeddedImageUrl(html).forEach { img ->
                    val c = unescapeMediaUrl(img)
                    if (c.startsWith("http") && c.contains("cdninstagram.com") && !c.contains("s150x150") && !c.contains("s320x320")) {
                        if (bestThumb.isBlank()) bestThumb = c
                        images.add(c)
                    }
                }

                if (videos.isNotEmpty()) break
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }

        if (videos.isEmpty() && code.isNotBlank()) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL("https://www.instagram.com/p/$code/?__a=1&__d=dis").openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000
                    readTimeout = 8000
                    setRequestProperty("User-Agent", MOBILE_UA)
                    setRequestProperty("X-IG-App-ID", "936619743392459")
                    setRequestProperty("Referer", "https://www.instagram.com/")
                    if (igCookie.isNotBlank()) setRequestProperty("Cookie", igCookie)
                }
                if (conn.responseCode in 200..299) {
                    val txt = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    extractAllVideoUrls(txt).forEach { v ->
                        val cleaned = cleanStreamUrl(unescapeMediaUrl(v))
                        if (cleaned.startsWith("http")) videos.add(cleaned)
                    }
                }
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }

        val options = mutableListOf<SaverMediaOption>()
        videos.take(3).forEachIndexed { idx, vUrl ->
            options.add(
                SaverMediaOption(
                    label = if (idx == 0) "Download Full Video (MP4 HD)" else "Download Video Option ${idx + 1} (MP4)",
                    url = vUrl,
                    extension = "mp4",
                    mimeType = "video/mp4",
                    headers = headers,
                    allowCookieFallback = true
                )
            )
        }
        videos.firstOrNull()?.let { firstVideo ->
            options.add(
                SaverMediaOption(
                    label = "Extract Reel Audio (M4A · Instant)",
                    url = firstVideo,
                    extension = "m4a",
                    mimeType = "audio/mp4",
                    isAudio = true,
                    headers = headers,
                    allowCookieFallback = true,
                    extractAudioOnly = true
                )
            )
        }
        val firstImage = images.firstOrNull().orEmpty()
        if (firstImage.isNotBlank()) {
            options.add(
                SaverMediaOption(
                    label = if (videos.isNotEmpty()) "Save Cover Image (JPG)" else "Download Image (JPG HD)",
                    url = firstImage,
                    extension = "jpg",
                    mimeType = "image/jpeg",
                    isThumbnail = videos.isNotEmpty(),
                    headers = headers,
                    allowCookieFallback = true
                )
            )
        }

        val sniffUrl = if (code.isNotBlank()) "https://www.instagram.com/reel/$code/embed/captioned/" else url
        return SaverResolveResult(
            sourceUrl = url,
            platform = "Instagram",
            title = bestTitle,
            thumbnailUrl = bestThumb,
            options = options,
            needsBrowserExtraction = videos.isEmpty(),
            preferredSniffUrl = sniffUrl
        )
    }

    private fun extractTweetId(url: String): String {
        val m = Pattern.compile("(?:twitter\\.com|x\\.com|fxtwitter\\.com|vxtwitter\\.com)/[^/]+/status/(\\d+)", Pattern.CASE_INSENSITIVE).matcher(url)
        return if (m.find()) m.group(1).orEmpty() else ""
    }

    private fun resolveTwitter(url: String): SaverResolveResult {
        val tweetId = extractTweetId(url)
        val options = mutableListOf<SaverMediaOption>()
        var bestTitle = "X / Twitter Media"
        var bestThumb = ""
        val seen = HashSet<String>()

        if (tweetId.isNotBlank()) {
            val apis = listOf(
                "https://api.fxtwitter.com/status/$tweetId",
                "https://api.vxtwitter.com/Twitter/status/$tweetId"
            )
            for (api in apis) {
                if (options.any { !it.isThumbnail }) break
                var conn: HttpURLConnection? = null
                try {
                    conn = (URL(api).openConnection() as HttpURLConnection).apply {
                        instanceFollowRedirects = true
                        connectTimeout = 6000
                        readTimeout = 8000
                        setRequestProperty("User-Agent", DESKTOP_UA)
                        setRequestProperty("Accept", "application/json")
                    }
                    if (conn.responseCode !in 200..299) continue
                    val txt = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                    val root = JSONObject(txt)

                    if (api.contains("fxtwitter")) {
                        val tweet = root.optJSONObject("tweet") ?: continue
                        val author = tweet.optJSONObject("author")?.optString("name", "").orEmpty()
                        val text = tweet.optString("text", "").replace(Regex("https://t\\.co/\\S+"), "").trim()
                        bestTitle = listOf(author, text).filter { it.isNotBlank() }.joinToString(" - ").ifBlank { bestTitle }.take(110)

                        val media = tweet.optJSONObject("media")
                        val videos = media?.optJSONArray("videos")
                        if (videos != null) {
                            for (i in 0 until videos.length()) {
                                val v = videos.optJSONObject(i) ?: continue
                                val vUrl = cleanStreamUrl(v.optString("url", ""))
                                val thumb = v.optString("thumbnail_url", "")
                                if (thumb.startsWith("http") && bestThumb.isBlank()) bestThumb = thumb
                                if (vUrl.startsWith("http") && seen.add(vUrl)) {
                                    options.add(
                                        SaverMediaOption(
                                            label = if (videos.length() > 1) "Download Video ${i + 1} (MP4 HD)" else "Download Full Video (MP4 HD)",
                                            url = vUrl,
                                            extension = "mp4",
                                            mimeType = "video/mp4",
                                            headers = mapOf("User-Agent" to DESKTOP_UA)
                                        )
                                    )
                                    if (i == 0) {
                                        options.add(
                                            SaverMediaOption(
                                                label = "Extract Audio (M4A · Instant)",
                                                url = vUrl,
                                                extension = "m4a",
                                                mimeType = "audio/mp4",
                                                isAudio = true,
                                                headers = mapOf("User-Agent" to DESKTOP_UA),
                                                extractAudioOnly = true
                                            )
                                        )
                                    }
                                }
                            }
                        }
                        val photos = media?.optJSONArray("photos")
                        if (photos != null) {
                            for (i in 0 until photos.length()) {
                                val p = photos.optJSONObject(i) ?: continue
                                val pUrl = p.optString("url", "")
                                if (pUrl.startsWith("http") && seen.add(pUrl)) {
                                    if (bestThumb.isBlank()) bestThumb = pUrl
                                    options.add(
                                        SaverMediaOption(
                                            label = if (photos.length() > 1) "Download Photo ${i + 1} (JPG HD)" else "Download Photo (JPG HD)",
                                            url = pUrl,
                                            extension = "jpg",
                                            mimeType = "image/jpeg",
                                            isThumbnail = options.any { !it.isThumbnail },
                                            headers = mapOf("User-Agent" to DESKTOP_UA)
                                        )
                                    )
                                }
                            }
                        }
                    } else {
                        val userName = root.optString("user_name", "")
                        val text = root.optString("text", "").replace(Regex("https://t\\.co/\\S+"), "").trim()
                        bestTitle = listOf(userName, text).filter { it.isNotBlank() }.joinToString(" - ").ifBlank { bestTitle }.take(110)
                        val mediaArr = root.optJSONArray("media_extended") ?: JSONArray()
                        for (i in 0 until mediaArr.length()) {
                            val m = mediaArr.optJSONObject(i) ?: continue
                            val type = m.optString("type", "").lowercase()
                            val mUrl = cleanStreamUrl(m.optString("url", ""))
                            val thumb = m.optString("thumbnail_url", "")
                            if (thumb.startsWith("http") && bestThumb.isBlank()) bestThumb = thumb
                            if (!mUrl.startsWith("http") || !seen.add(mUrl)) continue
                            if (type == "video" || type == "gif") {
                                options.add(
                                    SaverMediaOption(
                                        label = "Download Full Video (MP4 HD)",
                                        url = mUrl,
                                        extension = "mp4",
                                        mimeType = "video/mp4",
                                        headers = mapOf("User-Agent" to DESKTOP_UA)
                                    )
                                )
                                if (i == 0) {
                                    options.add(
                                        SaverMediaOption(
                                            label = "Extract Audio (M4A · Instant)",
                                            url = mUrl,
                                            extension = "m4a",
                                            mimeType = "audio/mp4",
                                            isAudio = true,
                                            headers = mapOf("User-Agent" to DESKTOP_UA),
                                            extractAudioOnly = true
                                        )
                                    )
                                }
                            } else if (type == "image") {
                                if (bestThumb.isBlank()) bestThumb = mUrl
                                options.add(
                                    SaverMediaOption(
                                        label = "Download Photo (JPG HD)",
                                        url = mUrl,
                                        extension = "jpg",
                                        mimeType = "image/jpeg",
                                        isThumbnail = options.any { !it.isThumbnail },
                                        headers = mapOf("User-Agent" to DESKTOP_UA)
                                    )
                                )
                            }
                        }
                    }
                } catch (_: Exception) {
                } finally {
                    conn?.disconnect()
                }
            }
        }

        if (options.isEmpty()) {
            val og = resolveWebOgMedia(url, "X / Twitter")
            return og
        }
        return SaverResolveResult(
            sourceUrl = url,
            platform = "X / Twitter",
            title = bestTitle,
            thumbnailUrl = bestThumb,
            options = options,
            needsBrowserExtraction = false,
            preferredSniffUrl = url
        )
    }

    private fun resolveTikTok(url: String): SaverResolveResult {
        var conn: HttpURLConnection? = null
        return try {
            val encoded = URLEncoder.encode(url, "UTF-8")
            conn = (URL("https://www.tikwm.com/api/?url=$encoded&hd=1").openConnection() as HttpURLConnection).apply {
                connectTimeout = 7000
                readTimeout = 9000
                setRequestProperty("User-Agent", DESKTOP_UA)
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode in 200..299) {
                val txt = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val root = JSONObject(txt)
                if (root.optInt("code", -1) == 0) {
                    val data = root.optJSONObject("data")
                    if (data != null) {
                        val title = data.optString("title", "").ifBlank { "TikTok Video" }.take(110)
                        val cover = data.optString("cover", "").ifBlank { data.optString("origin_cover", "") }
                        val hdPlay = data.optString("hdplay", "")
                        val play = data.optString("play", "")
                        val music = data.optString("music", "")
                        val options = mutableListOf<SaverMediaOption>()
                        val headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to "https://www.tikwm.com/")
                        if (hdPlay.startsWith("http")) {
                            options.add(
                                SaverMediaOption(
                                    label = "Download No-Watermark HD (MP4)",
                                    url = hdPlay,
                                    extension = "mp4",
                                    mimeType = "video/mp4",
                                    headers = headers
                                )
                            )
                        }
                        if (play.startsWith("http") && play != hdPlay) {
                            options.add(
                                SaverMediaOption(
                                    label = "Download No-Watermark SD (MP4)",
                                    url = play,
                                    extension = "mp4",
                                    mimeType = "video/mp4",
                                    headers = headers
                                )
                            )
                        }
                        if (music.startsWith("http")) {
                            options.add(
                                SaverMediaOption(
                                    label = "Download TikTok Music (MP3)",
                                    url = music,
                                    extension = "mp3",
                                    mimeType = "audio/mpeg",
                                    isAudio = true,
                                    headers = headers
                                )
                            )
                        }
                        if (cover.startsWith("http")) {
                            options.add(
                                SaverMediaOption(
                                    label = "Save Cover Image (JPG)",
                                    url = cover,
                                    extension = "jpg",
                                    mimeType = "image/jpeg",
                                    isThumbnail = options.isNotEmpty(),
                                    headers = headers
                                )
                            )
                        }
                        if (options.isNotEmpty()) {
                            return SaverResolveResult(
                                sourceUrl = url,
                                platform = "TikTok",
                                title = title,
                                thumbnailUrl = cover,
                                options = options,
                                needsBrowserExtraction = false,
                                preferredSniffUrl = url
                            )
                        }
                    }
                }
            }
            resolveWebOgMedia(url, "TikTok")
        } catch (_: Exception) {
            resolveWebOgMedia(url, "TikTok")
        } finally {
            conn?.disconnect()
        }
    }

    private fun resolveFinalUrl(urlStr: String): String {
        var current = urlStr
        var hops = 0
        while (hops < 5) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(current).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = false
                    requestMethod = "HEAD"
                    connectTimeout = 4500
                    readTimeout = 4500
                    setRequestProperty("User-Agent", DESKTOP_UA)
                }
                val code = conn.responseCode
                if (code in listOf(301, 302, 303, 307, 308)) {
                    val loc = conn.getHeaderField("Location").orEmpty()
                    if (loc.isBlank()) break
                    current = URL(URL(current), loc).toString()
                    hops++
                } else {
                    break
                }
            } catch (_: Exception) {
                break
            } finally {
                conn?.disconnect()
            }
        }
        return current
    }

    private fun resolveReddit(url: String): SaverResolveResult {
        var conn: HttpURLConnection? = null
        return try {
            val resolved = if (url.contains("redd.it") || url.contains("/s/")) resolveFinalUrl(url) else url
            val baseClean = resolved.substringBefore("?").substringBefore("#").trimEnd('/')
            val jsonUrl = "$baseClean.json?raw_json=1"
            conn = (URL(jsonUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 6500
                readTimeout = 8000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Android 14; Mobile) TurboBrowser/1.0")
                setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) {
                return resolveWebOgMedia(resolved, "Reddit")
            }
            val txt = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val arr = JSONArray(txt)
            val postData = arr.optJSONObject(0)
                ?.optJSONObject("data")
                ?.optJSONArray("children")
                ?.optJSONObject(0)
                ?.optJSONObject("data")
                ?: return resolveWebOgMedia(resolved, "Reddit")

            val title = postData.optString("title", "Reddit Post").take(110)
            val thumb = postData.optString("thumbnail", "").takeIf { it.startsWith("http") }.orEmpty()
            val options = mutableListOf<SaverMediaOption>()
            val headers = mapOf("User-Agent" to DESKTOP_UA, "Referer" to "https://www.reddit.com/")

            val rv = postData.optJSONObject("secure_media")?.optJSONObject("reddit_video")
                ?: postData.optJSONObject("media")?.optJSONObject("reddit_video")
                ?: postData.optJSONArray("crosspost_parent_list")?.optJSONObject(0)?.optJSONObject("secure_media")?.optJSONObject("reddit_video")

            if (rv != null) {
                val fallbackVideo = rv.optString("fallback_url", "").substringBefore("?").ifBlank { rv.optString("fallback_url", "") }
                val height = rv.optInt("height", 0)
                if (fallbackVideo.startsWith("http")) {
                    val baseDir = fallbackVideo.substringBeforeLast("/")
                    val audioUrl = listOf(
                        "$baseDir/CMAF_AUDIO_128.mp4",
                        "$baseDir/DASH_AUDIO_128.mp4",
                        "$baseDir/DASH_audio.mp4",
                        "$baseDir/DASH_AUDIO_64.mp4"
                    ).firstOrNull { candidate ->
                        urlExists(candidate, headers)
                    }
                    options.add(
                        SaverMediaOption(
                            label = if (audioUrl != null) "Full Video ${if (height > 0) "${height}p " else ""}(MP4 + Audio)" else "Download Video (MP4)",
                            url = fallbackVideo,
                            extension = "mp4",
                            mimeType = "video/mp4",
                            headers = headers,
                            pairedAudioUrl = audioUrl,
                            pairedAudioHeaders = headers
                        )
                    )
                    if (audioUrl != null) {
                        options.add(
                            SaverMediaOption(
                                label = "Download Audio Only (M4A)",
                                url = audioUrl,
                                extension = "m4a",
                                mimeType = "audio/mp4",
                                isAudio = true,
                                headers = headers
                            )
                        )
                    }
                }
            }

            val directImg = postData.optString("url_overridden_by_dest", "").ifBlank { postData.optString("url", "") }
            if (options.isEmpty() && isDirectMediaUrl(directImg)) {
                return resolveDirectMedia(directImg, "Reddit")
            }

            if (thumb.isNotBlank()) {
                options.add(
                    SaverMediaOption(
                        label = "Save Thumbnail (JPG)",
                        url = thumb,
                        extension = "jpg",
                        mimeType = "image/jpeg",
                        isThumbnail = options.isNotEmpty(),
                        headers = headers
                    )
                )
            }

            SaverResolveResult(
                sourceUrl = url,
                platform = "Reddit",
                title = title,
                thumbnailUrl = thumb,
                options = options,
                needsBrowserExtraction = false,
                preferredSniffUrl = resolved
            )
        } catch (_: Exception) {
            resolveWebOgMedia(url, "Reddit")
        } finally {
            conn?.disconnect()
        }
    }

    private fun urlExists(urlStr: String, headers: Map<String, String>): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 3000
                readTimeout = 3000
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            conn.responseCode in 200..299
        } catch (_: Exception) {
            false
        } finally {
            conn?.disconnect()
        }
    }

    private fun resolveFacebook(url: String): SaverResolveResult {
        val fbCookie = getSafeCookie("https://www.facebook.com")
        val headers = buildMap {
            put("User-Agent", DESKTOP_UA)
            put("Referer", "https://www.facebook.com/")
            if (fbCookie.isNotBlank()) put("Cookie", fbCookie)
        }
        val encoded = URLEncoder.encode(url, "UTF-8")
        val candidates = listOf(
            "https://www.facebook.com/plugins/video.php?href=$encoded",
            url.replace("www.facebook.com", "m.facebook.com"),
            url
        ).distinct()

        var bestTitle = "Facebook Video"
        var bestThumb = ""
        val videos = LinkedHashSet<String>()

        for (candidate in candidates) {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(candidate).openConnection() as HttpURLConnection).apply {
                    instanceFollowRedirects = true
                    connectTimeout = 7000
                    readTimeout = 9000
                    setRequestProperty("User-Agent", if (candidate.contains("m.facebook")) MOBILE_UA else DESKTOP_UA)
                    setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                    if (fbCookie.isNotBlank()) setRequestProperty("Cookie", fbCookie)
                }
                if (conn.responseCode !in 200..299) continue
                val html = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val t = decodeHtmlEntities(extractMeta(html, "og:title").ifBlank { extractTitleTag(html) }).trim()
                if (t.isNotBlank() && !t.equals("Facebook", true)) bestTitle = t.take(110)
                val img = unescapeMediaUrl(extractMeta(html, "og:image"))
                if (img.startsWith("http") && bestThumb.isBlank()) bestThumb = img
                extractAllVideoUrls(html).forEach { raw ->
                    val cleaned = cleanStreamUrl(unescapeMediaUrl(raw))
                    if (cleaned.startsWith("http")) videos.add(cleaned)
                }
                val hdRegex = Pattern.compile("\"(?:hd_src|hd_src_no_ratelimit|sd_src|sd_src_no_ratelimit)\"\\s*:\\s*\"(https:[^\"]+)\"", Pattern.CASE_INSENSITIVE)
                val m = hdRegex.matcher(html)
                while (m.find() && videos.size < 6) {
                    val cleaned = cleanStreamUrl(unescapeMediaUrl(m.group(1).orEmpty()))
                    if (cleaned.startsWith("http")) videos.add(cleaned)
                }
                if (videos.isNotEmpty()) break
            } catch (_: Exception) {
            } finally {
                conn?.disconnect()
            }
        }

        val options = mutableListOf<SaverMediaOption>()
        videos.take(3).forEachIndexed { idx, vUrl ->
            options.add(
                SaverMediaOption(
                    label = if (idx == 0) "Download Full Video (MP4 HD)" else "Download Video Option ${idx + 1} (MP4)",
                    url = vUrl,
                    extension = "mp4",
                    mimeType = "video/mp4",
                    headers = headers,
                    allowCookieFallback = true
                )
            )
        }
        videos.firstOrNull()?.let { vUrl ->
            options.add(
                SaverMediaOption(
                    label = "Extract Audio (M4A · Instant)",
                    url = vUrl,
                    extension = "m4a",
                    mimeType = "audio/mp4",
                    isAudio = true,
                    headers = headers,
                    allowCookieFallback = true,
                    extractAudioOnly = true
                )
            )
        }
        if (bestThumb.startsWith("http")) {
            options.add(
                SaverMediaOption(
                    label = "Save Cover Image (JPG)",
                    url = bestThumb,
                    extension = "jpg",
                    mimeType = "image/jpeg",
                    isThumbnail = options.isNotEmpty(),
                    headers = headers,
                    allowCookieFallback = true
                )
            )
        }
        return SaverResolveResult(
            sourceUrl = url,
            platform = "Facebook",
            title = bestTitle,
            thumbnailUrl = bestThumb,
            options = options,
            needsBrowserExtraction = false,
            preferredSniffUrl = url
        )
    }

    private fun resolveWebOgMedia(url: String, platform: String): SaverResolveResult {
        var conn: HttpURLConnection? = null
        return try {
            val cookie = getSafeCookie(url)
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = true
                connectTimeout = 8000
                readTimeout = 10000
                setRequestProperty("User-Agent", MOBILE_UA)
                setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                setRequestProperty("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                if (cookie.isNotBlank()) setRequestProperty("Cookie", cookie)
            }
            val code = conn.responseCode
            val contentType = conn.contentType.orEmpty().lowercase()
            if (contentType.startsWith("video/") || contentType.startsWith("image/") || contentType.startsWith("audio/")) {
                return resolveDirectMedia(conn.url.toString(), platform)
            }
            if (code !in 200..299) {
                return SaverResolveResult(
                    sourceUrl = url,
                    platform = platform,
                    title = "$platform Post",
                    thumbnailUrl = "",
                    options = emptyList(),
                    needsBrowserExtraction = true,
                    preferredSniffUrl = url
                )
            }

            val html = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val title = decodeHtmlEntities(
                extractMeta(html, "og:title")
                    .ifBlank { extractTitleTag(html) }
                    .ifBlank { "$platform Media" }
            ).take(120)

            val headers = buildMap {
                put("User-Agent", MOBILE_UA)
                put("Referer", url)
                if (cookie.isNotBlank()) put("Cookie", cookie)
            }

            val videoUrls = LinkedHashSet<String>()
            listOf(
                extractMeta(html, "og:video:secure_url"),
                extractMeta(html, "og:video"),
                extractMeta(html, "twitter:player:stream")
            ).forEach {
                val u = cleanStreamUrl(unescapeMediaUrl(it))
                if (u.startsWith("http")) videoUrls.add(u)
            }
            extractAllVideoUrls(html).forEach {
                val u = cleanStreamUrl(unescapeMediaUrl(it))
                if (u.startsWith("http")) videoUrls.add(u)
            }

            val ogImage = unescapeMediaUrl(
                extractMeta(html, "og:image:secure_url")
                    .ifBlank { extractMeta(html, "og:image") }
                    .ifBlank { extractMeta(html, "twitter:image") }
            )

            val options = mutableListOf<SaverMediaOption>()
            videoUrls.take(3).forEachIndexed { idx, vUrl ->
                options.add(
                    SaverMediaOption(
                        label = if (idx == 0) "Download Full Video (MP4 HD)" else "Download Video ${idx + 1} (MP4)",
                        url = vUrl,
                        extension = "mp4",
                        mimeType = "video/mp4",
                        headers = headers,
                        allowCookieFallback = true
                    )
                )
            }
            if (ogImage.startsWith("http")) {
                options.add(
                    SaverMediaOption(
                        label = if (options.isEmpty()) "Download Image (JPG HD)" else "Save Cover Image (JPG)",
                        url = ogImage,
                        extension = "jpg",
                        mimeType = "image/jpeg",
                        isThumbnail = videoUrls.isNotEmpty(),
                        headers = headers,
                        allowCookieFallback = true
                    )
                )
            }

            val needsSniff = videoUrls.isEmpty() && platform in setOf("Facebook", "X / Twitter", "Reddit", "TikTok", "Pinterest")
            SaverResolveResult(
                sourceUrl = url,
                platform = platform,
                title = title,
                thumbnailUrl = ogImage,
                options = options,
                needsBrowserExtraction = needsSniff,
                preferredSniffUrl = url
            )
        } finally {
            conn?.disconnect()
        }
    }

    /**
     * Real in-app downloader replacing buggy Android DownloadManager!
     * - Supports direct + 2 MB chunked HTTP Range downloads (defeats YouTube 403/throttling).
     * - Automatically merges separate YouTube H.264 video + M4A audio into a single playable MP4 using MediaMuxer!
     * - Saves directly to Downloads/TurboSaver/ using MediaStore (Android 10+) or public storage (Android 7-9).
     */
    fun downloadOptionInApp(
        context: Context,
        title: String,
        platform: String,
        option: SaverMediaOption,
        cancelFlag: AtomicBoolean,
        onProgress: (SaverDownloadProgress) -> Unit,
        onComplete: (SaverDownloadResult) -> Unit
    ) {
        executor.execute {
            val tempDir = File(context.cacheDir, "turborun").apply { mkdirs() }
            val stamp = System.currentTimeMillis()
            val safeName = title
                .replace(Regex("[^A-Za-z0-9._ -]"), "")
                .trim()
                .replace(Regex("\\s+"), "_")
                .take(40)
                .ifBlank { "TurboSaver_$stamp" }
            val finalFileName = "${safeName}_${stamp % 10000}.${option.extension}"

            val tempVideo = File(tempDir, "v_$stamp.${option.extension}")
            val tempAudio = File(tempDir, "a_$stamp.m4a")
            val tempMerged = File(tempDir, "m_$stamp.mp4")

            fun emitProgress(stage: String, pct: Int, dl: Long, tot: Long) {
                mainHandler.post { onProgress(SaverDownloadProgress(title, stage, pct.coerceIn(-1, 100), dl, tot)) }
            }

            try {
                if (option.useYtDlp) {
                    val ready = ensureYtDlpReady(context.applicationContext)
                    if (!ready) {
                        mainHandler.post {
                            onComplete(
                                SaverDownloadResult(
                                    false,
                                    errorMessage = "Universal yt-dlp engine could not initialize on this device. Try a fast direct option above."
                                )
                            )
                        }
                        return@execute
                    }
                    if (cancelFlag.get()) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = "Download cancelled.")) }
                        return@execute
                    }

                    val processId = "turbo_dl_$stamp"
                    activeYtDlpProcessId = processId
                    val outPrefix = "ytdlp_${stamp}_"
                    val isAudioTarget = option.ytDlpMode == "audio_mp3" || option.ytDlpMode == "audio_m4a"
                    emitProgress(
                        if (isAudioTarget) "Extracting music via yt-dlp..." else "Fetching HD video via yt-dlp...",
                        2,
                        0L,
                        0L
                    )

                    val request = YoutubeDLRequest(option.url).apply {
                        addOption("--no-playlist")
                        addOption("--no-mtime")
                        addOption("--restrict-filenames")
                        addOption("--no-check-certificates")
                        addOption("--concurrent-fragments", "4")
                        addOption("-o", File(tempDir, "${outPrefix}%(title).45s.%(ext)s").absolutePath)
                        when (option.ytDlpMode) {
                            "video_720" -> {
                                addOption("-f", "bv*[height<=720][ext=mp4]+ba[ext=m4a]/bv*[height<=720]+ba/b[height<=720]/b")
                                addOption("--merge-output-format", "mp4")
                            }
                            "audio_mp3" -> {
                                addOption("-x")
                                addOption("--audio-format", "mp3")
                                addOption("--audio-quality", "0")
                            }
                            "audio_m4a" -> {
                                addOption("-x")
                                addOption("--audio-format", "m4a")
                                addOption("--audio-quality", "0")
                            }
                            else -> {
                                addOption("-f", "bv*[ext=mp4]+ba[ext=m4a]/bv*+ba/b[ext=mp4]/b")
                                addOption("--merge-output-format", "mp4")
                            }
                        }
                    }

                    var lastProgressEmit = 0L
                    try {
                        YoutubeDL.getInstance().execute(request, processId) { progress, etaInSeconds, line ->
                            if (cancelFlag.get()) return@execute
                            val now = System.currentTimeMillis()
                            if (now - lastProgressEmit >= 180L || progress >= 99f) {
                                lastProgressEmit = now
                                val pct = if (progress >= 0f) progress.toInt().coerceIn(0, 99) else -1
                                val stage = when {
                                    line.contains("[Merger]", true) -> "Merging HD Video + Audio (FFmpeg)..."
                                    line.contains("[ExtractAudio]", true) -> "Converting to ${option.extension.uppercase()} (FFmpeg)..."
                                    etaInSeconds > 0L -> "Downloading via yt-dlp (ETA ${etaInSeconds}s)..."
                                    else -> "Downloading via yt-dlp..."
                                }
                                emitProgress(stage, pct, 0L, 0L)
                            }
                        }
                    } finally {
                        if (activeYtDlpProcessId == processId) activeYtDlpProcessId = null
                    }

                    if (cancelFlag.get()) {
                        tempDir.listFiles()?.filter { it.name.startsWith(outPrefix) }?.forEach { try { it.delete() } catch (_: Exception) {} }
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = "Download cancelled.")) }
                        return@execute
                    }

                    val produced = tempDir.listFiles()
                        ?.filter {
                            it.isFile &&
                                it.name.startsWith(outPrefix) &&
                                !it.name.endsWith(".part") &&
                                !it.name.endsWith(".ytdl") &&
                                !it.name.endsWith(".temp") &&
                                it.length() > 512L
                        }
                        ?.maxByOrNull { it.length() }

                    if (produced == null) {
                        mainHandler.post {
                            onComplete(
                                SaverDownloadResult(
                                    false,
                                    errorMessage = "yt-dlp could not find a playable stream. Try tapping 'Update Engine' or check if link is private."
                                )
                            )
                        }
                        return@execute
                    }

                    val ext = produced.extension.lowercase().ifBlank { option.extension }
                    val finalYtFileName = "${safeName}_${stamp % 10000}.$ext"
                    val finalMime = when (ext) {
                        "mp4" -> "video/mp4"
                        "webm" -> if (option.isAudio) "audio/webm" else "video/webm"
                        "mkv" -> "video/x-matroska"
                        "mp3" -> "audio/mpeg"
                        "m4a" -> "audio/mp4"
                        "opus", "ogg" -> "audio/ogg"
                        "wav" -> "audio/wav"
                        "jpg", "jpeg" -> "image/jpeg"
                        "png" -> "image/png"
                        else -> option.mimeType
                    }

                    emitProgress("Saving to Downloads/TurboSaver/...", 98, produced.length(), produced.length())
                    val saved = saveFileToDownloads(context, produced, finalYtFileName, finalMime)
                    val producedLen = produced.length()
                    tempDir.listFiles()?.filter { it.name.startsWith(outPrefix) }?.forEach { try { it.delete() } catch (_: Exception) {} }

                    if (saved == null) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = "Could not save file to Downloads folder.")) }
                    } else {
                        mainHandler.post { onComplete(SaverDownloadResult(true, saved.first, saved.second, producedLen)) }
                    }
                    return@execute
                }

                if (option.extractAudioOnly) {
                    emitProgress("Fetching source stream for audio...", 5, 0L, option.expectedBytes)
                    val err = downloadUrlToFile(
                        rawUrl = option.url,
                        headers = option.headers,
                        allowCookie = option.allowCookieFallback,
                        destFile = tempVideo,
                        expectedBytes = option.expectedBytes,
                        cancelFlag = cancelFlag
                    ) { dl, tot ->
                        val pct = if (tot > 0) ((dl * 82L) / tot).toInt() else -1
                        emitProgress("Downloading audio source...", pct, dl, tot)
                    }
                    if (err != null) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = err)) }
                        return@execute
                    }
                    emitProgress("Extracting clean M4A music track...", 88, tempVideo.length(), tempVideo.length())
                    val ok = extractAudioFromMp4(tempVideo, tempAudio)
                    if (!ok || !tempAudio.exists() || tempAudio.length() < 512L) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = "No audio track found in video. Try 'Music / Audio MP3 (FFmpeg)' below.")) }
                        return@execute
                    }
                    emitProgress("Saving to Downloads/TurboSaver/...", 97, tempAudio.length(), tempAudio.length())
                    val saved = saveFileToDownloads(context, tempAudio, finalFileName, "audio/mp4")
                    if (saved == null) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = "Could not save audio to Downloads folder.")) }
                    } else {
                        mainHandler.post { onComplete(SaverDownloadResult(true, saved.first, saved.second, tempAudio.length())) }
                    }
                    return@execute
                }

                val hasPairedAudio = !option.pairedAudioUrl.isNullOrBlank() && option.extension == "mp4"

                if (hasPairedAudio) {
                    emitProgress("Downloading HD video stream...", 2, 0L, option.expectedBytes)
                    val vErr = downloadUrlToFile(
                        rawUrl = option.url,
                        headers = option.headers,
                        allowCookie = option.allowCookieFallback,
                        destFile = tempVideo,
                        expectedBytes = 0L,
                        cancelFlag = cancelFlag
                    ) { dl, tot ->
                        val pct = if (tot > 0) ((dl * 72L) / tot).toInt() else -1
                        emitProgress("Downloading HD video...", pct, dl, tot)
                    }
                    if (vErr != null) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = vErr)) }
                        return@execute
                    }

                    emitProgress("Downloading audio track...", 74, 0L, 0L)
                    val aErr = downloadUrlToFile(
                        rawUrl = option.pairedAudioUrl!!,
                        headers = option.pairedAudioHeaders.ifEmpty { option.headers },
                        allowCookie = option.allowCookieFallback,
                        destFile = tempAudio,
                        expectedBytes = 0L,
                        cancelFlag = cancelFlag
                    ) { dl, tot ->
                        val pct = if (tot > 0) 72 + ((dl * 20L) / tot).toInt() else 82
                        emitProgress("Downloading audio track...", pct, dl, tot)
                    }
                    if (aErr != null) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = "Audio track failed ($aErr). Try Universal HD Video (yt-dlp) or Audio Only.")) }
                        return@execute
                    }

                    emitProgress("Merging HD Video + Audio...", 94, tempVideo.length() + tempAudio.length(), tempVideo.length() + tempAudio.length())
                    val muxOk = muxMp4VideoAndAudio(tempVideo, tempAudio, tempMerged)
                    val fileToSave = if (muxOk && tempMerged.exists() && tempMerged.length() > 1024L) tempMerged else tempVideo
                    if (!muxOk) {
                        emitProgress("Saving video file...", 97, fileToSave.length(), fileToSave.length())
                    } else {
                        emitProgress("Saving to Downloads/TurboSaver/...", 97, fileToSave.length(), fileToSave.length())
                    }

                    val saved = saveFileToDownloads(context, fileToSave, finalFileName, option.mimeType)
                    if (saved == null) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = "Could not save file to Downloads folder.")) }
                    } else {
                        val size = fileToSave.length()
                        mainHandler.post { onComplete(SaverDownloadResult(true, saved.first, saved.second, size)) }
                    }
                } else {
                    emitProgress("Connecting to server...", 1, 0L, option.expectedBytes)
                    val err = downloadUrlToFile(
                        rawUrl = option.url,
                        headers = option.headers,
                        allowCookie = option.allowCookieFallback,
                        destFile = tempVideo,
                        expectedBytes = option.expectedBytes,
                        cancelFlag = cancelFlag
                    ) { dl, tot ->
                        val pct = if (tot > 0) ((dl * 96L) / tot).toInt() else -1
                        emitProgress(if (option.isAudio) "Downloading full audio..." else "Downloading full file...", pct, dl, tot)
                    }
                    if (err != null) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = err)) }
                        return@execute
                    }

                    emitProgress("Saving to Downloads/TurboSaver/...", 98, tempVideo.length(), tempVideo.length())
                    val saved = saveFileToDownloads(context, tempVideo, finalFileName, option.mimeType)
                    if (saved == null) {
                        mainHandler.post { onComplete(SaverDownloadResult(false, errorMessage = "Could not save file to Downloads folder.")) }
                    } else {
                        val size = tempVideo.length()
                        mainHandler.post { onComplete(SaverDownloadResult(true, saved.first, saved.second, size)) }
                    }
                }
            } catch (e: Exception) {
                mainHandler.post {
                    onComplete(
                        SaverDownloadResult(
                            false,
                            errorMessage = if (cancelFlag.get()) "Download cancelled." else (e.message ?: "Download failed.")
                        )
                    )
                }
            } finally {
                try { tempVideo.delete() } catch (_: Exception) {}
                try { tempAudio.delete() } catch (_: Exception) {}
                try { tempMerged.delete() } catch (_: Exception) {}
            }
        }
    }

    /**
     * Downloads a URL cleanly using HttpURLConnection with:
     * 1) Direct GET with exact headers
     * 2) Automatic retry with 2 MB HTTP Range chunks (fixes YouTube googlevideo 403/EOF!)
     * Returns null on success, or a human-readable error string on failure.
     */
    private fun downloadUrlToFile(
        rawUrl: String,
        headers: Map<String, String>,
        allowCookie: Boolean,
        destFile: File,
        expectedBytes: Long,
        cancelFlag: AtomicBoolean,
        onBytes: (downloaded: Long, total: Long) -> Unit
    ): String? {
        val url = cleanStreamUrl(rawUrl)
        val isGoogleVideo = url.lowercase().contains("googlevideo.com")

        // Attempt 1: Single GET (no Referer/Cookie mismatch for InnerTube!)
        val directErr = tryDirectDownload(url, headers, allowCookie, destFile, expectedBytes, cancelFlag, onBytes)
        if (directErr == null) return null
        if (cancelFlag.get()) return "Download cancelled."

        // Attempt 2: Chunked 2 MB HTTP Range requests (bypasses googlevideo single-GET throttling & 403)
        if (isGoogleVideo || directErr.contains("403") || directErr.contains("reset") || directErr.contains("Incomplete")) {
            val chunkErr = tryChunkedRangeDownload(url, headers, allowCookie, destFile, expectedBytes, cancelFlag, onBytes)
            if (chunkErr == null) return null
            if (cancelFlag.get()) return "Download cancelled."

            // Attempt 3: Retry with clean Desktop UA and zero extra headers
            val cleanHeaders = mapOf("User-Agent" to DESKTOP_UA, "Accept" to "*/*", "Accept-Encoding" to "identity")
            val retryErr = tryDirectDownload(url, cleanHeaders, false, destFile, expectedBytes, cancelFlag, onBytes)
            if (retryErr == null) return null
            return chunkErr
        }
        return directErr
    }

    private fun openConfiguredConnection(
        urlStr: String,
        headers: Map<String, String>,
        allowCookie: Boolean,
        rangeHeader: String? = null
    ): HttpURLConnection {
        var currentUrl = urlStr
        var redirects = 0
        while (redirects < 6) {
            val conn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 14000
                readTimeout = 25000
                requestMethod = "GET"
                var hasUa = false
                var hasEnc = false
                var hasCookie = false
                headers.forEach { (k, v) ->
                    if (v.isNotBlank()) {
                        setRequestProperty(k, v)
                        if (k.equals("User-Agent", true)) hasUa = true
                        if (k.equals("Accept-Encoding", true)) hasEnc = true
                        if (k.equals("Cookie", true)) hasCookie = true
                    }
                }
                if (!hasUa) setRequestProperty("User-Agent", DESKTOP_UA)
                if (!hasEnc) setRequestProperty("Accept-Encoding", "identity")
                if (!hasCookie && allowCookie) {
                    val ck = getSafeCookie(currentUrl)
                    if (ck.isNotBlank()) setRequestProperty("Cookie", ck)
                }
                if (!rangeHeader.isNullOrBlank()) {
                    setRequestProperty("Range", rangeHeader)
                }
            }
            val code = conn.responseCode
            if (code in listOf(301, 302, 303, 307, 308)) {
                val loc = conn.getHeaderField("Location")
                conn.disconnect()
                if (loc.isNullOrBlank()) return conn
                currentUrl = URL(URL(currentUrl), loc).toString()
                redirects++
                continue
            }
            return conn
        }
        return (URL(currentUrl).openConnection() as HttpURLConnection)
    }

    private fun tryDirectDownload(
        url: String,
        headers: Map<String, String>,
        allowCookie: Boolean,
        destFile: File,
        expectedBytes: Long,
        cancelFlag: AtomicBoolean,
        onBytes: (Long, Long) -> Unit
    ): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = openConfiguredConnection(url, headers, allowCookie, rangeHeader = null)
            val code = conn.responseCode
            if (code !in 200..299) {
                return "Server rejected download (HTTP $code)"
            }
            val total = conn.contentLengthLong.let { if (it > 0) it else expectedBytes }
            if (destFile.exists()) destFile.delete()
            var downloaded = 0L
            var lastUi = 0L
            val buf = ByteArray(64 * 1024)
            conn.inputStream.use { input ->
                FileOutputStream(destFile).use { output ->
                    while (true) {
                        if (cancelFlag.get()) return "Download cancelled."
                        val n = input.read(buf)
                        if (n == -1) break
                        output.write(buf, 0, n)
                        downloaded += n
                        val now = System.currentTimeMillis()
                        if (now - lastUi >= 160L) {
                            lastUi = now
                            onBytes(downloaded, total)
                        }
                    }
                    output.flush()
                }
            }
            onBytes(downloaded, maxOf(total, downloaded))
            if (downloaded < 512L) {
                return "Empty response from server (0 KB)"
            }
            if (total > 0L && downloaded < (total * 95L) / 100L) {
                return "Incomplete download (${downloaded / 1024} / ${total / 1024} KB)"
            }
            null
        } catch (e: Exception) {
            e.message ?: "Network error during download"
        } finally {
            conn?.disconnect()
        }
    }

    private fun tryChunkedRangeDownload(
        url: String,
        headers: Map<String, String>,
        allowCookie: Boolean,
        destFile: File,
        expectedBytes: Long,
        cancelFlag: AtomicBoolean,
        onBytes: (Long, Long) -> Unit
    ): String? {
        val chunkSize = 2L * 1024L * 1024L // 2 MB chunks
        var start = 0L
        var totalSize = expectedBytes
        var lastUi = 0L
        val buf = ByteArray(64 * 1024)
        if (destFile.exists()) destFile.delete()

        return try {
            FileOutputStream(destFile, false).use { output ->
                while (true) {
                    if (cancelFlag.get()) return "Download cancelled."
                    val end = start + chunkSize - 1L
                    var conn: HttpURLConnection? = null
                    try {
                        // Use HTTP Range header first (works cleanly with signed googlevideo URLs!)
                        conn = openConfiguredConnection(url, headers, allowCookie, rangeHeader = "bytes=$start-$end")
                        val code = conn.responseCode
                        if (code == 416) break // Reached EOF
                        if (code !in 200..299) {
                            return "Server rejected chunk (HTTP $code)"
                        }
                        if (totalSize <= 0L) {
                            val cr = conn.getHeaderField("Content-Range").orEmpty() // bytes 0-2097151/12345678
                            val parsedTotal = cr.substringAfter("/", "").trim().toLongOrNull()
                            if (parsedTotal != null && parsedTotal > 0L) {
                                totalSize = parsedTotal
                            } else if (conn.contentLengthLong > 0L && code == 200) {
                                totalSize = conn.contentLengthLong
                            }
                        }
                        var chunkGot = 0L
                        conn.inputStream.use { input ->
                            while (true) {
                                if (cancelFlag.get()) return "Download cancelled."
                                val n = input.read(buf)
                                if (n == -1) break
                                output.write(buf, 0, n)
                                chunkGot += n
                                val now = System.currentTimeMillis()
                                if (now - lastUi >= 160L) {
                                    lastUi = now
                                    onBytes(start + chunkGot, totalSize)
                                }
                            }
                        }
                        start += chunkGot
                        if (code == 200 || chunkGot == 0L) break // Server sent whole file or EOF
                        if (totalSize > 0L && start >= totalSize) break
                    } finally {
                        conn?.disconnect()
                    }
                }
                output.flush()
            }
            onBytes(start, maxOf(totalSize, start))
            if (start < 512L) "Empty chunked download" else null
        } catch (e: Exception) {
            e.message ?: "Chunked download failed"
        }
    }

    /**
     * Losslessly merges separate MP4 video + M4A audio into ONE playable MP4 file using Android MediaMuxer!
     * Zero re-encoding, super fast (~1-2s), works on Android 7–15 with zero external libraries.
     */
    private fun muxMp4VideoAndAudio(videoFile: File, audioFile: File, outFile: File): Boolean {
        var muxer: MediaMuxer? = null
        val videoExtractor = MediaExtractor()
        val audioExtractor = MediaExtractor()
        return try {
            if (outFile.exists()) outFile.delete()
            videoExtractor.setDataSource(videoFile.absolutePath)
            audioExtractor.setDataSource(audioFile.absolutePath)

            var videoTrackIdx = -1
            var videoFormat: MediaFormat? = null
            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/")) {
                    videoTrackIdx = i
                    videoFormat = fmt
                    break
                }
            }

            var audioTrackIdx = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until audioExtractor.trackCount) {
                val fmt = audioExtractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    audioFormat = fmt
                    break
                }
            }

            if (videoTrackIdx < 0 || audioTrackIdx < 0 || videoFormat == null || audioFormat == null) {
                return false
            }

            muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outVideoTrack = muxer.addTrack(videoFormat)
            val outAudioTrack = muxer.addTrack(audioFormat)
            muxer.start()

            videoExtractor.selectTrack(videoTrackIdx)
            audioExtractor.selectTrack(audioTrackIdx)

            val buf = ByteBuffer.allocate(1024 * 1024)
            val info = MediaCodec.BufferInfo()

            // Copy all video samples
            while (true) {
                val sampleSize = videoExtractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = videoExtractor.sampleTime
                info.flags = videoExtractor.sampleFlags
                muxer.writeSampleData(outVideoTrack, buf, info)
                videoExtractor.advance()
            }

            // Copy all audio samples
            while (true) {
                val sampleSize = audioExtractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = audioExtractor.sampleTime
                info.flags = audioExtractor.sampleFlags
                muxer.writeSampleData(outAudioTrack, buf, info)
                audioExtractor.advance()
            }

            muxer.stop()
            true
        } catch (_: Exception) {
            false
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            try { videoExtractor.release() } catch (_: Exception) {}
            try { audioExtractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Losslessly extracts the audio track (AAC/MP4A) from any MP4 video file into a clean playable .m4a file.
     * Zero re-encoding, completes in under a second for Reels, X/Twitter, Facebook, and Reddit videos!
     */
    private fun extractAudioFromMp4(videoFile: File, outAudioFile: File): Boolean {
        var muxer: MediaMuxer? = null
        val extractor = MediaExtractor()
        return try {
            if (outAudioFile.exists()) outAudioFile.delete()
            extractor.setDataSource(videoFile.absolutePath)
            var audioTrackIdx = -1
            var audioFormat: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/")) {
                    audioTrackIdx = i
                    audioFormat = fmt
                    break
                }
            }
            if (audioTrackIdx < 0 || audioFormat == null) return false

            muxer = MediaMuxer(outAudioFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val outTrack = muxer.addTrack(audioFormat)
            muxer.start()
            extractor.selectTrack(audioTrackIdx)

            val buf = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()
            while (true) {
                val sampleSize = extractor.readSampleData(buf, 0)
                if (sampleSize < 0) break
                info.offset = 0
                info.size = sampleSize
                info.presentationTimeUs = extractor.sampleTime
                info.flags = extractor.sampleFlags
                muxer.writeSampleData(outTrack, buf, info)
                extractor.advance()
            }
            muxer.stop()
            true
        } catch (_: Exception) {
            false
        } finally {
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
        }
    }

    /**
     * Saves completed file directly to Downloads/TurboSaver/ using Scoped Storage MediaStore (Android 10+)
     * with automatic fallback to root Downloads/ or legacy directory for maximum OEM compatibility.
     */
    private fun saveFileToDownloads(
        context: Context,
        srcFile: File,
        fileName: String,
        mimeType: String
    ): Pair<String, String>? {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val resolver = context.contentResolver
                val attempts = listOf(
                    "${Environment.DIRECTORY_DOWNLOADS}/TurboSaver",
                    Environment.DIRECTORY_DOWNLOADS
                )
                for (relPath in attempts) {
                    try {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                            put(MediaStore.Downloads.MIME_TYPE, mimeType)
                            put(MediaStore.Downloads.RELATIVE_PATH, relPath)
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: continue
                        resolver.openOutputStream(uri)?.use { out ->
                            FileInputStream(srcFile).use { input ->
                                input.copyTo(out, bufferSize = 64 * 1024)
                            }
                        } ?: continue
                        values.clear()
                        values.put(MediaStore.Downloads.IS_PENDING, 0)
                        resolver.update(uri, values, null, null)
                        return fileName to uri.toString()
                    } catch (_: Exception) {
                        continue
                    }
                }
                null
            } else {
                @Suppress("DEPRECATION")
                val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "TurboSaver")
                if (!dir.exists()) dir.mkdirs()
                val dest = File(dir, fileName)
                FileInputStream(srcFile).use { input ->
                    FileOutputStream(dest).use { output ->
                        input.copyTo(output, bufferSize = 64 * 1024)
                    }
                }
                MediaScannerConnection.scanFile(context, arrayOf(dest.absolutePath), arrayOf(mimeType), null)
                fileName to Uri.fromFile(dest).toString()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun extractMeta(html: String, prop: String): String {
        val escaped = Pattern.quote(prop)
        val p1 = Pattern.compile("<meta[^>]+(?:property|name)=[\"']$escaped[\"'][^>]+content=[\"']([^\"']+)[\"']", Pattern.CASE_INSENSITIVE)
        val m1 = p1.matcher(html)
        if (m1.find()) return m1.group(1).orEmpty()
        val p2 = Pattern.compile("<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+(?:property|name)=[\"']$escaped[\"']", Pattern.CASE_INSENSITIVE)
        val m2 = p2.matcher(html)
        return if (m2.find()) m2.group(1).orEmpty() else ""
    }

    private fun extractTitleTag(html: String): String {
        val m = Pattern.compile("<title[^>]*>([^<]+)</title>", Pattern.CASE_INSENSITIVE).matcher(html)
        return if (m.find()) m.group(1).orEmpty().trim() else ""
    }

    private fun extractAllVideoUrls(html: String): List<String> {
        val found = LinkedHashSet<String>()
        val patterns = listOf(
            "\"video_url\"\\s*:\\s*\"(https:[^\"]+)\"",
            "\"playable_url_quality_hd\"\\s*:\\s*\"(https:[^\"]+)\"",
            "\"playable_url\"\\s*:\\s*\"(https:[^\"]+)\"",
            "\"browser_native_hd_url\"\\s*:\\s*\"(https:[^\"]+)\"",
            "\"browser_native_sd_url\"\\s*:\\s*\"(https:[^\"]+)\"",
            "\"contentUrl\"\\s*:\\s*\"(https:[^\"]+\\.mp4[^\"]*)\"",
            "<video[^>]+src=[\"'](https://[^\"']+)[\"']",
            "<source[^>]+src=[\"'](https://[^\"']+)[\"']",
            "(https://[^\"'\\s<>\\\\]+\\.mp4[^\"'\\s<>\\\\]*)"
        )
        for (p in patterns) {
            val m = Pattern.compile(p, Pattern.CASE_INSENSITIVE).matcher(html)
            while (m.find() && found.size < 6) {
                val raw = m.group(1).orEmpty()
                if (raw.startsWith("http") && !raw.contains("static.cdninstagram") && !raw.contains(".mp4.jpg")) {
                    found.add(raw)
                }
            }
        }
        return found.toList()
    }

    private fun extractEmbeddedImageUrl(html: String): List<String> {
        val found = LinkedHashSet<String>()
        val patterns = listOf(
            "\"display_url\"\\s*:\\s*\"(https:[^\"]+)\"",
            "class=\"EmbeddedMediaImage\"[^>]+src=\"(https://[^\"]+)\""
        )
        for (p in patterns) {
            val m = Pattern.compile(p, Pattern.CASE_INSENSITIVE).matcher(html)
            while (m.find() && found.size < 3) {
                val u = m.group(1).orEmpty()
                if (u.startsWith("http")) found.add(u)
            }
        }
        return found.toList()
    }

    private fun unescapeMediaUrl(raw: String): String {
        var s = decodeHtmlEntities(raw)
            .replace("\\u0026", "&")
            .replace("\\u002F", "/")
            .replace("\\u002f", "/")
            .replace("\\/", "/")
            .replace("\\u003d", "=")
            .replace("\\u003D", "=")
            .replace("\\\\u0026", "&")
            .trim()
        if (s.contains("%25")) {
            try {
                s = URLDecoder.decode(s, "UTF-8")
            } catch (_: Exception) {
            }
        }
        return s
    }

    private fun decodeHtmlEntities(s: String): String =
        s.replace("&amp;", "&")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&#x27;", "'")
            .replace("&#x2F;", "/")
            .replace("&#064;", "@")

    fun approxSizeLabel(bytes: Long): String {
        if (bytes <= 0L) return ""
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return if (mb >= 1.0) String.format(" · %.1f MB", mb) else String.format(" · %d KB", (bytes / 1024L).coerceAtLeast(1L))
    }

    fun getSafeCookie(url: String): String = try {
        CookieManager.getInstance().getCookie(url).orEmpty()
    } catch (_: Exception) {
        ""
    }
}
