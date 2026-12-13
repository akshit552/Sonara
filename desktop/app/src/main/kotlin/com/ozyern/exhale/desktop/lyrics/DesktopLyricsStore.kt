/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.desktop.lyrics

import androidx.compose.runtime.mutableStateMapOf
import com.ozyern.exhale.desktop.data.DesktopPrefs
import java.io.File

/**
 * Local persistence for user-edited lyrics (`%APPDATA%\Sonara\custom-lyrics\<songId>.txt`)
 * and per-song romanization overrides, plus session reload counters so the player refreshes
 * immediately after editing, picking a provider, or refetching.
 */
object DesktopLyricsStore {
    private val dir: File get() = File(DesktopPrefs.dataDir, "custom-lyrics")
    private val revisions = mutableStateMapOf<String, Int>()
    private val romanizeOverrides = mutableStateMapOf<String, Boolean>()

    fun revisionFor(songId: String): Int = revisions[songId] ?: 0

    fun bumpRevision(songId: String) {
        revisions[songId] = (revisions[songId] ?: 0) + 1
    }

    private fun safeFile(songId: String): File {
        val clean = songId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return File(dir, "$clean.txt")
    }

    fun customLyrics(songId: String): String? = runCatching {
        val file = safeFile(songId)
        if (file.exists()) file.readText() else null
    }.getOrNull()

    fun saveCustomLyrics(songId: String, raw: String) {
        runCatching {
            dir.mkdirs()
            safeFile(songId).writeText(raw)
        }
        LyricsRepository.invalidate(songId)
        bumpRevision(songId)
    }

    fun clearCustomLyrics(songId: String) {
        runCatching { safeFile(songId).delete() }
        LyricsRepository.invalidate(songId)
        bumpRevision(songId)
    }

    fun isRomanizeEnabled(songId: String, globalDefault: Boolean): Boolean =
        romanizeOverrides[songId] ?: globalDefault

    fun setRomanizeOverride(songId: String, enabled: Boolean) {
        romanizeOverrides[songId] = enabled
    }
}
