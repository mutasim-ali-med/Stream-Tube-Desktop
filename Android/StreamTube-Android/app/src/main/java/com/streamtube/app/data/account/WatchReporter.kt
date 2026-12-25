package com.streamtube.app.data.account

import android.util.Log
import com.streamtube.app.data.innertube.InnerTube
import com.streamtube.app.data.innertube.InnerTubeAuth
import com.streamtube.app.data.innertube.J
import com.streamtube.app.data.net.Http
import com.streamtube.app.data.prefs.SettingsRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Reports what the signed-in account watches to its YouTube watch history, as the desktop
 * app does: a playback ping at the start, then watchtime pings at 10, 20 and 30 seconds and
 * every 40 seconds after, and on pause and when the video is left. Prefers the Google web
 * session when connected, otherwise falls back to the TV sign-in.
 *
 * Only while signed in and Settings › History & privacy › Save watch history is on. The
 * pings go out one after another, in order.
 */
class WatchReporter(
    private val account: AccountRepository,
    private val settings: SettingsRepository,
    scope: CoroutineScope,
) {
    private val queue = Channel<suspend () -> Unit>(Channel.UNLIMITED)

    private var videoId: String? = null
    private var tracker: Tracking.Tracker? = null
    private var startedAt = 0.0
    private var lastPing = 0.0
    /** Where the stretch since the last report began. */
    private var from = 0.0
    private var pings = 0
    private var playing = true

    init {
        scope.launch {
            for (work in queue) {
                try {
                    work()
                } catch (e: Exception) {
                    if (e is CancellationException) throw e
                    // Never the exception itself: it can carry details of a signed-in request.
                    Log.w(TAG, "watch history report failed (${e::class.java.simpleName})")
                }
            }
        }
    }

    private val enabled: Boolean get() = settings.current.saveWatchHistory && account.signedIn

    private fun channelKey(): String = when {
        account.web.value != null ->
            "web:${account.webPageId.value.orEmpty()}|${account.web.value?.name.orEmpty()}"
        account.tvMatchesActiveChannel() && account.tv.value != null ->
            "tv:${account.tv.value?.handle ?: account.tv.value?.name.orEmpty()}"
        else -> ""
    }

    /** A video started playing at [position] seconds. */
    fun begin(id: String, position: Double, length: Double) {
        if (videoId == id) return
        finish(null)
        videoId = id
        if (!enabled) return
        val key = channelKey()
        startedAt = now()
        lastPing = startedAt
        from = position
        pings = 0
        playing = true
        enqueue {
            val t = account.webAuth()?.let { Tracking.startWeb(it, id, position, length, key) }
                ?: account.activeTvAuth()?.let { Tracking.start(it.token, id, position, length, key) }
                ?: return@enqueue
            if (videoId == id && channelKey() == key) tracker = t
        }
    }

    /** Where playback is: reports when one is due, or when it paused or went on again. */
    fun progress(position: Double, playing: Boolean) {
        val t = tracker ?: return
        if (!position.isFinite() || position < 0 || !enabled) return
        val every = if (pings < 3) 10 else 40
        if (playing != this.playing || (playing && now() - lastPing >= every)) report(t, position, playing, last = false)
    }

    /** A seek: the next stretch starts at the new spot. */
    fun seeked(position: Double) {
        if (position.isFinite() && position >= 0) from = position
    }

    /** The video is left (another one, the end, or the player closed): the last report. */
    fun finish(position: Double?) {
        val t = tracker
        if (position != null && t != null && position.isFinite() && position >= 0 && enabled) report(t, position, playing = false, last = true)
        tracker = null
        videoId = null
    }

    private fun report(t: Tracking.Tracker, cmt: Double, playing: Boolean, last: Boolean) {
        val r = Tracking.Report(cmt = cmt, st = from, playing = playing, rt = now() - startedAt, last = last)
        from = cmt
        lastPing = now()
        pings++
        this.playing = playing
        enqueue {
            if (channelKey() != t.channelKey) return@enqueue
            when (t.mode) {
                Tracking.Mode.TV -> {
                    val auth = account.activeTvAuth() ?: return@enqueue
                    Tracking.report(auth.token, t, r)
                }
                Tracking.Mode.WEB -> {
                    val auth = account.webAuth() ?: return@enqueue
                    Tracking.reportWeb(auth, t, r)
                }
            }
        }
    }

    /** No more reports: the ones already queued still go out. */
    fun close() {
        queue.close()
    }

    private fun enqueue(work: suspend () -> Unit) {
        queue.trySend(work)
    }

    private fun now() = System.nanoTime() / 1e9

    private companion object {
        const val TAG = "WatchReporter"
    }
}

/** The requests behind [WatchReporter] (port of the iOS core's `tracking.rs`). */
internal object Tracking {
    // The desktop app's TV5 client: the one the pings claim to be.
    const val TV5_VERSION = "5.20251120"
    const val TV5_UA = "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1"

    enum class Mode { TV, WEB }

    /** One playback being reported. [cpn] is the same for every ping of it. */
    data class Tracker(
        val videoId: String,
        val playback: String,
        val watchtime: String,
        val cpn: String,
        val len: Double,
        val mode: Mode = Mode.TV,
        val channelKey: String = "",
        val clientVersion: String = InnerTube.WEB_VERSION,
    )

    // Tracking requests carry account credentials: never follow redirects or cache responses.
    private val trackingClient by lazy {
        Http.client.newBuilder()
            .cache(null)
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(10, TimeUnit.SECONDS)
            .build()
    }

    @Volatile private var cachedCver: Pair<String, Long>? = null
    @Volatile private var cachedSts: Pair<Long, Long>? = null

    /** Extracts YouTube's live WEB client version from `ytcfg` on an embed page. */
    fun parseWebClientVersion(html: String): String? {
        val marker = "\"INNERTUBE_CLIENT_VERSION\":\""
        val i = html.indexOf(marker)
        if (i < 0) return null
        val start = i + marker.length
        val end = html.indexOf('"', start)
        if (end <= start) return null
        val v = html.substring(start, end)
        return v.takeIf { it.all { c -> c in '0'..'9' || c == '.' } }
    }

    /** Extracts the hex player bundle id from YouTube's `iframe_api` script. */
    fun parsePlayerId(api: String): String? {
        val rest = api.substringAfter("/s/player/", "").ifEmpty { api.substringAfter("player\\/", "") }
        if (rest.isEmpty()) return null
        val id = rest.takeWhile { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }
        return id.takeIf { it.isNotEmpty() }
    }

    /** Extracts the web player `signatureTimestamp` from `base.js`. */
    fun parseSts(js: String): Long? {
        for (k in listOf("signatureTimestamp:", "sts:")) {
            val idx = js.indexOf(k)
            if (idx < 0) continue
            val digits = js.substring(idx + k.length).takeWhile { it in '0'..'9' }
            val v = digits.toLongOrNull()
            if (v != null && v > 0) return v
        }
        return null
    }

    /** Scrapes and caches YouTube's live WEB client version for an hour (fallback: pinned constant). */
    suspend fun webClientVersion(): String {
        val now = System.currentTimeMillis()
        cachedCver?.let { (v, at) -> if (now - at < 3600_000L) return v }
        val found = withContext(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder()
                    .url("https://www.youtube.com/embed/aqz-KE-bpKQ")
                    .header("User-Agent", Http.BROWSER_UA)
                    .build()
                Http.client.newCall(req).execute().use { r ->
                    if (!r.isSuccessful) null else parseWebClientVersion(r.body.string())
                }
            }.getOrNull()
        }
        val v = found ?: InnerTube.WEB_VERSION
        if (found != null) cachedCver = v to now
        return v
    }

    /** Resolves and caches the web player's `signatureTimestamp` for 6 hours. */
    suspend fun webSts(videoId: String): Long? {
        val now = System.currentTimeMillis()
        cachedSts?.let { (v, at) -> if (now - at < 6 * 3600_000L) return v }
        // First reuse NewPipeExtractor's cached signature timestamp (zero extra bytes).
        val fromNewPipe = try {
            val cls = Class.forName("org.schabi.newpipe.extractor.services.youtube.YoutubeJavaScriptPlayerManager")
            val m = cls.getMethod("getSignatureTimestamp", String::class.java)
            (m.invoke(null, videoId) as? Number)?.toLong()?.takeIf { it > 0 }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Throwable) {
            null
        }
        val resolved = fromNewPipe ?: withContext(Dispatchers.IO) {
            runCatching {
                val apiReq = Request.Builder()
                    .url("https://www.youtube.com/iframe_api")
                    .header("User-Agent", Http.BROWSER_UA)
                    .build()
                val api = Http.client.newCall(apiReq).execute().use { r ->
                    if (!r.isSuccessful) return@runCatching null
                    r.body.string()
                }
                val id = parsePlayerId(api) ?: return@runCatching null
                val jsReq = Request.Builder()
                    .url("https://www.youtube.com/s/player/$id/player_ias.vflset/en_US/base.js")
                    .header("User-Agent", Http.BROWSER_UA)
                    .build()
                Http.client.newCall(jsReq).execute().use { r ->
                    if (!r.isSuccessful) null else parseSts(r.body.string())
                }
            }.getOrNull()
        }
        if (resolved != null) cachedSts = resolved to now
        return resolved
    }

    /** The stretch watched since the last report: from [st] to [cmt], [rt] seconds after the start. */
    data class Report(val cmt: Double, val st: Double, val playing: Boolean, val rt: Double, val last: Boolean = false)

    private val random = SecureRandom()
    private const val CPN_CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"

    /** A fresh client playback nonce: 16 of YouTube's URL-safe base64 characters. */
    fun cpn(): String = buildString { repeat(16) { append(CPN_CHARS[random.nextInt(64)]) } }

    /** Tracking URLs come back on `s.youtube.com`; the pings go to `www`, which answers the same. */
    fun www(url: String): String = if (url.startsWith("https://s.youtube.com/")) "https://www.youtube.com/" + url.removePrefix("https://s.youtube.com/") else url

    /** `https://youtube.com/…` or `https://<anything>.youtube.com/…` only: a ping carries the account's token. */
    fun isYouTube(url: String): Boolean {
        if (!url.startsWith("https://")) return false
        val host = url.removePrefix("https://").split('/', '?').first()
        return host == "youtube.com" || host.endsWith(".youtube.com")
    }

    /** [base] with [fields] added; a field already in it is replaced, never repeated. */
    fun statsUrl(base: String, fields: List<Pair<String, String>>): String {
        val path = base.substringBefore('?')
        val pairs = base.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
            .map { it.substringBefore('=') to it.substringAfter('=', "") }.toMutableList()
        for ((k, v) in fields) {
            val i = pairs.indexOfFirst { it.first == k }
            if (i >= 0) pairs[i] = k to v else pairs += k to v
        }
        return path + "?" + pairs.joinToString("&") { "${it.first}=${it.second}" }
    }

    /** Gets the tracking URLs as the TV account and sends the playback ping. [len]: the length the app knows. */
    suspend fun start(token: String, videoId: String, position: Double, len: Double, channelKey: String = ""): Tracker {
        val r = tvPlayer(token, videoId)
        fun url(k: String) = J.s(r, "/playbackTracking/$k/baseUrl")?.let(::www)
        val status = J.s(r, "/playabilityStatus/status").orEmpty()
        val t = Tracker(
            videoId = videoId,
            playback = url("videostatsPlaybackUrl") ?: throw IOException("no playback tracking ($status)"),
            watchtime = url("videostatsWatchtimeUrl") ?: throw IOException("no watchtime tracking ($status)"),
            cpn = cpn(),
            len = J.s(r, "/videoDetails/lengthSeconds")?.toDoubleOrNull()?.takeIf { it > 0 } ?: len,
            mode = Mode.TV,
            channelKey = channelKey,
        )
        ping(token, t, t.playback, 0.0, listOf("cmt" to f3(position), "rtn" to "0", "state" to "playing"))
        return t
    }

    /** Gets the tracking URLs as the Web account (with live client version and STS) and sends the playback ping. */
    suspend fun startWeb(auth: InnerTubeAuth.Cookies, videoId: String, position: Double, len: Double, channelKey: String = ""): Tracker {
        val cver = webClientVersion()
        val sts = webSts(videoId)
        val r = InnerTube.call("player", InnerTube.Client.WEB, auth, clientVersion = cver) {
            put("videoId", videoId); put("contentCheckOk", true); put("racyCheckOk", true)
            if (sts != null) {
                putJsonObject("playbackContext") {
                    putJsonObject("contentPlaybackContext") {
                        put("signatureTimestamp", sts)
                        put("html5Preference", "HTML5_PREF_WANTS")
                    }
                }
            }
        }
        if (J.bool(J.at(r, "/responseContext/mainAppWebResponseContext/loggedOut")) == true) {
            throw IOException("web session logged out")
        }
        fun url(k: String) = J.s(r, "/playbackTracking/$k/baseUrl")?.let(::www)
        val status = J.s(r, "/playabilityStatus/status").orEmpty()
        val t = Tracker(
            videoId = videoId,
            playback = url("videostatsPlaybackUrl") ?: throw IOException("no playback tracking ($status)"),
            watchtime = url("videostatsWatchtimeUrl") ?: throw IOException("no watchtime tracking ($status)"),
            cpn = cpn(),
            len = J.s(r, "/videoDetails/lengthSeconds")?.toDoubleOrNull()?.takeIf { it > 0 } ?: len,
            mode = Mode.WEB,
            channelKey = channelKey,
            clientVersion = cver,
        )
        pingWeb(auth, t, t.playback, 0.0, listOf("cmt" to f3(position), "rtn" to "0", "state" to "playing"))
        return t
    }

    /** Reports the stretch watched since the last report (TV sign-in). */
    suspend fun report(token: String, t: Tracker, r: Report) {
        ping(token, t, t.watchtime, r.rt, watchtimeFields(r))
    }

    /** Reports the stretch watched since the last report (Web brand account). */
    suspend fun reportWeb(auth: InnerTubeAuth.Cookies, t: Tracker, r: Report) {
        pingWeb(auth, t, t.watchtime, r.rt, watchtimeFields(r))
    }

    fun watchtimeFields(r: Report): List<Pair<String, String>> {
        // A jump (seek) starts a new stretch at the new spot.
        val st = if (r.cmt >= r.st && r.cmt - r.st < 120) r.st else r.cmt
        val rtn = String.format(Locale.US, "%.0f", maxOf(r.rt, 1.0))
        return buildList {
            add("cmt" to f3(r.cmt)); add("st" to f3(st)); add("et" to f3(r.cmt))
            add("state" to if (r.playing) "playing" else "paused")
            add("rtn" to rtn); add("rti" to rtn); add("idpj" to "-1"); add("ldpj" to "-1")
            if (r.last) add("final" to "1")
        }
    }

    private fun f3(x: Double) = String.format(Locale.US, "%.3f", x)

    /** The TV client's player response, as the account. */
    private suspend fun tvPlayer(token: String, videoId: String) = withContext(Dispatchers.IO) {
        val body = buildJsonObject {
            put("videoId", videoId); put("contentCheckOk", true); put("racyCheckOk", true)
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "TVHTML5"); put("clientVersion", TV5_VERSION)
                    put("deviceMake", "Samsung"); put("deviceModel", "UKS9800"); put("osName", "Tizen"); put("osVersion", "2.4.0")
                    put("userAgent", TV5_UA); put("hl", InnerTube.language); put("gl", InnerTube.region)
                }
            }
        }
        val req = Request.Builder()
            .url("https://www.youtube.com/youtubei/v1/player?prettyPrint=false")
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("User-Agent", TV5_UA)
            .header("Authorization", "Bearer $token")
            .header("X-YouTube-Client-Name", "7")
            .header("X-YouTube-Client-Version", TV5_VERSION)
            .header("Origin", "https://www.youtube.com")
            .build()
        Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("player answered HTTP ${r.code}")
            InnerTube.parse(r.body.string())
        }
    }

    private suspend fun ping(token: String, t: Tracker, base: String, rt: Double, fields: List<Pair<String, String>>) = withContext(Dispatchers.IO) {
        if (!isYouTube(base)) throw IOException("unexpected stats host")
        val all = listOf(
            "ver" to "2", "cpn" to t.cpn, "c" to "TVHTML5", "cver" to TV5_VERSION, "cplayer" to "UNIPLAYER",
            "cplatform" to "TV", "cos" to "Tizen", "cosver" to "2.4.0", "fs" to "0", "volume" to "100", "muted" to "0",
            "lact" to "1200", "len" to f3(t.len), "rt" to f3(rt),
        ) + fields
        val req = Request.Builder().url(statsUrl(base, all))
            .header("User-Agent", TV5_UA)
            .header("Authorization", "Bearer $token")
            .header("Referer", "https://www.youtube.com/watch?v=${t.videoId}")
            .header("Origin", "https://www.youtube.com")
            .build()
        fun send(): Int = trackingClient.newCall(req).execute().use { it.code }
        // One retry on a server error, as the desktop app.
        val status = runCatching { send() }.getOrNull()?.takeIf { it < 500 } ?: send()
        if (status !in 200..299) throw IOException("stats answered HTTP $status")
    }

    private suspend fun pingWeb(auth: InnerTubeAuth.Cookies, t: Tracker, base: String, rt: Double, fields: List<Pair<String, String>>) = withContext(Dispatchers.IO) {
        if (!isYouTube(base)) throw IOException("unexpected stats host")
        val all = listOf(
            "ver" to "2", "cpn" to t.cpn, "c" to "WEB", "cver" to t.clientVersion, "cplayer" to "UNIPLAYER",
            "cplatform" to "DESKTOP", "cbr" to "Chrome", "cbrver" to "140.0.0.0", "cos" to "Windows", "cosver" to "10.0",
            "fs" to "0", "volume" to "100", "muted" to "0", "lact" to "1200", "len" to f3(t.len), "rt" to f3(rt),
        ) + fields
        val req = Request.Builder().url(statsUrl(base, all))
            .header("User-Agent", Http.BROWSER_UA)
            .header("Cookie", auth.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
            .apply {
                InnerTube.sapisidHash(auth.cookies)?.let { header("Authorization", it) }
                header("X-Origin", InnerTube.ORIGIN)
                header("X-Goog-AuthUser", auth.sessionIndex.coerceAtLeast(0).toString())
                auth.pageId?.takeIf { InnerTube.isValidPageId(it) }?.let { header("X-Goog-PageId", it) }
            }
            .header("Referer", "https://www.youtube.com/watch?v=${t.videoId}")
            .header("Origin", InnerTube.ORIGIN)
            .build()
        fun send(): Int = trackingClient.newCall(req).execute().use { it.code }
        val status = runCatching { send() }.getOrNull()?.takeIf { it < 500 } ?: send()
        if (status !in 200..299) throw IOException("stats answered HTTP $status")
    }
}
