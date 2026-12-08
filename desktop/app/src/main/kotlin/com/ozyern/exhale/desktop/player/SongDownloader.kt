/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.desktop.player

import com.ozyern.exhale.desktop.data.DesktopPrefs
import com.ozyern.exhale.desktop.ui.AppToast
import com.ozyern.exhale.innertube.models.SongItem
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

object SongDownloader {
    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    private val _downloadingIds = MutableStateFlow<Set<String>>(emptySet())
    val downloadingIds: StateFlow<Set<String>> = _downloadingIds.asStateFlow()

    fun isDownloading(id: String): Boolean = id in _downloadingIds.value
    fun isDownloaded(id: String): Boolean = DesktopPrefs.isDownloaded(id)

    fun download(song: SongItem) {
        if (isDownloading(song.id)) {
            AppToast.show("Already downloading \"${song.title}\"")
            return
        }

        _downloadingIds.value = _downloadingIds.value + song.id
        AppToast.show("Downloading \"${song.title}\"...")

        scope.launch {
            try {
                val resolvedResult = StreamResolver.resolve(song.id)
                val resolved = resolvedResult.getOrThrow()

                val ext = when {
                    "mp4" in resolved.mimeType || "m4a" in resolved.mimeType -> ".m4a"
                    "opus" in resolved.mimeType || "webm" in resolved.mimeType -> ".opus"
                    "flac" in resolved.mimeType -> ".flac"
                    else -> ".m4a"
                }

                val musicDir = File(System.getProperty("user.home"), "Music/Sonara").apply { mkdirs() }
                val artist = song.artists.joinToString(", ") { it.name }.ifBlank { "Unknown Artist" }
                val rawName = "$artist - ${song.title}"
                val safeName = rawName.replace(Regex("""[\\/:*?"<>|]"""), "_").take(180) + ext
                val destFile = File(musicDir, safeName)
                val tempFile = File(musicDir, "$safeName.part")

                val reqBuilder = Request.Builder()
                    .url(resolved.url)
                    .header("User-Agent", resolved.headers.userAgent)

                resolved.headers.origin?.let { reqBuilder.header("Origin", it) }
                resolved.headers.referer?.let { reqBuilder.header("Referer", it) }

                client.newCall(reqBuilder.build()).execute().use { response ->
                    if (!response.isSuccessful) error("HTTP ${response.code}")
                    val body = response.body ?: error("Empty response body")
                    tempFile.outputStream().use { out ->
                        body.byteStream().copyTo(out)
                    }
                }

                if (tempFile.exists() && tempFile.length() > 0) {
                    if (destFile.exists()) destFile.delete()
                    tempFile.renameTo(destFile)
                    DesktopPrefs.markDownloaded(song.id)
                    withContext(Dispatchers.Main) {
                        AppToast.show("Downloaded \"${song.title}\" to Music/Sonara")
                    }
                } else {
                    error("Downloaded file is empty")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    AppToast.show("Download failed: ${e.message ?: "Unknown error"}")
                }
            } finally {
                _downloadingIds.value = _downloadingIds.value - song.id
            }
        }
    }
}
