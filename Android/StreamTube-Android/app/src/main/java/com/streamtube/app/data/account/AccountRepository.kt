package com.streamtube.app.data.account

import com.streamtube.app.data.innertube.InnerTube
import com.streamtube.app.data.innertube.InnerTubeAuth
import com.streamtube.app.data.innertube.ItemPage
import com.streamtube.app.data.innertube.Items
import com.streamtube.app.data.innertube.J
import com.streamtube.app.data.innertube.J.get
import com.streamtube.app.data.model.ChannelItem
import com.streamtube.app.data.model.VideoItem
import com.streamtube.app.data.net.Http
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.security.SecureRandom

@Serializable
data class AccountInfo(val name: String, val handle: String? = null, val avatar: String? = null)

/** A YouTube channel (the Google account's own channel or a brand account) on a web session. */
data class WebChannel(
    val name: String,
    val handle: String? = null,
    val avatar: String? = null,
    /** Null for the Google account's own (personal) channel; numeric page id for a brand account. */
    val pageId: String? = null,
    val byline: String? = null,
    val hasChannel: Boolean = true,
    val isSelected: Boolean = false,
) {
    val isBrandAccount: Boolean get() = pageId != null
}

/** A code for the user to approve at youtube.com/activate. */
class DeviceCode(val deviceCode: String, val userCode: String, val intervalSec: Int, val expiresInSec: Int) {
    /** The activation page with the code already filled in. */
    val activateUrl: String get() = "https://www.youtube.com/activate?user_code=" + java.net.URLEncoder.encode(userCode, "UTF-8")
}

sealed interface PollResult {
    data object Pending : PollResult
    data object SlowDown : PollResult
    data class Approved(val account: AccountInfo) : PollResult
}

@Serializable
private data class TvSession(val accessToken: String, val refreshToken: String, val expiresAt: Long, val account: AccountInfo)

@Serializable
private data class WebSession(
    val cookies: Map<String, String>,
    val pageId: String? = null,
    val account: AccountInfo,
    val sessionIndex: Int = 0,
)

@Serializable
private data class Stored(
    val tv: TvSession? = null,
    val web: WebSession? = null,
    val savedTv: List<TvSession> = emptyList(),
)

/**
 * The two ways of signing in that the desktop app offers:
 *  - the TV sign-in (YouTube's device flow): personal feeds, subscriptions, likes and dislikes;
 *  - the browser session (youtube.com's own cookies): posting comments and replies, liking comments.
 *
 * Secrets stay in [SecureStore]; nothing here logs or exports them.
 */
class AccountRepository(private val store: SecureStore) {
    private val lock = Mutex()
    private var stored: Stored = load()

    private val _tv = MutableStateFlow(stored.tv?.account)
    /** The TV sign-in's account, or null when signed out. */
    val tv: StateFlow<AccountInfo?> = _tv.asStateFlow()

    private val _tvAccounts = MutableStateFlow(allTvAccounts(stored))
    /** Every TV sign-in channel saved on this device, active one first. */
    val tvAccounts: StateFlow<List<AccountInfo>> = _tvAccounts.asStateFlow()

    private val _web = MutableStateFlow(stored.web?.account)
    /** The browser session's account, or null when not connected. */
    val web: StateFlow<AccountInfo?> = _web.asStateFlow()

    private val _webPageId = MutableStateFlow(stored.web?.pageId)
    /** Active brand account page id for the browser session, or null for the main account. */
    val webPageId: StateFlow<String?> = _webPageId.asStateFlow()

    val signedIn: Boolean get() = _tv.value != null || _web.value != null

    /** The account to show: the browser session's, else the TV sign-in's. */
    val account: kotlinx.coroutines.flow.Flow<AccountInfo?> = kotlinx.coroutines.flow.combine(_web, _tv) { w, t -> w ?: t }

    /** Whether the active TV token belongs to the active channel (always true in TV-only mode). */
    fun tvMatchesActiveChannel(): Boolean {
        val t = stored.tv?.account ?: return false
        val w = stored.web?.account ?: return true
        return sameAccount(t, w)
    }

    /** TV bearer token only when it matches the active channel (prevents acting on the wrong brand account). */
    suspend fun activeTvAuth(): InnerTubeAuth.Bearer? = if (tvMatchesActiveChannel()) tvAuth() else null

    /** For comments: the browser session (what youtube.com itself uses), else the matching TV sign-in. */
    suspend fun commentAuth(): InnerTubeAuth? = webAuth() ?: activeTvAuth()

    private fun allTvAccounts(s: Stored): List<AccountInfo> = (listOfNotNull(s.tv) + s.savedTv).map { it.account }

    private fun Stored.withActivatedTv(next: TvSession): Stored {
        val others = (listOfNotNull(tv) + savedTv)
            .filterNot { it.refreshToken == next.refreshToken || sameAccount(it.account, next.account) }
        return copy(tv = next, savedTv = others)
    }

    private fun Stored.withMatchingTv(target: AccountInfo): Stored {
        val cur = tv
        if (cur != null && sameAccount(cur.account, target)) return this
        val idx = savedTv.indexOfFirst { sameAccount(it.account, target) }
        if (idx < 0) return this
        val chosen = savedTv[idx]
        val others = buildList {
            if (cur != null) add(cur)
            savedTv.forEachIndexed { i, s -> if (i != idx) add(s) }
        }
        return copy(tv = chosen, savedTv = others)
    }

    private fun load(): Stored = runCatching { store.read()?.let { InnerTube.json.decodeFromString(Stored.serializer(), it) } }.getOrNull() ?: Stored()

    private fun save(s: Stored) {
        stored = s
        // If the Keystore refuses (rare, e.g. during a lock-screen change) the sign-in lasts until the app closes.
        runCatching {
            store.write(if (s.tv == null && s.web == null && s.savedTv.isEmpty()) null else InnerTube.json.encodeToString(Stored.serializer(), s))
        }
        _tv.value = s.tv?.account
        _tvAccounts.value = allTvAccounts(s)
        _web.value = s.web?.account
        _webPageId.value = s.web?.pageId
    }

    /** Switches the active TV sign-in to a saved entry matching [target] if one exists. */
    internal suspend fun selectMatchingTv(target: AccountInfo): Boolean = lock.withLock {
        val next = stored.withMatchingTv(target)
        if (next === stored) return@withLock stored.tv?.account?.let { sameAccount(it, target) } == true
        save(next)
        true
    }

    // ─────────────── TV sign-in (device flow) ───────────────

    suspend fun startTvSignIn(): DeviceCode {
        val deviceId = ByteArray(16).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) }
        val v = oauthPost(
            "https://www.youtube.com/o/oauth2/device/code",
            buildJsonObject {
                put("client_id", CLIENT_ID); put("scope", SCOPE); put("device_id", deviceId); put("device_model", "ytlr::")
            },
        )
        return DeviceCode(
            deviceCode = J.str(v["device_code"]) ?: throw IOException("YouTube sent no sign-in code"),
            userCode = J.str(v["user_code"]) ?: throw IOException("YouTube sent no sign-in code"),
            intervalSec = (J.long(v["interval"]) ?: 5).toInt().coerceIn(1, 60),
            expiresInSec = (J.long(v["expires_in"]) ?: 1800).toInt(),
        )
    }

    /** Asks once whether the code was approved; on approval the sign-in is stored. */
    suspend fun pollTvSignIn(code: DeviceCode): PollResult {
        val v = oauthPost(
            "https://www.youtube.com/o/oauth2/token",
            buildJsonObject {
                put("client_id", CLIENT_ID); put("client_secret", CLIENT_SECRET); put("code", code.deviceCode)
                put("grant_type", "http://oauth.net/grant_type/device/1.0")
            },
        )
        J.str(v["error"])?.let { err ->
            return when (err) {
                "authorization_pending" -> PollResult.Pending
                "slow_down" -> PollResult.SlowDown
                "expired_token" -> throw IOException("The code expired. Try again.")
                "access_denied" -> throw IOException("Sign-in was cancelled.")
                else -> throw IOException("Sign-in failed ($err)")
            }
        }
        val access = J.str(v["access_token"]) ?: throw IOException("Sign-in failed: no access token")
        val refresh = J.str(v["refresh_token"])?.takeIf { it.isNotEmpty() } ?: throw IOException("Sign-in failed: no refresh token")
        val expiresAt = now() + ((J.long(v["expires_in"]) ?: 3600) - 60) * 1000
        val account = runCatching { fetchTvAccount(access) }.getOrDefault(AccountInfo("YouTube account"))
        lock.withLock { save(stored.withActivatedTv(TvSession(access, refresh, expiresAt, account))) }
        syncWebToAccount(account)
        return PollResult.Approved(account)
    }

    /** A valid access token, refreshed when needed; null when signed out or revoked. */
    suspend fun tvAuth(): InnerTubeAuth.Bearer? = lock.withLock {
        val s = stored.tv ?: return@withLock null
        if (s.expiresAt > now() && s.accessToken.isNotEmpty()) return@withLock InnerTubeAuth.Bearer(s.accessToken)
        val (status, v) = runCatching {
            oauthPostStatus(
                "https://www.youtube.com/o/oauth2/token",
                buildJsonObject {
                    put("client_id", CLIENT_ID); put("client_secret", CLIENT_SECRET)
                    put("refresh_token", s.refreshToken); put("grant_type", "refresh_token")
                },
            )
        }.getOrElse { return@withLock null }
        val token = J.str(v["access_token"])
        if (token != null) {
            val exp = now() + ((J.long(v["expires_in"]) ?: 3600) - 60) * 1000
            save(stored.copy(tv = s.copy(accessToken = token, expiresAt = exp)))
            return@withLock InnerTubeAuth.Bearer(token)
        }
        // The grant was revoked from the Google account page.
        if (status == 400 || status == 401) {
            save(stored.copy(tv = stored.savedTv.firstOrNull(), savedTv = stored.savedTv.drop(1)))
        }
        null
    }

    /** Switches the active TV sign-in to another saved brand account/channel, syncing Google Web if linked. */
    suspend fun switchTvAccount(target: AccountInfo): AccountInfo {
        val activated = lock.withLock {
            val all = listOfNotNull(stored.tv) + stored.savedTv
            val chosen = all.firstOrNull { sameAccount(it.account, target) }
                ?: throw IOException("TV sign-in not found for ${target.name}")
            save(stored.withActivatedTv(chosen))
            chosen.account
        }
        syncWebToAccount(activated)
        return activated
    }

    /** Removes and revokes one saved TV sign-in channel. */
    suspend fun removeTvAccount(target: AccountInfo) {
        val removedTokens = lock.withLock {
            val cur = stored.tv
            val all = listOfNotNull(cur) + stored.savedTv
            val removed = all.filter { sameAccount(it.account, target) }
            if (removed.isEmpty()) return@withLock emptyList()
            val remaining = all.filterNot { sameAccount(it.account, target) }
            val nextTv = if (cur != null && !sameAccount(cur.account, target)) cur else remaining.firstOrNull()
            val nextSaved = remaining.filterNot { nextTv != null && it.refreshToken == nextTv.refreshToken && sameAccount(it.account, nextTv.account) }
            save(stored.copy(tv = nextTv, savedTv = nextSaved))
            removed.map { it.refreshToken }
        }
        removedTokens.forEach { revoke(it) }
    }

    suspend fun signOutTv() {
        val tokens = lock.withLock {
            (listOfNotNull(stored.tv) + stored.savedTv).map { it.refreshToken }.also {
                save(stored.copy(tv = null, savedTv = emptyList()))
            }
        }
        tokens.forEach { revoke(it) }
    }

    private suspend fun syncWebToAccount(target: AccountInfo) {
        val w = lock.withLock { stored.web } ?: return
        if (sameAccount(w.account, target)) return
        runCatching {
            val channels = listWebChannels(w.cookies, w.sessionIndex)
            val match = channels.firstOrNull { ch ->
                sameAccount(AccountInfo(ch.name, ch.handle, ch.avatar), target)
            }
            if (match != null && match.pageId != w.pageId) {
                connectWeb(w.cookies, match.pageId, w.sessionIndex, fallback = match)
            }
        }
    }

    private suspend fun fetchTvAccount(token: String): AccountInfo {
        val r = InnerTube.call("account/accounts_list", InnerTube.Client.TV, InnerTubeAuth.Bearer(token)) {
            putJsonObject("accountReadMask") { put("returnOwner", true) }
        }
        val items = J.findAll(r, "accountItem") + J.findAll(r, "accountItemRenderer")
        val item = items.firstOrNull { J.bool(it["isSelected"]) == true } ?: items.firstOrNull() ?: r
        return AccountInfo(
            name = J.optText(item["accountName"]) ?: "YouTube account",
            handle = J.optText(item["channelHandle"]),
            avatar = J.bestThumb(item["accountPhoto"]),
        )
    }

    // ─────────────── browser session (youtube.com cookies) ───────────────

    fun webAuth(): InnerTubeAuth.Cookies? = stored.web?.let { InnerTubeAuth.Cookies(it.cookies, it.pageId, it.sessionIndex) }

    /** Lists the main account and brand accounts reachable with [cookies]. */
    suspend fun listWebChannels(cookies: Map<String, String>, sessionIndex: Int = 0): List<WebChannel> {
        require(hasLogin(cookies)) { "These cookies aren't from a signed-in YouTube session." }
        // Omit pageId so YouTube lists every channel owned by the Google account, not just the active brand.
        val auth = InnerTubeAuth.Cookies(cookies, pageId = null, sessionIndex = sessionIndex.coerceAtLeast(0))
        val r = InnerTube.call("account/accounts_list", InnerTube.Client.WEB, auth) {}
        return parseWebChannels(r)
    }

    /** Lists channels for the currently stored browser session. */
    suspend fun listWebChannels(): List<WebChannel> {
        val session = lock.withLock { stored.web } ?: throw IOException("Not signed in with Google")
        return listWebChannels(session.cookies, session.sessionIndex)
    }

    /** Switches the stored browser session to [channel] (main account when pageId is null). */
    suspend fun switchWebChannel(channel: WebChannel): AccountInfo {
        require(channel.pageId == null || InnerTube.isValidPageId(channel.pageId)) { "Invalid YouTube page ID" }
        val current = lock.withLock { stored.web } ?: throw IOException("Not signed in with Google")
        if (current.pageId == channel.pageId) return current.account
        return connectWeb(current.cookies, channel.pageId, current.sessionIndex, fallback = channel)
    }

    /** Checks a set of youtube.com cookies belongs to a signed-in account, then keeps them. */
    suspend fun connectWeb(
        cookies: Map<String, String>,
        pageId: String?,
        sessionIndex: Int = 0,
        fallback: WebChannel? = null,
    ): AccountInfo {
        require(hasLogin(cookies)) { "These cookies aren't from a signed-in YouTube session." }
        val validId = pageId?.takeIf { InnerTube.isValidPageId(it) }
        val slot = sessionIndex.coerceAtLeast(0)
        val auth = InnerTubeAuth.Cookies(cookies, validId, slot)
        val r = InnerTube.call("account/account_menu", InnerTube.Client.WEB, auth) {}
        val header = J.find(r, "activeAccountHeaderRenderer") ?: throw IOException("YouTube didn't accept the session")
        val account = AccountInfo(
            name = J.optText(header["accountName"]) ?: fallback?.name ?: J.optText(header["channelHandle"]) ?: throw IOException("Not signed in"),
            handle = J.optText(header["channelHandle"]) ?: fallback?.handle,
            avatar = J.bestThumb(header["accountPhoto"]) ?: fallback?.avatar,
        )
        val removedTvTokens = lock.withLock {
            val tokens = (listOfNotNull(stored.tv) + stored.savedTv).map { it.refreshToken }
            save(Stored(tv = null, web = WebSession(cookies, validId, account, slot), savedTv = emptyList()))
            tokens
        }
        removedTvTokens.forEach { revoke(it) }
        return account
    }

    suspend fun disconnectWeb() = lock.withLock { save(stored.copy(web = null)) }

    /** Signs out of the unified account, clearing both Google and any legacy TV sessions. */
    suspend fun signOut() {
        val tokens = lock.withLock {
            (listOfNotNull(stored.tv) + stored.savedTv).map { it.refreshToken }.also {
                save(Stored())
            }
        }
        tokens.forEach { revoke(it) }
    }

    // ─────────────── account actions ───────────────

    /** The best sign-in for reading/writing the account: Google web session first, else TV sign-in. */
    private suspend fun reader(): Pair<InnerTube.Client, InnerTubeAuth>? =
        webAuth()?.let { InnerTube.Client.WEB to it } ?: activeTvAuth()?.let { InnerTube.Client.TV to it }

    /** kind: "like", "dislike" or "removelike". */
    suspend fun rate(videoId: String, kind: String) {
        val (client, auth) = reader() ?: throw IOException("Not signed in")
        InnerTube.call("like/$kind", client, auth) { putJsonObject("target") { put("videoId", videoId) } }
    }

    suspend fun setSubscribed(channelId: String, on: Boolean) {
        val (client, auth) = reader() ?: throw IOException("Not signed in")
        InnerTube.call(if (on) "subscription/subscribe" else "subscription/unsubscribe", client, auth) {
            putJsonArray("channelIds") { add(channelId) }
        }
    }

    /**
     * Posts [text] to a live stream's chat as the signed-in account.
     *
     * [params] is the send token YouTube itself hands a signed-in viewer with the chat (the only
     * one it always accepts); without it the token is built by hand. The browser session is tried
     * first, as youtube.com does, then the TV sign-in, because YouTube answers a sign-in it won't
     * take for chat with "Precondition check failed".
     */
    suspend fun sendLiveChat(channelId: String, videoId: String, text: String, params: String? = null) {
        val built = com.streamtube.app.data.innertube.LiveChat.sendParams(channelId, videoId)
        val attempts = buildList<Triple<InnerTube.Client, InnerTubeAuth, String>> {
            webAuth()?.let { w ->
                if (params != null) add(Triple(InnerTube.Client.WEB, w, params))
                add(Triple(InnerTube.Client.WEB, w, built))
            }
            activeTvAuth()?.let { t -> add(Triple(InnerTube.Client.TV, t, built)) }
        }.distinct()
        if (attempts.isEmpty()) throw IOException("Sign in to chat")
        var last: Exception? = null
        for ((client, auth, p) in attempts) {
            val r = try {
                InnerTube.call("live_chat/send_message", client, auth) {
                    put("params", p)
                    put("clientMessageId", "st" + System.nanoTime().toString(16))
                    putJsonObject("richMessage") { putJsonArray("textSegments") { add(buildJsonObject { put("text", text) }) } }
                }
            } catch (e: InnerTube.ApiException) {
                if (e.status in 400..403) { last = e; continue }
                throw e
            }
            val err = J.find(r, "liveChatRestrictedParticipationRenderer") ?: J.find(r, "errorMessage")
            if (err != null) throw IOException(J.optText(err["message"] ?: err) ?: "YouTube didn't accept the message")
            return
        }
        val msg = last?.message.orEmpty()
        throw IOException(
            when {
                webAuth() == null && (msg.contains("precondition", ignoreCase = true) || (last as? InnerTube.ApiException)?.status == 400) ->
                    "YouTube only takes chat messages from a Google sign-in on this stream. Sign in with Google to chat."
                msg.contains("precondition", ignoreCase = true) || (last as? InnerTube.ApiException)?.status == 400 ->
                    "YouTube didn't let this account chat here. The chat may be for members or subscribers only, or in slow mode."
                (last as? InnerTube.ApiException)?.status in 401..403 -> "Your Google sign-in expired. Sign in again to chat."
                else -> msg.ifEmpty { "YouTube didn't accept the message" }
            }
        )
    }

    /**
     * The account's own home feed (YouTube's recommendations for it): the browser session's,
     * which carries channel avatars, else the TV sign-in's.
     */
    suspend fun homeFeed(continuation: String? = null): ItemPage? {
        val (client, auth) = historyReader() ?: return null
        val r = InnerTube.call("browse", client, auth) { if (continuation != null) put("continuation", continuation) else put("browseId", "FEwhat_to_watch") }
        val page = Items.collect(r)
        return ItemPage(page.items.filter { it is VideoItem && !it.isShort && it.channelName.isNotEmpty() }, page.continuation)
    }

    /** History is read from the browser session when there is one (what youtube.com shows), else the matching TV sign-in. */
    private suspend fun historyReader(): Pair<InnerTube.Client, InnerTubeAuth>? =
        webAuth()?.let { InnerTube.Client.WEB to it } ?: activeTvAuth()?.let { InnerTube.Client.TV to it }

    /** The channels the account follows: Google web `FEchannels` first, else TV `FEsubscriptions`. */
    suspend fun subscribedChannels(): List<ChannelItem> {
        val web = webAuth()
        if (web != null) {
            val out = LinkedHashMap<String, ChannelItem>()
            var cont: String? = null
            for (pageIdx in 0 until 8) {
                val token = cont
                val r = if (pageIdx == 0) {
                    InnerTube.call("browse", InnerTube.Client.WEB, web) { put("browseId", "FEchannels") }
                } else {
                    runCatching {
                        InnerTube.call("browse", InnerTube.Client.WEB, web) { put("continuation", token!!) }
                    }.getOrElse { break }
                }
                if (pageIdx == 0 && J.bool(J.at(r, "/responseContext/mainAppWebResponseContext/loggedOut")) == true) {
                    throw IOException("YouTube refused the Google session. Sign in again.")
                }
                val page = Items.collect(r)
                for (item in page.items) {
                    if (item is ChannelItem) out.putIfAbsent(item.id.ifBlank { item.url }, item)
                }
                cont = page.continuation?.takeIf { it != token }
                if (cont == null) break
            }
            return out.values.toList()
        }
        val auth = activeTvAuth() ?: return emptyList()
        val r = InnerTube.call("browse", InnerTube.Client.TV, auth) { put("browseId", "FEsubscriptions") }
        val out = LinkedHashMap<String, ChannelItem>()
        for (t in J.findAll(r, "tabRenderer")) {
            val ep = J.at(t, "/endpoint/browseEndpoint") ?: J.find(t, "browseEndpoint") ?: continue
            val id = J.str(ep["browseId"])?.takeIf { it.startsWith("UC") } ?: J.str(ep["params"])?.let(::channelIdFromParams) ?: continue
            out.getOrPut(id) { ChannelItem(Items.channelUrl(id), id, J.text(t["title"]), J.bestThumb(t["thumbnail"])) }
        }
        return out.values.toList()
    }

    /** The account's own subscriptions feed (`FEsubscriptions`), carrying durations and upload times. */
    suspend fun subscriptionsFeed(maxPages: Int = 2): List<VideoItem> {
        val (client, auth) = historyReader() ?: return emptyList()
        val out = LinkedHashMap<String, VideoItem>()
        var cont: String? = null
        for (pageIdx in 0 until maxPages) {
            val token = cont
            val r = if (pageIdx == 0) {
                InnerTube.call("browse", client, auth) { put("browseId", "FEsubscriptions") }
            } else {
                runCatching {
                    InnerTube.call("browse", client, auth) { put("continuation", token!!) }
                }.getOrElse { break }
            }
            if (pageIdx == 0 && client == InnerTube.Client.WEB && J.bool(J.at(r, "/responseContext/mainAppWebResponseContext/loggedOut")) == true) {
                throw IOException("YouTube refused the Google session. Sign in again.")
            }
            val page = Items.collect(r)
            for (item in page.items) {
                if (item is VideoItem && item.id.isNotBlank() && (item.channelUrl.isNotBlank() || item.channelName.isNotBlank())) {
                    out.putIfAbsent(item.id, item)
                }
            }
            cont = page.continuation?.takeIf { it != token }
            if (cont == null || out.size >= 200) break
        }
        return out.values.toList()
    }

    /** Reads a YouTube playlist for the signed-in account (e.g. `VLWL` Watch later, `VLLL` Liked videos). */
    suspend fun playlistVideos(browseId: String, limit: Int = 200): List<VideoItem> {
        val (client, auth) = historyReader() ?: return emptyList()
        val out = LinkedHashMap<String, VideoItem>()
        var cont: String? = null
        for (pageIdx in 0 until 3) {
            val token = cont
            val r = if (pageIdx == 0) {
                InnerTube.call("browse", client, auth) { put("browseId", browseId) }
            } else {
                runCatching {
                    InnerTube.call("browse", client, auth) { put("continuation", token!!) }
                }.getOrElse { break }
            }
            if (pageIdx == 0 && client == InnerTube.Client.WEB && J.bool(J.at(r, "/responseContext/mainAppWebResponseContext/loggedOut")) == true) {
                throw IOException("YouTube refused the Google session. Sign in again.")
            }
            val page = Items.collect(r)
            for (item in page.items) {
                if (item is VideoItem && item.id.isNotBlank()) out.putIfAbsent(item.id, item)
            }
            cont = page.continuation?.takeIf { it != token }
            if (cont == null || out.size >= limit) break
        }
        return out.values.take(limit)
    }

    suspend fun watchLater(limit: Int = 200): List<VideoItem> = playlistVideos("VLWL", limit)
    suspend fun likedVideos(limit: Int = 200): List<VideoItem> = playlistVideos("VLLL", limit)

    /** The account's YouTube watch history, most recent first. */
    suspend fun watchHistory(limit: Int = 200): List<VideoItem> {
        val (client, auth) = historyReader() ?: return emptyList()
        val out = LinkedHashMap<String, VideoItem>()
        var cont: String? = null
        for (pageIdx in 0 until 6) {
            val token = cont
            val r = if (pageIdx == 0) {
                InnerTube.call("browse", client, auth) { put("browseId", "FEhistory") }
            } else {
                runCatching {
                    InnerTube.call("browse", client, auth) { put("continuation", token!!) }
                }.getOrElse { break }
            }
            if (pageIdx == 0 && client == InnerTube.Client.WEB && J.bool(J.at(r, "/responseContext/mainAppWebResponseContext/loggedOut")) == true) {
                throw IOException("YouTube refused the Google session. Sign in again.")
            }
            val page = Items.collect(r)
            for (item in page.items) if (item is VideoItem && item.id.isNotBlank()) out.putIfAbsent(item.id, item)
            cont = page.continuation?.takeIf { it != token }
            if (cont == null || out.size >= limit) break
        }
        return out.values.take(limit)
    }

    /**
     * The account's recent searches (made on the phone, TV or web), most recent first. YouTube
     * offers them as the suggestions for an empty query when the request is signed in.
     */
    suspend fun searchHistory(): List<String> = withContext(Dispatchers.IO) {
        val web = webAuth()
        val tv = if (web == null) activeTvAuth() else null
        if (web == null && tv == null) return@withContext emptyList()
        val hl = java.net.URLEncoder.encode(InnerTube.language, "UTF-8")
        val gl = java.net.URLEncoder.encode(InnerTube.region, "UTF-8")
        val req = Request.Builder()
            .url("https://suggestqueries-clients6.youtube.com/complete/search?client=${if (web != null) "youtube" else "youtube-lr"}&ds=yt&xhr=t&q=&hl=$hl&gl=$gl")
            .apply {
                if (web != null) {
                    header("Cookie", web.cookies.entries.joinToString("; ") { "${it.key}=${it.value}" })
                    InnerTube.sapisidHash(web.cookies)?.let { header("Authorization", it) }
                    header("Origin", InnerTube.ORIGIN)
                    header("X-Origin", InnerTube.ORIGIN)
                    header("Referer", "${InnerTube.ORIGIN}/")
                    header("X-Goog-AuthUser", web.sessionIndex.coerceAtLeast(0).toString())
                    web.pageId?.takeIf { InnerTube.isValidPageId(it) }?.let { header("X-Goog-PageId", it) }
                    header("User-Agent", Http.BROWSER_UA)
                } else if (tv != null) {
                    header("Authorization", "Bearer ${tv.token}").header("User-Agent", InnerTube.TV_UA)
                }
            }
            .build()
        val text = Http.client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) throw IOException("YouTube answered HTTP ${r.code}")
            r.body.string()
        }
        parseSuggestions(text)
    }

    // ─────────────── plumbing ───────────────

    private suspend fun oauthPost(url: String, body: JsonObject): JsonObject = oauthPostStatus(url, body).second

    private suspend fun oauthPostStatus(url: String, body: JsonObject): Pair<Int, JsonObject> = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url)
            .post(body.toString().toRequestBody("application/json".toMediaType()))
            .header("User-Agent", InnerTube.TV_UA)
            .build()
        Http.client.newCall(req).execute().use { r ->
            r.code to (InnerTube.parse(r.body.string()) as? JsonObject ?: throw IOException("Unexpected answer from Google"))
        }
    }

    /** Ends the grant at Google too, so the token is useless even if it was copied. */
    private suspend fun revoke(token: String) = withContext(Dispatchers.IO) {
        runCatching {
            val req = Request.Builder().url("https://oauth2.googleapis.com/revoke")
                .post(FormBody.Builder().add("token", token).build()).build()
            Http.client.newCall(req).execute().close()
        }
    }

    private fun now() = System.currentTimeMillis()

    companion object {
        // The public OAuth client of YouTube's TV app (the one SmartTube and the desktop app use).
        private const val CLIENT_ID = "861556708454-d6dlm3lh05idd8npek18k6be8ba3oc68.apps.googleusercontent.com"
        private const val CLIENT_SECRET = "SboVhoG9s0rNafixCSGGKXAT"
        private const val SCOPE = "http://gdata.youtube.com https://www.googleapis.com/auth/youtube-paid-content"

        fun hasLogin(c: Map<String, String>) =
            (c.containsKey("SAPISID") || c.containsKey("__Secure-3PAPISID")) && (c.containsKey("SID") || c.containsKey("__Secure-3PSID"))

        /** Matches two [AccountInfo] entries representing the same channel/brand account. */
        internal fun sameAccount(a: AccountInfo, b: AccountInfo): Boolean {
            val h1 = a.handle?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            val h2 = b.handle?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
            if (h1 != null && h2 != null) return h1 == h2
            val n1 = a.name.trim().lowercase()
            val n2 = b.name.trim().lowercase()
            return n1.isNotEmpty() && n1 == n2
        }

        /** Parses YouTube's `account/accounts_list` response into selectable channels for the active Google login. */
        internal fun parseWebChannels(r: JsonObject): List<WebChannel> {
            data class ListedChannel(val login: String?, val channel: WebChannel)

            val items = J.findAll(r, "accountItem") + J.findAll(r, "accountItemRenderer")
            val listed = items.mapNotNull { item ->
                if (J.bool(item["isDisabled"]) == true) return@mapNotNull null
                val tokens = J.arr(J.at(item, "/serviceEndpoint/selectActiveIdentityEndpoint/supportedTokens"))
                if (tokens.isEmpty()) return@mapNotNull null
                val name = J.optText(item["accountName"]) ?: return@mapNotNull null
                val rawPageId = tokens.firstNotNullOfOrNull { J.s(it, "/pageIdToken/pageId") }?.trim()
                if (rawPageId != null && !InnerTube.isValidPageId(rawPageId)) return@mapNotNull null
                val login = tokens.firstNotNullOfOrNull { J.s(it, "/datasyncIdToken/datasyncIdToken") }
                    ?.let { d ->
                        val parts = d.split("||")
                        parts.getOrNull(1)?.takeIf { it.isNotEmpty() } ?: parts.getOrNull(0)?.takeIf { it.isNotEmpty() }
                    }
                val hasChannel = J.bool(item["hasChannel"])
                    ?: tokens.firstNotNullOfOrNull { J.bool(J.at(it, "/accountStateToken/hasChannel")) }
                    ?: true
                val byline = J.optText(item["accountByline"])
                val handle = J.optText(item["channelHandle"]) ?: byline?.takeIf { it.startsWith("@") }
                val avatar = J.bestThumb(item["accountPhoto"])
                val isSelected = J.bool(item["isSelected"]) == true
                ListedChannel(
                    login = login,
                    channel = WebChannel(
                        name = name,
                        handle = handle,
                        avatar = avatar,
                        pageId = rawPageId,
                        byline = byline,
                        hasChannel = hasChannel,
                        isSelected = isSelected,
                    ),
                )
            }

            val seenPageIds = HashSet<String>()
            val ownCandidates = listed.filter { it.channel.pageId == null }
            if (ownCandidates.isNotEmpty()) {
                val own = ownCandidates.firstOrNull { it.channel.isSelected } ?: ownCandidates.first()
                val singleAccount = ownCandidates.size == 1
                val out = ArrayList<WebChannel>()
                out += own.channel
                for (entry in listed) {
                    val pageId = entry.channel.pageId ?: continue
                    val belongs = when {
                        own.login != null && entry.login != null -> entry.login == own.login
                        else -> singleAccount
                    }
                    if (belongs && seenPageIds.add(pageId)) out += entry.channel
                }
                return out.sortedByDescending { it.hasChannel }
            }

            if (listed.isEmpty()) return emptyList()
            val selectedLogin = listed.firstOrNull { it.channel.isSelected }?.login
            val distinctLogins = listed.mapNotNull { it.login }.distinct()
            val targetLogin = selectedLogin
                ?: distinctLogins.singleOrNull()
                ?: if (distinctLogins.isEmpty()) null else return emptyList()
            return listed
                .filter { entry ->
                    val pageId = entry.channel.pageId ?: return@filter false
                    (targetLogin == null || entry.login == null || entry.login == targetLogin) && seenPageIds.add(pageId)
                }
                .map { it.channel }
                .sortedByDescending { it.hasChannel }
        }

        /** The queries of a suggestqueries answer: `["", [["query", 0, …], …], …]`, possibly behind a JSONP wrapper. */
        internal fun parseSuggestions(text: String): List<String> {
            val start = text.indexOf('[')
            val end = text.lastIndexOf(']')
            if (start < 0 || end <= start) return emptyList()
            val root = runCatching { InnerTube.parse(text.substring(start, end + 1)) }.getOrNull() as? kotlinx.serialization.json.JsonArray ?: return emptyList()
            val list = root.getOrNull(1) as? kotlinx.serialization.json.JsonArray ?: return emptyList()
            val out = LinkedHashSet<String>()
            for (e in list) {
                val q = when (e) {
                    is kotlinx.serialization.json.JsonArray -> (e.getOrNull(0) as? kotlinx.serialization.json.JsonPrimitive)?.takeIf { it.isString }?.content
                    is kotlinx.serialization.json.JsonPrimitive -> e.takeIf { it.isString }?.content
                    else -> null
                }?.trim()
                if (!q.isNullOrEmpty()) out += q
            }
            return out.toList()
        }

        /** Pulls a "UC…" channel id out of base64 protobuf browse params. */
        internal fun channelIdFromParams(params: String): String? {
            val p = params.replace("%3D", "=").replace("%3d", "=").trimEnd('=')
            val bytes = runCatching { android.util.Base64.decode(p, android.util.Base64.URL_SAFE or android.util.Base64.NO_PADDING) }
                .recoverCatching { android.util.Base64.decode(p, android.util.Base64.NO_PADDING) }.getOrNull() ?: return null
            val s = String(bytes, Charsets.ISO_8859_1)
            val i = s.indexOf("UC").takeIf { it >= 0 } ?: return null
            val id = s.substring(i).take(24)
            return id.takeIf { it.length == 24 && it.all { c -> c.isLetterOrDigit() || c == '_' || c == '-' } }
        }
    }
}
