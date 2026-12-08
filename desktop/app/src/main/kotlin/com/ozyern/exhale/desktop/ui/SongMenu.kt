/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.desktop.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.ozyern.exhale.desktop.data.AccountSession
import com.ozyern.exhale.desktop.data.AppSettings
import com.ozyern.exhale.desktop.data.DesktopPrefs
import com.ozyern.exhale.desktop.data.Pin
import com.ozyern.exhale.desktop.player.DesktopPlayer
import com.ozyern.exhale.desktop.player.SongDownloader
import com.ozyern.exhale.innertube.YouTube
import com.ozyern.exhale.innertube.models.Artist
import com.ozyern.exhale.innertube.models.PlaylistItem
import com.ozyern.exhale.innertube.models.SongItem
import com.ozyern.exhale.innertube.utils.completed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.awt.Toolkit
import java.awt.datatransfer.StringSelection

/**
 * Right-click / options context menu for songs and music videos:
 * Like, Dislike, Add to playlist | Download, Start radio, Play next, Add to queue | Sleep timer, Share.
 */
@Composable
fun SongActionsMenu(
    song: SongItem,
    player: DesktopPlayer,
    expanded: Boolean,
    onDismiss: () -> Unit,
    offset: DpOffset = DpOffset.Zero,
) {
    val scope = rememberCoroutineScope()
    var submenu by remember(song.id, expanded) { mutableStateOf<String?>(null) }
    var newPlaylistName by remember(song.id, expanded) { mutableStateOf("") }
    var isCreatingPlaylist by remember(song.id, expanded) { mutableStateOf(false) }

    LaunchedEffect(expanded) {
        if (!expanded) {
            submenu = null
            isCreatingPlaylist = false
            newPlaylistName = ""
        }
    }

    val favorites by DesktopPrefs.favorites.collectAsState()
    val dislikes by DesktopPrefs.dislikes.collectAsState()
    val downloaded by DesktopPrefs.downloaded.collectAsState()
    val downloading by SongDownloader.downloadingIds.collectAsState()
    val userPlaylists by DesktopPrefs.playlists.collectAsState()
    val sleepAt by player.sleepTimerEndsAt.collectAsState()
    val sleepAtEndOfSong by player.sleepAtEndOfSong.collectAsState()

    val isLiked = favorites.any { it.id == song.id }
    val isDisliked = song.id in dislikes
    val isDownloaded = song.id in downloaded
    val isDownloading = song.id in downloading
    val sleepTimerActive = sleepAt != null || sleepAtEndOfSong

    MacMenu(expanded = expanded, onDismiss = onDismiss, offset = offset) {
        when (submenu) {
            "playlist" -> {
                MacMenuRow(NavIcons.Back, "Back") {
                    submenu = null
                    isCreatingPlaylist = false
                }
                MenuDivider()
                if (isCreatingPlaylist) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        BasicTextField(
                            value = newPlaylistName,
                            onValueChange = { newPlaylistName = it },
                            singleLine = true,
                            textStyle = TextStyle(color = Color.White, fontSize = 13.sp),
                            cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                            modifier = Modifier
                                .weight(1f)
                                .typingField()
                                .background(Color.White.copy(alpha = 0.12f), RoundedCornerShape(6.dp))
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            "Save",
                            color = MaterialTheme.colorScheme.primary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold,
                            modifier = Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    val name = newPlaylistName.trim()
                                    if (name.isNotEmpty()) {
                                        val pl = DesktopPrefs.createPlaylist(name)
                                        DesktopPrefs.addSongToPlaylist(pl.id, song)
                                        AppToast.show("Added to ${pl.name}")
                                        if (AccountSession.isSignedIn) {
                                            scope.launch(Dispatchers.IO) {
                                                YouTube.createPlaylist(pl.name).onSuccess { id ->
                                                    YouTube.addToPlaylist(id, song.id)
                                                }
                                            }
                                        }
                                        onDismiss()
                                    }
                                }
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                        )
                    }
                } else {
                    MacMenuRow(OptionsIcons.PlaylistAdd, "+ New Playlist") {
                        isCreatingPlaylist = true
                    }
                }

                userPlaylists.forEach { pl ->
                    MacMenuRow(NavIcons.Library, pl.name) {
                        DesktopPrefs.addSongToPlaylist(pl.id, song)
                        AppToast.show("Added to ${pl.name}")
                        if (AccountSession.isSignedIn && !pl.id.startsWith("local:")) {
                            scope.launch(Dispatchers.IO) {
                                YouTube.addToPlaylist(pl.id, song.id)
                            }
                        }
                        onDismiss()
                    }
                }

                if (AccountSession.isSignedIn) {
                    val remotePlaylists by produceState<List<PlaylistItem>?>(null, song.id) {
                        value = withContext(Dispatchers.IO) {
                            YouTube.library("FEmusic_liked_playlists").completed().getOrNull()?.items.orEmpty()
                                .filterIsInstance<PlaylistItem>()
                                .filter { it.isEditable && it.id.isNotBlank() }
                        }
                    }
                    remotePlaylists?.forEach { pl ->
                        MacMenuRow(NavIcons.Library, pl.title) {
                            scope.launch(Dispatchers.IO) {
                                YouTube.addToPlaylist(pl.id, song.id)
                            }
                            AppToast.show("Added to ${pl.title}")
                            onDismiss()
                        }
                    }
                }
            }

            "timer" -> {
                MacMenuRow(NavIcons.Back, "Back") {
                    submenu = null
                }
                MenuDivider()
                listOf(15, 30, 45, 60).forEach { minutes ->
                    MacMenuRow(OptionsIcons.Moon, "$minutes minutes") {
                        player.setSleepTimer(minutes)
                        AppToast.show("Sleep timer set for $minutes minutes")
                        onDismiss()
                    }
                }
                MacMenuRow(OptionsIcons.Moon, "End of track") {
                    player.setSleepTimer(0)
                    AppToast.show("Playback will stop at end of track")
                    onDismiss()
                }
                if (sleepTimerActive) {
                    MenuDivider()
                    MacMenuRow(NavIcons.Delete, "Turn off timer") {
                        player.setSleepTimer(null)
                        AppToast.show("Sleep timer turned off")
                        onDismiss()
                    }
                }
            }

            else -> {
                MacMenuRow(
                    icon = if (isLiked) OptionsIcons.HeartFill else OptionsIcons.Heart,
                    label = if (isLiked) "Liked" else "Like",
                    iconTint = if (isLiked) Color(0xFFFF453A) else null,
                ) {
                    val nextLiked = !isLiked
                    DesktopPrefs.toggleFavorite(song)
                    AppToast.show(if (nextLiked) "Added to Liked Songs" else "Removed from Liked Songs")
                    if (AccountSession.isSignedIn) {
                        scope.launch(Dispatchers.IO) { YouTube.likeVideo(song.id, nextLiked) }
                    }
                    onDismiss()
                }
                MacMenuRow(
                    icon = OptionsIcons.Dislike,
                    label = if (isDisliked) "Disliked" else "Dislike",
                    iconTint = if (isDisliked) MaterialTheme.colorScheme.primary else null,
                ) {
                    val nextDisliked = !isDisliked
                    DesktopPrefs.toggleDislike(song)
                    AppToast.show(if (nextDisliked) "Disliked \"${song.title}\"" else "Removed dislike")
                    if (AccountSession.isSignedIn) {
                        scope.launch(Dispatchers.IO) { YouTube.dislikeVideo(song.id, nextDisliked) }
                    }
                    onDismiss()
                }
                MacMenuRow(OptionsIcons.PlaylistAdd, "Add to playlist") {
                    submenu = "playlist"
                }

                MenuDivider()

                val downloadLabel = when {
                    isDownloading -> "Downloading…"
                    isDownloaded -> "Downloaded"
                    else -> "Download"
                }
                MacMenuRow(OptionsIcons.Download, downloadLabel) {
                    SongDownloader.download(song)
                    onDismiss()
                }
                MacMenuRow(OptionsIcons.RadioBox, "Start radio") {
                    player.startRadio(song)
                    AppToast.show("Started radio for \"${song.title}\"")
                    onDismiss()
                }
                MacMenuRow(OptionsIcons.PlayNextClean, "Play next") {
                    player.playNext(song)
                    AppToast.show("\"${song.title}\" will play next")
                    onDismiss()
                }
                MacMenuRow(OptionsIcons.Add, "Add to queue") {
                    player.addToQueue(song)
                    AppToast.show("Added \"${song.title}\" to queue")
                    onDismiss()
                }

                MenuDivider()

                MacMenuRow(
                    icon = OptionsIcons.Moon,
                    label = if (sleepTimerActive) "Sleep timer (On)" else "Sleep timer",
                ) {
                    submenu = "timer"
                }
                MacMenuRow(OptionsIcons.ShareNodes, "Share") {
                    copyToClipboard("https://music.youtube.com/watch?v=${song.id}")
                    AppToast.show("Link copied to clipboard")
                    onDismiss()
                }
            }
        }
    }
}

private fun copyToClipboard(text: String) {
    runCatching { Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null) }
}

/**
 * Dark rounded context panel matching Sonara/Nova's desktop menu.
 */
@Composable
internal fun MacMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    offset: DpOffset = DpOffset.Zero,
    content: @Composable ColumnScope.() -> Unit,
) {
    DropdownMenu(
        expanded = expanded,
        onDismissRequest = onDismiss,
        offset = offset,
        shape = RoundedCornerShape(14.dp),
        containerColor = Color(0xF51E1E20),
        border = BorderStroke(0.5.dp, Color.White.copy(alpha = 0.14f)),
        shadowElevation = 22.dp,
        modifier = Modifier.widthIn(min = 232.dp, max = 280.dp).padding(horizontal = 4.dp),
        content = content,
    )
}

/** A hairline between groups of a menu, inset from its edges. */
@Composable
internal fun MenuDivider() {
    Box(
        Modifier
            .padding(horizontal = 6.dp, vertical = 4.dp)
            .fillMaxWidth()
            .height(0.5.dp)
            .background(Color.White.copy(alpha = 0.12f)),
    )
}

/** One row of a [MacMenu]: crisp white/muted symbol + 13 sp label, soft highlight under the pointer. */
@Composable
internal fun MacMenuRow(
    icon: ImageVector,
    label: String,
    iconTint: Color? = null,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val white = Color.White
    Row(
        Modifier
            .fillMaxWidth()
            .height(34.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(if (hovered) Color.White.copy(alpha = 0.10f) else Color.Transparent)
            .hoverable(interaction)
            .clickable(interactionSource = interaction, indication = null, onClick = onClick)
            .padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            icon,
            contentDescription = null,
            tint = iconTint ?: white.copy(alpha = if (hovered) 1f else 0.88f),
            modifier = Modifier.size(17.dp),
        )
        Spacer(Modifier.width(12.dp))
        Text(
            label,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.Normal,
            color = white.copy(alpha = if (hovered) 1f else 0.94f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The ⋯ on an album or playlist page: Play next / Shuffle / Share across the top,
 * plus Add to queue, Start Automix, Pin, and its artist.
 */
@Composable
fun CollectionActionsMenu(
    songs: List<SongItem>,
    pin: Pin?,
    artist: Artist?,
    link: String?,
    player: DesktopPlayer,
    expanded: Boolean,
    onDismiss: () -> Unit,
) {
    val nav = LocalNavigator.current
    val canPlay = songs.isNotEmpty()
    OptionsMenu(expanded = expanded, onDismiss = onDismiss) {
        if (pin != null) {
            OptionsHeader(
                image = pin.thumbnail,
                title = pin.title,
                subtitle = listOfNotNull(pin.subtitle, if (canPlay) (if (songs.size == 1) "1 song" else "${songs.size} songs") else null).joinToString(" • "),
                roundImage = pin.kind == Pin.Kind.Artist,
            )
        }
        OptionsQuickActions(
            listOf(
                OptionsAction(OptionsIcons.PlayNext, "Play next", enabled = canPlay) {
                    player.playNext(songs)
                    onDismiss()
                },
                OptionsAction(OptionsIcons.Shuffle, "Shuffle", enabled = canPlay) {
                    player.play(songs.shuffled(), 0)
                    onDismiss()
                },
                OptionsAction(OptionsIcons.Share, "Share", enabled = link != null) {
                    link?.let {
                        copyToClipboard(it)
                        AppToast.show("Link copied to clipboard")
                    }
                    onDismiss()
                },
            ),
        )
        OptionsGroup(
            listOfNotNull(
                if (canPlay) {
                    OptionsItem(NavIcons.Mix, "Start Automix", "DJ-style beat-matched queue playback") {
                        AppSettings.update { it.copy(automix = true, autoplay = true) }
                        player.play(songs.shuffled(), 0)
                        AppToast.show("Automix started")
                        onDismiss()
                    }
                } else {
                    null
                },
                if (canPlay) {
                    OptionsItem(OptionsIcons.Queue, "Add to queue", "Add to the bottom of your queue") {
                        player.addToQueue(songs)
                        onDismiss()
                    }
                } else {
                    null
                },
                pin?.let {
                    val pinned = remember(it.id, expanded) { DesktopPrefs.isPinned(it.id) }
                    OptionsItem(OptionsIcons.Pin, if (pinned) "Unpin" else "Pin", "Keep it at the top of your Library") {
                        DesktopPrefs.togglePin(it)
                        onDismiss()
                    }
                },
            ),
        )
        val artistId = artist?.id
        if (nav != null && artist != null && artistId != null) {
            OptionsGroup(
                listOf(
                    OptionsItem(OptionsIcons.Artist, "View artist", artist.name) {
                        nav.openArtist(artistId, artist.name, null)
                        onDismiss()
                    },
                ),
            )
        }
    }
}
