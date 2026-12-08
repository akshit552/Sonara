/*
 * Exhale Project Original (2026)
 * ozyern (github.com/ozyern)
 * Licensed Under GPL-3.0 | see git history for contributors
 */

package com.ozyern.exhale.desktop.data

import coil3.PlatformContext
import coil3.SingletonImageLoader
import java.awt.Desktop
import java.awt.FileDialog
import java.awt.Frame
import java.io.File
import java.net.URI

object AppInfo {
    /** The same version as the Android app (versionName in app/build.gradle.kts), written by the build. */
    val VERSION: String by lazy { buildInfo.getProperty("version")?.takeIf { it.isNotBlank() } ?: "1.0.601" }
    const val TAGLINE = "Sound, refined."

    /** The short commit this build was made from, written into the jar by the build (writeBuildInfo). */
    val commit: String by lazy { buildInfo.getProperty("commit")?.takeIf { it.isNotBlank() } ?: "—" }

    private val buildInfo: java.util.Properties by lazy {
        java.util.Properties().apply {
            runCatching { AppInfo::class.java.getResourceAsStream("/exhale-build.properties")?.use { load(it) } }
        }
    }
}

/** How the app closes itself — set by Main. */
object AppLifecycle {
    @Volatile var exit: (() -> Unit)? = null
}

/** Caches on disk, for the Storage settings. */
object AppStorage {
    val imageCacheDir: File get() = File(DesktopPrefs.dataDir, "image-cache")
    val browserDir: File get() = File(DesktopPrefs.dataDir, "jcef")

    fun sizeOf(dir: File): Long = if (!dir.exists()) 0L else dir.walkBottomUp().filter { it.isFile }.sumOf { it.length() }

    fun format(bytes: Long): String = when {
        bytes >= 1L shl 30 -> String.format("%.1f GB", bytes / (1L shl 30).toDouble())
        bytes >= 1L shl 20 -> String.format("%.0f MB", bytes / (1L shl 20).toDouble())
        bytes >= 1L shl 10 -> String.format("%.0f KB", bytes / (1L shl 10).toDouble())
        else -> "$bytes B"
    }

    fun clearImageCache() {
        runCatching {
            val loader = SingletonImageLoader.get(PlatformContext.INSTANCE)
            loader.memoryCache?.clear()
            loader.diskCache?.clear()
        }
    }

    fun deleteBrowserData(): Boolean = browserDir.deleteRecursively()
}

/** Talking to Windows: opening links and picking files. */
object SystemShell {
    fun open(url: String) {
        runCatching { Desktop.getDesktop().browse(URI(url)) }
    }

    /** Swing's chooser, because AWT's FileDialog can't pick a folder on Windows. */
    fun chooseFolder(title: String): File? {
        val chooser = javax.swing.JFileChooser().apply {
            dialogTitle = title
            fileSelectionMode = javax.swing.JFileChooser.DIRECTORIES_ONLY
            isMultiSelectionEnabled = false
        }
        return if (chooser.showOpenDialog(null) == javax.swing.JFileChooser.APPROVE_OPTION) chooser.selectedFile else null
    }

    fun chooseFile(title: String, save: Boolean, suggestedName: String = ""): File? {
        val dialog = FileDialog(null as Frame?, title, if (save) FileDialog.SAVE else FileDialog.LOAD)
        if (suggestedName.isNotEmpty()) dialog.file = suggestedName
        dialog.isVisible = true
        return dialog.files.firstOrNull()
    }
}
