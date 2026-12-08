package com.ozyern.exhale.desktop.automix

import com.ozyern.exhale.desktop.player.ResolvedStream
import com.ozyern.exhale.innertube.YouTube
import com.ozyern.exhale.innertube.models.SongItem
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal object DesktopPlatform {
    val isWindows: Boolean = System.getProperty("os.name").contains("Windows", ignoreCase = true)
    val isLinux: Boolean = System.getProperty("os.name").contains("Linux", ignoreCase = true)
}

internal object DesktopPlaybackDiagnostics {
    @Volatile
    var enabled: Boolean = false
    val cacheHit = AtomicLong(0L)
    val cacheMiss = AtomicLong(0L)
    val underruns = AtomicLong(0L)
}

internal object DesktopHttp {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .proxy(YouTube.proxy)
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(20, TimeUnit.SECONDS)
            .build()
    }
}

/** What a buffer of decoded audio looks like on its way to the speakers. */
internal data class DesktopPcmFormat(
    val sampleRate: Int,
    val channels: Int,
    val bytesPerSample: Int,
    val isFloat: Boolean = false,
) {
    val frameBytes: Int get() = channels * bytesPerSample
    val byteRate: Int get() = sampleRate * frameBytes
}

internal data class DesktopStreamFormat(
    val codec: String? = null,
    val kbps: Int? = null,
    val sampleRateHz: Int? = null,
    val bitDepth: Int? = null,
    val channels: Int? = null,
) {
    private val codecName: String?
        get() = codec?.substringAfterLast('/')?.substringBefore(';')?.trim()?.lowercase()

    val isLossless: Boolean
        get() = codecName != null && (
            codecName in LOSSLESS_CODECS ||
                codecName.orEmpty().startsWith("pcm_") ||
                codecName == "raw"
            )

    val isDolbyAtmos: Boolean
        get() = codecName == "eac3" || codecName == "eac3-joc" || codecName == "ec-3"

    val summary: String
        get() = listOfNotNull(
            codecName?.uppercase(),
            kbps?.let { "$it kbps" },
            sampleRateHz?.let { "${it / 1000.0} kHz" },
        ).joinToString(" · ")

    private companion object {
        val LOSSLESS_CODECS = setOf("flac", "alac", "wav", "aiff", "pcm", "mlp", "truehd")
    }
}

internal data class DesktopStream(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
    val format: DesktopStreamFormat = DesktopStreamFormat(),
    val sourceId: String? = null,
    val windowedReads: Boolean = false,
    val transport: String? = null,
    val analysisVideoId: String? = null,
    val loudnessDb: Double? = null,
    val sourceLabel: String? = null,
    val lossless: Boolean = false,
    val sampleRate: Int? = null,
    val bitDepth: Int? = null,
    val description: String = "",
) {
    val isLocalFile: Boolean
        get() = !url.startsWith("http://", ignoreCase = true) && !url.startsWith("https://", ignoreCase = true)

    fun rangeCacheIdentity(trackId: String): String =
        if (analysisVideoId == trackId || sourceId == "youtube") trackId
        else "$trackId:${sourceId ?: "direct"}"
}

internal fun ResolvedStream.toDesktopStream(videoId: String): DesktopStream {
    val headerMap = buildMap {
        if (headers.userAgent.isNotBlank()) put("User-Agent", headers.userAgent)
        headers.origin?.takeIf { it.isNotBlank() }?.let { put("Origin", it) }
        headers.referer?.takeIf { it.isNotBlank() }?.let { put("Referer", it) }
    }
    val codec = Regex("""codecs="([^"]+)"""").find(mimeType)?.groupValues?.get(1) ?: mimeType
    val isYoutube = sourceLabel == null
    val isHttp = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
    return DesktopStream(
        url = url,
        headers = headerMap,
        format = DesktopStreamFormat(
            codec = codec,
            kbps = (bitrate / 1000).takeIf { it > 0 },
            sampleRateHz = sampleRate,
            bitDepth = bitDepth,
        ),
        sourceId = if (isYoutube) "youtube" else sourceLabel.lowercase().replace(' ', '_'),
        // Range-windowed HTTP is ideal for googlevideo/direct MP4/WebM streams; let FFmpeg handle HLS/DASH directly.
        windowedReads = isHttp && isYoutube && "m3u8" !in url && "manifest" !in url,
        analysisVideoId = if (isYoutube) videoId else null,
        loudnessDb = loudnessDb,
        sourceLabel = sourceLabel,
        lossless = lossless,
        sampleRate = sampleRate,
        bitDepth = bitDepth,
        description = describe(),
    )
}

internal fun SongItem.transitionInfo(durationMs: Long): TransitionTrackInfo = TransitionTrackInfo(
    id = id,
    durationMs = durationMs,
    title = title,
    artist = artists.joinToString(", ") { it.name },
    album = album?.name.orEmpty(),
    albumId = album?.id.orEmpty(),
)
