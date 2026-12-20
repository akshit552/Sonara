/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.desktop.data

/**
 * Links people share from Sonara for Windows/PC, matching the Android app (utils/ShareUtils):
 * standard YouTube Music URLs so every link plays everywhere and opens directly in Sonara when
 * installed, without Exhale branding.
 */
object ShareLinks {
    const val DOMAIN = "music.youtube.com"
    private const val BASE_URL = "https://$DOMAIN"

    fun song(songId: String): String = "$BASE_URL/watch?v=$songId"

    fun playlist(playlistId: String): String = "$BASE_URL/playlist?list=$playlistId"

    /** An album is shared by its playlist, as YouTube Music shares it. */
    fun album(playlistId: String): String = playlist(playlistId)

    fun artist(artistId: String): String = "$BASE_URL/channel/$artistId"

    /** Keeps YouTube Music share links intact without rewriting them to Exhale's domain. */
    fun fromYouTubeMusic(link: String): String = link
}
