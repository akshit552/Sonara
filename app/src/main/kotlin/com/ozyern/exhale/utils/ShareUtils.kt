package com.ozyern.exhale.utils

/**
 * Links people share from Sonara. Uses standard YouTube Music URLs so every link opens and plays
 * everywhere (and opens directly in Sonara when installed), without Exhale branding.
 */
object ShareUtils {
    const val DOMAIN = "music.youtube.com"
    const val BASE_URL = "https://$DOMAIN"

    fun songUrl(songId: String): String = "$BASE_URL/watch?v=$songId"

    fun playlistUrl(playlistId: String): String = "$BASE_URL/playlist?list=$playlistId"

    fun albumUrl(playlistId: String): String = "$BASE_URL/playlist?list=$playlistId"

    fun artistUrl(artistId: String): String = "$BASE_URL/channel/$artistId"
}
