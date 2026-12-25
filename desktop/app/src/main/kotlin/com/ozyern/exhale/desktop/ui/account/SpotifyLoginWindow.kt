/*
 * Copyright (C) 2026 ozyern and contributors
 * Licensed under the GNU GPL v3. See LICENSE and NOTICE.
 */

package com.ozyern.exhale.desktop.ui.account

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Window
import androidx.compose.ui.window.WindowPosition
import androidx.compose.ui.window.rememberWindowState
import com.ozyern.exhale.desktop.appIcon
import com.ozyern.exhale.desktop.data.AppSettings
import com.ozyern.exhale.desktop.data.BrowserSignIn
import com.ozyern.exhale.desktop.data.SignInBrowserApp
import com.ozyern.exhale.desktop.integrations.DesktopSpotify
import com.ozyern.exhale.desktop.ui.ExhaleTheme
import com.ozyern.exhale.desktop.ui.ThemeSeed
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private sealed interface SpotifySignInStatus {
    data object Opening : SpotifySignInStatus
    data class Waiting(val browser: SignInBrowserApp) : SpotifySignInStatus
    data object Finishing : SpotifySignInStatus
    data class Failed(val message: String) : SpotifySignInStatus
}

private val SpotifyGreen = Color(0xFF1DB954)

/**
 * Log in to Spotify in the listener's own Chromium browser, capturing the web-player session for
 * Sonara Connect & Sync so Spotify playlists and Liked Songs can be browsed and played inside Sonara.
 */
@Composable
fun SpotifyLoginWindow(onClose: () -> Unit) {
    var status by remember { mutableStateOf<SpotifySignInStatus>(SpotifySignInStatus.Opening) }
    var attempt by remember { mutableIntStateOf(0) }
    val latestClose by rememberUpdatedState(onClose)

    LaunchedEffect(attempt) {
        status = SpotifySignInStatus.Opening
        val browser = withContext(Dispatchers.IO) { BrowserSignIn.findBrowser() }
        if (browser == null) {
            status = SpotifySignInStatus.Failed(
                "Logging in needs Chrome, Microsoft Edge, Brave or Vivaldi, and none was found on this PC. " +
                    "Edge comes with Windows — reinstalling it fixes this.",
            )
            return@LaunchedEffect
        }
        status = SpotifySignInStatus.Waiting(browser)
        BrowserSignIn.spotifySignIn(browser, onCaptured = { status = SpotifySignInStatus.Finishing })
            .onSuccess { session ->
                DesktopSpotify.completeSignIn(session)
                latestClose()
            }
            .onFailure { status = SpotifySignInStatus.Failed(it.message ?: "Spotify sign-in didn't finish.") }
    }

    Window(
        onCloseRequest = onClose,
        title = "Log in to Spotify",
        icon = appIcon,
        resizable = false,
        state = rememberWindowState(width = 460.dp, height = 520.dp, position = WindowPosition(Alignment.Center)),
    ) {
        ExhaleTheme(AppSettings.current, ThemeSeed.artwork.value) {
            val scheme = MaterialTheme.colorScheme
            Surface(Modifier.fillMaxSize(), color = scheme.background) {
                Column(
                    Modifier.fillMaxSize().padding(horizontal = 34.dp, vertical = 30.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(Modifier.size(104.dp), contentAlignment = Alignment.Center) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .background(Brush.radialGradient(listOf(SpotifyGreen.copy(alpha = 0.34f), Color.Transparent))),
                        )
                    }
                    Spacer(Modifier.height(18.dp))
                    Text(
                        when (status) {
                            is SpotifySignInStatus.Opening -> "Opening your browser…"
                            is SpotifySignInStatus.Waiting -> "Log in to Spotify"
                            is SpotifySignInStatus.Finishing -> "Loading your playlists…"
                            is SpotifySignInStatus.Failed -> "That didn't work"
                        },
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(10.dp))
                    Text(
                        when (val shown = status) {
                            is SpotifySignInStatus.Opening -> "Finding the browser to log in with."
                            is SpotifySignInStatus.Waiting ->
                                "${shown.browser.name} is open on Spotify's login page. Sign in there and this window " +
                                    "will load your Spotify playlists and close on its own."
                            is SpotifySignInStatus.Finishing -> "Reading your Spotify session and syncing playlists."
                            is SpotifySignInStatus.Failed -> shown.message
                        },
                        style = MaterialTheme.typography.bodyMedium,
                        color = scheme.onSurfaceVariant,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(22.dp))
                    if (status is SpotifySignInStatus.Failed) {
                        Button(onClick = { attempt++ }) { Text("Try again") }
                        Spacer(Modifier.height(6.dp))
                        TextButton(onClick = onClose) { Text("Not now") }
                    } else {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        Spacer(Modifier.height(14.dp))
                        TextButton(onClick = onClose) { Text("Cancel") }
                    }
                }
            }
        }
    }
}
