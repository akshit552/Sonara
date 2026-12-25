/*
 * Copyright (C) 2026 ozyern and contributors
 * Licensed under the GNU GPL v3. See LICENSE and NOTICE.
 */

package com.ozyern.exhale.desktop.integrations

import com.ozyern.exhale.desktop.data.AppSettings
import com.ozyern.exhale.desktop.data.BrowserSignIn
import com.ozyern.exhale.desktop.data.CapturedSpotifySession
import com.ozyern.exhale.desktop.data.Settings
import com.ozyern.exhale.desktop.player.JioSaavn
import com.ozyern.exhale.desktop.player.SaavnStreams
import com.ozyern.exhale.desktop.player.TrackMatch
import com.ozyern.exhale.innertube.YouTube
import com.ozyern.exhale.innertube.models.Album
import com.ozyern.exhale.innertube.models.Artist
import com.ozyern.exhale.innertube.models.SongItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class DesktopSpotifyPlaylist(
    val id: String,
    val name: String,
    val owner: String?,
    val imageUrl: String?,
    val trackCount: Int? = null,
)

data class DesktopSpotifyTrack(
    val id: String,
    val title: String,
    val artist: String,
    val album: String?,
    val durationMs: Int,
    val imageUrl: String?,
)

/**
 * Spotify account & playlist sync for Sonara Connect & Sync on Windows.
 *
 * Uses the user's own Spotify web-player session (`sp_dc` + `/api/token` bearer) captured by
 * [BrowserSignIn.spotifySignIn] or [BrowserSignIn.spotifyTokenFromCookie], fetches library playlists
 * and Liked Songs through Spotify's Pathfinder GraphQL endpoint, and resolves tracks to playable
 * YouTube Music / JioSaavn matches in Sonara PC.
 */
object DesktopSpotify {
    const val LIKED_ID = "liked"
    const val LIKED_COVER = "https://misc.scdn.co/liked-songs/liked-songs-640.png"

    private const val GQL_URL = "https://api-partner.spotify.com/pathfinder/v2/query"
    private const val CLIENT_TOKEN_URL = "https://clienttoken.spotify.com/v1/clienttoken"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/140.0.0.0 Safari/537.36"

    private val defaultHashes = ConcurrentHashMap(
        mapOf(
            "profileAttributes" to "08ffb4730af3746e04a8301396f20875dbbce10c75243803091a9274eacc8ac0",
            "libraryV3" to "973e511ca44261fda7eebac8b653155e7caee3675abb4fb110cc1b8c78b091c3",
            "fetchPlaylist" to "346811f856fb0b7e4f6c59f8ebea78dd081c6e2fb01b77c954b26259d5fc6763",
            "fetchLibraryTracks" to "087278b20b743578a6262c2b0b4bcd20d879c503cc359a2285baf083ef944240",
        ),
    )

    private val http by lazy {
        OkHttpClient.Builder()
            .proxy(YouTube.proxy)
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(25, TimeUnit.SECONDS)
            .build()
    }

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()
    private val authMutex = Mutex()
    private val hashMutex = Mutex()
    @Volatile private var hashesRefreshedAt = 0L

    @Volatile private var cachedClientToken: String? = null
    @Volatile private var clientTokenExpiresAt = 0L
    @Volatile private var cachedWebVersion: String? = null
    @Volatile private var cachedDeviceId: String? = null

    private val _playlists = MutableStateFlow<List<DesktopSpotifyPlaylist>>(emptyList())
    val playlists: StateFlow<List<DesktopSpotifyPlaylist>> = _playlists.asStateFlow()

    private val _likedCount = MutableStateFlow(0)
    val likedCount: StateFlow<Int> = _likedCount.asStateFlow()

    private val _loading = MutableStateFlow(false)
    val loading: StateFlow<Boolean> = _loading.asStateFlow()

    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error.asStateFlow()

    fun isConnected(settings: Settings = AppSettings.current): Boolean =
        !settings.spotifySpDc.isNullOrBlank() || !settings.spotifyAccessToken.isNullOrBlank()

    suspend fun completeSignIn(captured: CapturedSpotifySession) {
        AppSettings.update {
            it.copy(
                spotifySpDc = captured.spDc,
                spotifySpKey = captured.spKey,
                spotifyAccessToken = captured.accessToken ?: it.spotifyAccessToken,
                spotifyClientId = captured.clientId ?: it.spotifyClientId,
                spotifyExpiresAt = if (captured.accessToken != null) captured.expiresAt else it.spotifyExpiresAt,
            )
        }
        loadLibrary(force = true)
    }

    fun signOut() {
        cachedClientToken = null
        clientTokenExpiresAt = 0L
        _playlists.value = emptyList()
        _likedCount.value = 0
        _error.value = null
        AppSettings.update {
            it.copy(
                spotifySpDc = null,
                spotifySpKey = null,
                spotifyAccessToken = null,
                spotifyClientId = null,
                spotifyExpiresAt = 0L,
                spotifyAccountName = null,
                spotifyAccountAvatar = null,
            )
        }
    }

    suspend fun loadLibrary(force: Boolean = false) {
        val settings = AppSettings.current
        if (!isConnected(settings)) return
        if (!force && _playlists.value.isNotEmpty()) return
        if (_loading.value && !force) return
        _loading.value = true
        _error.value = null
        try {
            withContext(Dispatchers.IO) {
                val (bearer, clientId) = ensureTokens()
                val clientToken = fetchClientToken(clientId)
                runCatching {
                    val me = gql("profileAttributes", JSONObject(), bearer, clientToken)
                    val profile = me.optJSONObject("data")?.optJSONObject("me")?.optJSONObject("profile")
                    val name = profile?.optString("name")?.takeIf { it.isNotBlank() }
                    val avatar = profile?.optJSONObject("avatar")?.optJSONArray("sources")
                        ?.optJSONObject(0)?.optString("url")?.takeIf { it.isNotBlank() }
                    if (name != null || avatar != null) {
                        AppSettings.update {
                            it.copy(
                                spotifyAccountName = name ?: it.spotifyAccountName,
                                spotifyAccountAvatar = avatar ?: it.spotifyAccountAvatar,
                            )
                        }
                    }
                }

                val collected = mutableListOf<DesktopSpotifyPlaylist>()
                var offset = 0
                while (true) {
                    val variables = JSONObject()
                        .put("filters", JSONArray().put("Playlists"))
                        .put("order", JSONObject.NULL)
                        .put("textFilter", "")
                        .put("features", JSONArray().put("LIKED_SONGS").put("YOUR_EPISODES_V2").put("PRERELEASES").put("EVENTS"))
                        .put("limit", 50)
                        .put("offset", offset)
                        .put("flatten", true)
                        .put("expandedFolders", JSONArray())
                        .put("folderUri", JSONObject.NULL)
                        .put("includeFoldersWhenFlattening", false)
                    val root = gql("libraryV3", variables, bearer, clientToken)
                    val (items, total, rawCount) = parseLibraryPlaylists(root)
                    collected += items
                    offset += rawCount
                    if (rawCount == 0 || offset >= total) break
                }

                val likedTotal = runCatching {
                    val vars = JSONObject().put("offset", 0).put("limit", 1)
                    val root = gql("fetchLibraryTracks", vars, bearer, clientToken)
                    root.optJSONObject("data")?.optJSONObject("me")?.optJSONObject("library")
                        ?.optJSONObject("tracks")?.optInt("totalCount", 0) ?: 0
                }.getOrDefault(0)

                _likedCount.value = likedTotal
                _playlists.value = listOf(
                    DesktopSpotifyPlaylist(
                        id = LIKED_ID,
                        name = "Liked Songs",
                        owner = "Spotify",
                        imageUrl = LIKED_COVER,
                        trackCount = likedTotal.takeIf { it > 0 },
                    ),
                ) + collected.distinctBy { it.id }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            _error.value = e.message ?: "Couldn't load Spotify playlists."
        } finally {
            _loading.value = false
        }
    }

    suspend fun loadTracks(
        playlistId: String,
        onPage: suspend (List<DesktopSpotifyTrack>) -> Unit = {},
    ): List<DesktopSpotifyTrack> = withContext(Dispatchers.IO) {
        val (bearer, clientId) = ensureTokens()
        val clientToken = fetchClientToken(clientId)
        val collected = mutableListOf<DesktopSpotifyTrack>()
        var offset = 0
        while (true) {
            val (items, total, rawCount) = if (playlistId == LIKED_ID) {
                val vars = JSONObject().put("offset", offset).put("limit", 100)
                parseLikedTracks(gql("fetchLibraryTracks", vars, bearer, clientToken))
            } else {
                val vars = JSONObject()
                    .put("uri", "spotify:playlist:$playlistId")
                    .put("offset", offset)
                    .put("limit", 100)
                    .put("enableWatchFeedEntrypoint", false)
                parsePlaylistTracks(gql("fetchPlaylist", vars, bearer, clientToken))
            }
            collected += items
            offset += rawCount
            onPage(collected.toList())
            if (rawCount == 0 || offset >= total) break
        }
        collected
    }

    suspend fun fetchCover(playlistId: String): String? = withContext(Dispatchers.IO) {
        if (playlistId == LIKED_ID) return@withContext LIKED_COVER
        runCatching {
            val (bearer, clientId) = ensureTokens()
            val clientToken = fetchClientToken(clientId)
            val vars = JSONObject()
                .put("uri", "spotify:playlist:$playlistId")
                .put("offset", 0)
                .put("limit", 1)
                .put("enableWatchFeedEntrypoint", false)
            val root = gql("fetchPlaylist", vars, bearer, clientToken)
            largestImageUrl(root.optJSONObject("data")?.optJSONObject("playlistV2")?.optJSONObject("images"))
        }.getOrNull()
    }

    /** Resolves a Spotify track onto a playable YouTube Music (or JioSaavn) [SongItem]. */
    suspend fun matchTrack(track: DesktopSpotifyTrack): SongItem? = withContext(Dispatchers.IO) {
        val query = listOf(track.title, track.artist).filter { it.isNotBlank() }.joinToString(" ")
        if (query.isBlank()) return@withContext null

        val ytCandidates = YouTube.search(query, YouTube.SearchFilter.FILTER_SONG, anonymous = true)
            .getOrNull()?.items?.filterIsInstance<SongItem>().orEmpty()
        pickBestSongMatch(track, ytCandidates)?.let { return@withContext it }

        if (AppSettings.current.saavnStreaming) {
            val saavn = runCatching { JioSaavn.searchSongs(query) }.getOrDefault(emptyList())
                .map(SaavnStreams::songFor)
            pickBestSongMatch(track, saavn)?.let { return@withContext it }
        }
        ytCandidates.firstOrNull()
    }

    private fun pickBestSongMatch(track: DesktopSpotifyTrack, candidates: List<SongItem>): SongItem? {
        if (candidates.isEmpty()) return null
        val wantTitle = TrackMatch.normalize(track.title)
        val wantArtist = TrackMatch.normalize(track.artist)
        val wantDuration = track.durationMs / 1000
        return candidates.maxByOrNull { song ->
            var score = 0
            val title = TrackMatch.normalize(song.title)
            val artists = song.artists.joinToString(" ") { TrackMatch.normalize(it.name) }
            if (title == wantTitle) score += 100
            else if (wantTitle.isNotBlank() && (title in wantTitle || wantTitle in title)) score += 60
            if (wantArtist.isNotBlank() && (wantArtist in artists || artists.split(' ').any { it.length > 2 && it in wantArtist })) {
                score += 60
            }
            val dur = song.duration
            if (dur != null && wantDuration > 0) {
                val diff = abs(dur - wantDuration)
                score += when {
                    diff <= 3 -> 40
                    diff <= 10 -> 20
                    diff > 30 -> -40
                    else -> 0
                }
            }
            score
        }
    }

    private suspend fun ensureTokens(forceRefresh: Boolean = false): Pair<String, String?> = authMutex.withLock {
        val current = AppSettings.current
        val now = System.currentTimeMillis()
        val cached = current.spotifyAccessToken
        if (!forceRefresh && !cached.isNullOrBlank() && current.spotifyExpiresAt > now + 30_000L) {
            return@withLock cached to current.spotifyClientId
        }
        val spDc = current.spotifySpDc?.takeIf { it.isNotBlank() }
            ?: throw IllegalStateException("Connect your Spotify account to view playlists.")
        val browser = BrowserSignIn.findBrowser()
            ?: throw IllegalStateException("No Chromium browser found to refresh your Spotify session.")
        val refreshed = BrowserSignIn.spotifyTokenFromCookie(browser, spDc, current.spotifySpKey).getOrThrow()
        val token = refreshed.accessToken ?: throw IllegalStateException("Spotify session expired. Please log in again.")
        AppSettings.update {
            it.copy(
                spotifyAccessToken = token,
                spotifyClientId = refreshed.clientId ?: it.spotifyClientId,
                spotifyExpiresAt = refreshed.expiresAt,
            )
        }
        token to (refreshed.clientId ?: current.spotifyClientId)
    }

    private suspend fun gql(
        operationName: String,
        variables: JSONObject,
        bearer: String,
        clientToken: String?,
    ): JSONObject {
        val hash = defaultHashes[operationName] ?: error("Unknown Spotify operation: $operationName")
        val response = executeGql(operationName, hash, variables, bearer, clientToken)
        val errors = response.optJSONArray("errors")
        val firstMessage = errors?.optJSONObject(0)?.optString("message").orEmpty()
        if (firstMessage.contains("PersistedQueryNotFound", ignoreCase = true)) {
            refreshHashesFromWebPlayer()
            val updatedHash = defaultHashes[operationName] ?: hash
            return executeGql(operationName, updatedHash, variables, bearer, clientToken)
        }
        if (firstMessage.isNotBlank()) throw IllegalStateException("Spotify: $firstMessage")
        return response
    }

    private suspend fun executeGql(
        operationName: String,
        sha256Hash: String,
        variables: JSONObject,
        bearer: String,
        clientToken: String?,
    ): JSONObject {
        val body = JSONObject()
            .put("variables", variables)
            .put("operationName", operationName)
            .put(
                "extensions",
                JSONObject().put(
                    "persistedQuery",
                    JSONObject().put("version", 1).put("sha256Hash", sha256Hash),
                ),
            )

        fun buildRequest(token: String, cToken: String?): Request {
            val builder = Request.Builder()
                .url(GQL_URL)
                .post(body.toString().toRequestBody(jsonMedia))
                .header("Authorization", "Bearer $token")
                .header("Accept", "application/json")
                .header("app-platform", "WebPlayer")
                .header("Origin", "https://open.spotify.com")
                .header("Referer", "https://open.spotify.com/")
                .header("User-Agent", USER_AGENT)
            if (!cToken.isNullOrBlank()) {
                builder.header("Client-Token", cToken)
                cachedWebVersion?.let { builder.header("spotify-app-version", it) }
            }
            return builder.build()
        }

        val payload = http.newCall(buildRequest(bearer, clientToken)).execute().use { resp ->
            if (resp.code == 401) {
                val (freshToken, clientId) = kotlinx.coroutines.runBlocking { ensureTokens(forceRefresh = true) }
                val freshClientToken = fetchClientToken(clientId)
                return@use http.newCall(buildRequest(freshToken, freshClientToken)).execute().use { retry ->
                    val text = retry.body.string()
                    if (!retry.isSuccessful) throw IllegalStateException("Spotify $operationName failed (${retry.code})")
                    text
                }
            }
            val text = resp.body.string()
            if (!resp.isSuccessful) throw IllegalStateException("Spotify $operationName failed (${resp.code})")
            text
        }
        return JSONObject(payload)
    }

    private suspend fun refreshHashesFromWebPlayer() = hashMutex.withLock {
        if (System.currentTimeMillis() - hashesRefreshedAt < 60_000L) return@withLock
        runCatching {
            val page = http.newCall(
                Request.Builder().url("https://open.spotify.com/").header("User-Agent", USER_AGENT).build(),
            ).execute().use { it.body.string() }
            val bundle = Regex("""https://open\.spotifycdn\.com/cdn/build/web-player/web-player\.[a-f0-9]+\.js""")
                .find(page)?.value ?: return@withLock
            val script = http.newCall(
                Request.Builder().url(bundle).header("User-Agent", USER_AGENT).build(),
            ).execute().use { it.body.string() }
            defaultHashes.keys.forEach { op ->
                Regex("""["']${Regex.escape(op)}["']\s*,\s*["']query["']\s*,\s*["']([a-f0-9]{64})["']""")
                    .find(script)?.groupValues?.get(1)?.let { defaultHashes[op] = it }
            }
            hashesRefreshedAt = System.currentTimeMillis()
        }
    }

    private fun fetchClientToken(clientId: String?): String? {
        val cid = clientId?.takeIf { it.isNotBlank() } ?: return null
        val now = System.currentTimeMillis()
        cachedClientToken?.takeIf { now < clientTokenExpiresAt - 30_000L }?.let { return it }
        val (version, deviceId) = ensureWebSessionMetadata() ?: return null
        val payload = JSONObject().put(
            "client_data",
            JSONObject()
                .put("client_version", version)
                .put("client_id", cid)
                .put(
                    "js_sdk_data",
                    JSONObject()
                        .put("device_brand", "unknown")
                        .put("device_model", "unknown")
                        .put("os", "windows")
                        .put("os_version", System.getProperty("os.version").orEmpty())
                        .put("device_id", deviceId)
                        .put("device_type", "computer"),
                ),
        )
        val body = runCatching {
            http.newCall(
                Request.Builder()
                    .url(CLIENT_TOKEN_URL)
                    .post(payload.toString().toRequestBody(jsonMedia))
                    .header("Accept", "application/json")
                    .header("User-Agent", USER_AGENT)
                    .build(),
            ).execute().use { resp -> if (resp.isSuccessful) resp.body.string() else null }
        }.getOrNull() ?: return null
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return null
        if (root.optString("response_type") != "RESPONSE_GRANTED_TOKEN_RESPONSE") return null
        val granted = root.optJSONObject("granted_token") ?: return null
        val token = granted.optString("token").takeIf { it.isNotBlank() } ?: return null
        val ttl = granted.optLong("expires_after_seconds", 3600L)
        cachedClientToken = token
        clientTokenExpiresAt = now + ttl * 1000L
        return token
    }

    private fun ensureWebSessionMetadata(): Pair<String, String>? {
        val ver = cachedWebVersion
        val dev = cachedDeviceId
        if (ver != null && dev != null) return ver to dev
        val resp = runCatching {
            http.newCall(
                Request.Builder().url("https://open.spotify.com/").header("User-Agent", USER_AGENT).build(),
            ).execute().use { r ->
                val html = r.body.string()
                val spT = r.headers("Set-Cookie").firstNotNullOfOrNull { h ->
                    Regex("""sp_t=([^;]+)""").find(h)?.groupValues?.get(1)
                }
                html to spT
            }
        }.getOrNull() ?: return null
        val configB64 = Regex("""<script id="appServerConfig" type="text/plain">([^<]+)</script>""")
            .find(resp.first)?.groupValues?.get(1) ?: return null
        val clientVersion = runCatching {
            val decoded = String(Base64.getDecoder().decode(configB64), Charsets.UTF_8)
            JSONObject(decoded).optString("clientVersion").takeIf { it.isNotBlank() }
        }.getOrNull() ?: return null
        val deviceId = resp.second ?: UUID.randomUUID().toString()
        cachedWebVersion = clientVersion
        cachedDeviceId = deviceId
        return clientVersion to deviceId
    }

    private fun parseLibraryPlaylists(root: JSONObject): Triple<List<DesktopSpotifyPlaylist>, Int, Int> {
        val library = root.optJSONObject("data")?.optJSONObject("me")?.optJSONObject("libraryV3")
            ?: throw IllegalStateException("Spotify library response was empty")
        val rawItems = library.optJSONArray("items") ?: JSONArray()
        val items = mutableListOf<DesktopSpotifyPlaylist>()
        for (i in 0 until rawItems.length()) {
            val wrapper = rawItems.optJSONObject(i)?.optJSONObject("item") ?: continue
            if (!wrapper.optString("__typename").contains("Playlist", ignoreCase = true)) continue
            val data = wrapper.optJSONObject("data") ?: continue
            if (data.optString("__typename") != "Playlist") continue
            val uri = wrapper.optString("_uri").takeIf { it.isNotBlank() } ?: continue
            val name = data.optString("name").takeIf { it.isNotBlank() } ?: continue
            val owner = data.optJSONObject("ownerV2")?.optJSONObject("data")?.optString("name")?.takeIf { it.isNotBlank() }
            items += DesktopSpotifyPlaylist(
                id = uri.substringAfterLast(":"),
                name = name,
                owner = owner,
                imageUrl = firstImageUrl(data.optJSONObject("images")),
            )
        }
        return Triple(items, library.optInt("totalCount", rawItems.length()), rawItems.length())
    }

    private fun parsePlaylistTracks(root: JSONObject): Triple<List<DesktopSpotifyTrack>, Int, Int> {
        val content = root.optJSONObject("data")?.optJSONObject("playlistV2")?.optJSONObject("content")
            ?: throw IllegalStateException("Spotify playlist response was empty")
        val rawItems = content.optJSONArray("items") ?: JSONArray()
        val tracks = mutableListOf<DesktopSpotifyTrack>()
        for (i in 0 until rawItems.length()) {
            val itemObj = rawItems.optJSONObject(i) ?: continue
            val data = itemObj.optJSONObject("itemV2")?.optJSONObject("data") ?: continue
            parseTrackObject(data)?.let(tracks::add)
        }
        return Triple(tracks, content.optInt("totalCount", rawItems.length()), rawItems.length())
    }

    private fun parseLikedTracks(root: JSONObject): Triple<List<DesktopSpotifyTrack>, Int, Int> {
        val tracksObj = root.optJSONObject("data")?.optJSONObject("me")?.optJSONObject("library")?.optJSONObject("tracks")
            ?: throw IllegalStateException("Spotify Liked Songs response was empty")
        val rawItems = tracksObj.optJSONArray("items") ?: JSONArray()
        val tracks = mutableListOf<DesktopSpotifyTrack>()
        for (i in 0 until rawItems.length()) {
            val itemObj = rawItems.optJSONObject(i) ?: continue
            val data = itemObj.optJSONObject("track")?.optJSONObject("data") ?: continue
            val uri = itemObj.optJSONObject("track")?.optString("_uri")
            parseTrackObject(data, uri)?.let(tracks::add)
        }
        return Triple(tracks, tracksObj.optInt("totalCount", rawItems.length()), rawItems.length())
    }

    private fun parseTrackObject(data: JSONObject, uriOverride: String? = null): DesktopSpotifyTrack? {
        val name = data.optString("name").takeIf { it.isNotBlank() } ?: return null
        val uri = uriOverride?.takeIf { it.isNotBlank() }
            ?: data.optString("uri").takeIf { it.isNotBlank() }
            ?: data.optString("_uri").takeIf { it.isNotBlank() }
            ?: return null
        val artistItems = data.optJSONObject("artists")?.optJSONArray("items") ?: JSONArray()
        val artists = (0 until artistItems.length()).mapNotNull { idx ->
            artistItems.optJSONObject(idx)?.optJSONObject("profile")?.optString("name")?.takeIf { it.isNotBlank() }
        }.joinToString(", ")
        val albumData = data.optJSONObject("albumOfTrack")
        val album = albumData?.optString("name")?.takeIf { it.isNotBlank() }
        val durationMs = data.optJSONObject("duration")?.optInt("totalMilliseconds", 0)
            ?.takeIf { it > 0 }
            ?: data.optInt("durationMs", 0).takeIf { it > 0 }
            ?: 0
        val imageUrl = largestImageUrlFromSources(albumData?.optJSONObject("coverArt")?.optJSONArray("sources"))
        return DesktopSpotifyTrack(
            id = uri.substringAfterLast(":"),
            title = name,
            artist = artists,
            album = album,
            durationMs = durationMs,
            imageUrl = imageUrl,
        )
    }

    private fun firstImageUrl(imagesObj: JSONObject?): String? {
        val items = imagesObj?.optJSONArray("items") ?: return null
        for (i in 0 until items.length()) {
            val sources = items.optJSONObject(i)?.optJSONArray("sources") ?: continue
            val url = sources.optJSONObject(0)?.optString("url")?.takeIf { it.isNotBlank() }
            if (url != null) return url
        }
        return null
    }

    private fun largestImageUrl(imagesObj: JSONObject?): String? {
        val items = imagesObj?.optJSONArray("items") ?: return null
        var bestUrl: String? = null
        var bestSize = -1
        for (i in 0 until items.length()) {
            val sources = items.optJSONObject(i)?.optJSONArray("sources") ?: continue
            for (j in 0 until sources.length()) {
                val src = sources.optJSONObject(j) ?: continue
                val url = src.optString("url").takeIf { it.isNotBlank() } ?: continue
                val size = src.optInt("width", 0)
                if (size >= bestSize) {
                    bestSize = size
                    bestUrl = url
                }
            }
        }
        return bestUrl
    }

    private fun largestImageUrlFromSources(sources: JSONArray?): String? {
        if (sources == null) return null
        var bestUrl: String? = null
        var bestSize = -1
        for (i in 0 until sources.length()) {
            val src = sources.optJSONObject(i) ?: continue
            val url = src.optString("url").takeIf { it.isNotBlank() } ?: continue
            val size = src.optInt("width", 0)
            if (size >= bestSize) {
                bestSize = size
                bestUrl = url
            }
        }
        return bestUrl
    }
}
