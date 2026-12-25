/*
 * Copyright (C) 2026 ozyern and contributors
 * Licensed under the GNU GPL v3. See LICENSE and NOTICE.
 */

package com.ozyern.exhale.desktop.ui.pages

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.ozyern.exhale.desktop.integrations.DesktopSpotify
import com.ozyern.exhale.desktop.integrations.DesktopSpotifyTrack
import com.ozyern.exhale.desktop.player.DesktopPlayer
import com.ozyern.exhale.desktop.player.PlayerState
import com.ozyern.exhale.desktop.ui.home.ChromeInsets
import com.ozyern.exhale.innertube.models.Album
import com.ozyern.exhale.innertube.models.Artist
import com.ozyern.exhale.innertube.models.SongItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

private const val SPOTIFY_PENDING_PREFIX = "spotify-pending:"
private const val SPOTIFY_MISSING_PREFIX = "spotify-missing:"
private const val MATCH_PARALLELISM = 4

private fun DesktopSpotifyTrack.toPendingSong(): SongItem = SongItem(
    id = "$SPOTIFY_PENDING_PREFIX$id",
    title = title,
    artists = listOf(Artist(name = artist, id = null)),
    album = album?.let { Album(name = it, id = "") },
    duration = durationMs.takeIf { it > 0 }?.div(1000),
    thumbnail = imageUrl.orEmpty(),
)

/**
 * Displays a Spotify playlist (or Liked Songs) from Sonara Connect & Sync, streams its tracks
 * in as pages arrive, and resolves each track to its playable YouTube Music / JioSaavn match.
 */
@Composable
fun SpotifyPlaylistScreen(
    playlistId: String,
    title: String?,
    thumbnail: String?,
    sharedKey: String?,
    player: DesktopPlayer,
    state: PlayerState,
    insets: ChromeInsets,
    onBack: () -> Unit,
) {
    var attempt by remember { mutableIntStateOf(0) }
    var coverUrl by remember(playlistId) { mutableStateOf(thumbnail) }
    var songs by remember(playlistId) { mutableStateOf<List<SongItem>>(emptyList()) }
    var loading by remember(playlistId) { mutableStateOf(true) }
    var failed by remember(playlistId) { mutableStateOf(false) }

    LaunchedEffect(playlistId, attempt) {
        loading = true
        failed = false
        launch(Dispatchers.IO) {
            DesktopSpotify.fetchCover(playlistId)?.let { coverUrl = it }
        }
        try {
            val rawTracks = DesktopSpotify.loadTracks(playlistId) { soFar ->
                withContext(Dispatchers.Main) {
                    songs = soFar.map { it.toPendingSong() }
                    loading = false
                }
            }
            loading = false
            val gate = Semaphore(MATCH_PARALLELISM)
            rawTracks.forEachIndexed { index, track ->
                launch(Dispatchers.IO) {
                    gate.withPermit {
                        val matched = runCatching { DesktopSpotify.matchTrack(track) }.getOrNull()
                        val resolvedRow = matched?.copy(
                            thumbnail = matched.thumbnail.ifBlank { track.imageUrl.orEmpty() },
                        ) ?: track.toPendingSong().copy(id = "$SPOTIFY_MISSING_PREFIX${track.id}")
                        withContext(Dispatchers.Main) {
                            if (index < songs.size) {
                                songs = songs.toMutableList().also { it[index] = resolvedRow }
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            loading = false
            failed = true
        }
    }

    val playable = remember(songs) {
        songs.filterNot { it.id.startsWith(SPOTIFY_PENDING_PREFIX) || it.id.startsWith(SPOTIFY_MISSING_PREFIX) }
    }
    val header = CollectionHeader(
        kind = "Spotify Playlist",
        title = title.orEmpty().ifBlank { if (playlistId == DesktopSpotify.LIKED_ID) "Liked Songs" else "Spotify Playlist" },
        artwork = coverUrl,
        artists = listOf(Artist("Spotify", null)),
        facts = listOfNotNull(
            songs.takeIf { it.isNotEmpty() }?.let { if (it.size == 1) "1 song" else "${it.size} songs" },
            playable.takeIf { songs.isNotEmpty() && it.size < songs.size }?.let { "${it.size} matched" },
        ),
        description = null,
    )
    CollectionPage(
        pageKey = "spotify:$playlistId",
        header = header,
        sharedKey = sharedKey,
        songs = songs,
        loading = loading,
        failed = failed,
        onRetry = { attempt++ },
        showArtwork = true,
        player = player,
        state = state,
        insets = insets,
        onBack = onBack,
        onPlay = { shuffled ->
            val list = playable.ifEmpty { return@CollectionPage }
            player.play(if (shuffled) list.shuffled() else list, 0)
        },
    )
}
