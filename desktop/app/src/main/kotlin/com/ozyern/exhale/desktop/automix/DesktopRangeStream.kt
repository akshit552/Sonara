package com.ozyern.exhale.desktop.automix

import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.bytedeco.ffmpeg.avformat.AVFormatContext
import org.bytedeco.ffmpeg.avformat.AVIOContext
import org.bytedeco.ffmpeg.avformat.Read_packet_Pointer_BytePointer_int
import org.bytedeco.ffmpeg.avformat.Seek_Pointer_long_int
import org.bytedeco.ffmpeg.global.avformat.AVSEEK_SIZE
import org.bytedeco.ffmpeg.global.avformat.avformat_alloc_context
import org.bytedeco.ffmpeg.global.avformat.avio_alloc_context
import org.bytedeco.ffmpeg.global.avformat.avio_context_free
import org.bytedeco.ffmpeg.global.avutil.AVERROR_EOF
import org.bytedeco.ffmpeg.global.avutil.av_free
import org.bytedeco.ffmpeg.global.avutil.av_malloc
import org.bytedeco.javacpp.BytePointer
import org.bytedeco.javacpp.Pointer
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.URI
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/** Reads/caches bounded windows for FFmpeg decoding and Automix analysis. */
internal class DesktopRangeStream(
    private val url: String,
    private val headers: Map<String, String> = emptyMap(),
    private val windowBytes: Int = DEFAULT_WINDOW,
    cacheIdentity: String = "",
    private val cache: DesktopAudioCache? = DesktopAudioCache.shared,
    private val cancelled: () -> Boolean = { false },
    private val requestTimeoutMs: Long = 6_000,
    private val networkRead: ((Long) -> Unit)? = null,
    private val prefetchNext: Boolean = false,
) {
    init {
        require(windowBytes >= 1 && (cache == null || windowBytes <= DesktopAudioCache.MAX_SPAN))
    }

    @Volatile
    var unsupportedRange: Boolean = false
        private set
    var failure: IOException? = null
        private set
    var length: Long = -1L
        private set
    private var position = 0L
    private var window = ByteArray(0)
    private var windowStart = -1L
    private var activeWindow: StreamingWindow? = null
    private var prefetchedStart = -1L
    private var prefetchFuture: CompletableFuture<HeaderResult?>? = null
    private val rangeClient: OkHttpClient by lazy {
        DesktopHttp.client.newBuilder()
            .callTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
            .build()
    }
    private val uri = URI.create(url)
    private val expiresAt = minOf(
        System.currentTimeMillis() + 24 * 60 * 60 * 1000L,
        Regex("(?:^|&)expire=(\\d+)(?:&|$)").find(uri.rawQuery.orEmpty())?.groupValues?.get(1)
            ?.toLongOrNull()?.takeIf { it in 1..Long.MAX_VALUE / 1000 }?.times(1000) ?: Long.MAX_VALUE,
    )
    private val cacheKey = if (uri.userInfo != null || headers.keys.any { it.equals("Authorization", true) || it.equals("Cookie", true) }) null
    else DesktopAudioCache.identity("$cacheIdentity|$url|$windowBytes|" + headers.toSortedMap(String.CASE_INSENSITIVE_ORDER).entries.joinToString())

    fun position(): Long = position
    fun seek(offset: Long) {
        position = offset.coerceAtLeast(0)
    }

    fun read(into: ByteArray, count: Int): Int {
        if (cancelled() || Thread.currentThread().isInterrupted) return -1
        if (count <= 0) return 0
        if (length >= 0 && position >= length) return -1
        val needed = minOf(count, into.size)
        if (needed <= 0) return 0
        val cachedAvail = availableCachedBytes(position)
        if (cachedAvail > 0) {
            val offset = (position - windowStart).toInt()
            val taken = minOf(needed, cachedAvail)
            System.arraycopy(window, offset, into, 0, taken)
            position += taken
            return taken
        }
        val activeAvail = awaitActiveBytes(position, needed)
        if (activeAvail > 0) {
            val sw = activeWindow!!
            val offset = (position - sw.start).toInt()
            val taken = minOf(needed, activeAvail)
            synchronized(sw.lock) {
                System.arraycopy(sw.buffer, offset, into, 0, taken)
            }
            position += taken
            return taken
        }
        if (!fetchWindowFor(position, needed)) return -1
        val cachedAfter = availableCachedBytes(position)
        if (cachedAfter > 0) {
            val offset = (position - windowStart).toInt()
            val taken = minOf(needed, cachedAfter)
            System.arraycopy(window, offset, into, 0, taken)
            position += taken
            return taken
        }
        val sw = activeWindow ?: return -1
        val availableNow = awaitActiveBytes(position, needed)
        if (availableNow <= 0) return -1
        val offset = (position - sw.start).toInt()
        val taken = minOf(needed, availableNow)
        synchronized(sw.lock) {
            System.arraycopy(sw.buffer, offset, into, 0, taken)
        }
        position += taken
        return taken
    }

    private fun availableCachedBytes(at: Long): Int =
        if (windowStart >= 0 && at >= windowStart && at < windowStart + window.size) {
            (windowStart + window.size - at).toInt()
        } else 0

    private fun awaitActiveBytes(at: Long, needed: Int): Int {
        val sw = activeWindow ?: return 0
        if (at < sw.start || at >= sw.start + sw.maxBytes) return 0
        if (sw.totalLength >= 0 && at >= sw.totalLength) return 0
        val offset = (at - sw.start).toInt()
        val maxInWindow = if (sw.totalLength >= 0) {
            minOf(needed.toLong(), sw.totalLength - at, (sw.maxBytes - offset).toLong()).toInt()
        } else {
            minOf(needed, sw.maxBytes - offset)
        }
        if (maxInWindow <= 0) return 0
        val target = offset + maxInWindow
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(requestTimeoutMs + 1_000L)
        synchronized(sw.lock) {
            while (sw.available < target && !sw.completed) {
                if (cancelled() || Thread.currentThread().isInterrupted) return 0
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                if (remainingMs <= 0) break
                try {
                    sw.lock.wait(minOf(remainingMs, 50L))
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return 0
                }
            }
            if (sw.available >= target) return maxInWindow
            if (sw.completed && sw.error == null) {
                val tail = sw.available - offset
                return if (tail > 0) tail else 0
            }
            return 0
        }
    }

    private fun fetchWindowFor(at: Long, needed: Int): Boolean {
        val start = at - (at % windowBytes)
        val key = if (cache == null) null else cacheKey?.takeIf { expiresAt > System.currentTimeMillis() }
        key?.let { cache?.read(it, start) }?.let {
            activeWindow?.call?.cancel()
            activeWindow = null
            windowStart = start
            length = it.total
            window = it.bytes
            DesktopPlaybackDiagnostics.cacheHit.incrementAndGet()
            if (prefetchNext && length > windowStart + window.size) {
                schedulePrefetch(windowStart + windowBytes)
            }
            return availableCachedBytes(at) > 0
        }
        DesktopPlaybackDiagnostics.cacheMiss.incrementAndGet()
        val end = start + windowBytes - 1
        if (cancelled() || Thread.currentThread().isInterrupted) return false
        val started = if (networkRead != null) System.nanoTime() else 0L
        try {
            repeat(2) { attempt ->
                if (cancelled() || Thread.currentThread().isInterrupted) return false
                activeWindow?.call?.cancel()
                activeWindow = null
                window = ByteArray(0)
                windowStart = -1L
                val result = consumePrefetchOrFetch(start, end) ?: return false
                val status = result.statusCode
                if (status == 416) {
                    val total = result.contentRange.orEmpty()
                        .removePrefix("bytes */").toLongOrNull()
                    if (total != null && at >= total) {
                        length = total
                        return false
                    }
                }
                if (status != 200 && status != 206) {
                    failure = IOException("Audio range request returned HTTP $status")
                    return false
                }
                val sw = result.window
                if (sw == null) {
                    failure = result.error
                    if (attempt == 1 || unsupportedRange) return false
                    return@repeat
                }
                windowStart = sw.start
                length = sw.totalLength
                activeWindow = sw
                if (prefetchNext && status == 206 && length > sw.start + windowBytes) {
                    schedulePrefetch(sw.start + windowBytes)
                }
                val avail = awaitActiveBytes(at, needed)
                if (avail > 0) return true
                val err = synchronized(sw.lock) { sw.error }
                activeWindow = null
                sw.call?.cancel()
                if (unsupportedRange || err == null) {
                    failure = err
                    return false
                }
                if (attempt == 1) {
                    failure = err
                    return false
                }
            }
            return false
        } finally {
            networkRead?.invoke(System.nanoTime() - started)
        }
    }

    private fun buildRangeRequest(start: Long, end: Long): Request {
        val builder = Request.Builder().url(url)
        headers.forEach { (name, value) -> runCatching { builder.header(name, value) } }
        return builder.header("Range", "bytes=$start-$end")
            .header("Accept-Encoding", "identity")
            .get()
            .build()
    }

    private fun consumePrefetchOrFetch(start: Long, end: Long): HeaderResult? {
        val inFlight = if (prefetchedStart == start) prefetchFuture else {
            prefetchFuture?.cancel(true)
            null
        }
        prefetchedStart = -1L
        prefetchFuture = null
        if (inFlight != null) {
            val prefetched = runCatching { inFlight.get(requestTimeoutMs, TimeUnit.MILLISECONDS) }.getOrNull()
            if (prefetched != null && prefetched.statusCode in listOf(200, 206) && prefetched.window != null) {
                return prefetched
            }
            prefetched?.window?.call?.cancel()
        }
        return fetchRangeHeaders(start, buildRangeRequest(start, end))
    }

    private fun schedulePrefetch(nextStart: Long) {
        if (cancelled() || prefetchedStart == nextStart) return
        prefetchFuture?.cancel(true)
        val nextEnd = minOf(nextStart + windowBytes - 1, length - 1)
        if (nextEnd < nextStart) return
        val request = buildRangeRequest(nextStart, nextEnd)
        prefetchedStart = nextStart
        prefetchFuture = enqueueRange(nextStart, request)
            .handle { response, _ -> response }
    }

    fun close() {
        activeWindow?.call?.cancel()
        activeWindow = null
        prefetchFuture?.cancel(true)
        prefetchFuture = null
        prefetchedStart = -1L
    }

    private fun fetchRangeHeaders(start: Long, request: Request): HeaderResult? {
        repeat(2) { attempt ->
            if (cancelled() || Thread.currentThread().isInterrupted) return null
            val callFuture = enqueueRange(start, request)
            try {
                val response = callFuture.get(requestTimeoutMs, TimeUnit.MILLISECONDS)
                if (attempt == 1 || response.statusCode !in 502..504) return response
                response.window?.call?.cancel()
            } catch (_: InterruptedException) {
                callFuture.cancel(true)
                Thread.currentThread().interrupt()
                return null
            } catch (_: TimeoutException) {
                callFuture.cancel(true)
                if (attempt == 1) failure = SocketTimeoutException("Audio range body timed out")
            } catch (e: ExecutionException) {
                if (unsupportedRange) return null
                if (attempt == 1) failure = IOException("Audio range request failed", e.cause)
            }
        }
        return null
    }

    private fun cachePolicyExpiry(response: Response): Pair<Boolean, Long> {
        val policy = response.header("Cache-Control").orEmpty().lowercase()
        val maxAge = Regex("(?:^|[, ])max-age=(\\d+)").find(policy)?.groupValues?.get(1)?.toLongOrNull()
        val immutableSource = uri.host.orEmpty().endsWith(".googlevideo.com") &&
            listOf("itag", "lmt", "clen", "expire").all { name -> Regex("(?:^|&)$name=[^&]+").containsMatchIn(uri.rawQuery.orEmpty()) }
        val allowed = (immutableSource || (maxAge ?: 0) > 0) &&
            "no-store" !in policy && "private" !in policy && response.header("Set-Cookie") == null
        val expiry = minOf(expiresAt, System.currentTimeMillis() + (maxAge ?: 86400L).coerceIn(0, 86400) * 1000)
        return allowed to expiry
    }

    private fun enqueueRange(expectedStart: Long, request: Request): CompletableFuture<HeaderResult> {
        val future = CompletableFuture<HeaderResult>()
        val call = rangeClient.newCall(request)
        future.whenComplete { _, _ -> if (future.isCancelled) call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                future.completeExceptionally(e)
            }

            override fun onResponse(call: Call, response: Response) {
                var sw: StreamingWindow? = null
                try {
                    response.use { res ->
                        val status = res.code
                        if (status !in listOf(200, 206)) {
                            future.complete(HeaderResult(statusCode = status, contentRange = res.header("Content-Range")))
                            return
                        }
                        val (cacheAllowed, cacheExpiry) = cachePolicyExpiry(res)
                        val startPos: Long
                        val totalLen: Long
                        val expectedLen: Int
                        if (status == 206) {
                            val rangeMatch = RANGE_HEADER.matchEntire(res.header("Content-Range").orEmpty())
                            val from = rangeMatch?.groupValues?.get(1)?.toLongOrNull()
                            val to = rangeMatch?.groupValues?.get(2)?.toLongOrNull()
                            val total = rangeMatch?.groupValues?.get(3)?.toLongOrNull()
                            val span = if (from != null && to != null) to - from + 1 else -1L
                            if (from != expectedStart || to == null || total == null || span !in 1L..windowBytes.toLong() || total < to + 1) {
                                future.complete(
                                    HeaderResult(
                                        statusCode = status,
                                        error = IOException("Audio server returned an invalid byte range"),
                                    ),
                                )
                                return
                            }
                            startPos = from
                            totalLen = total
                            expectedLen = span.toInt()
                        } else {
                            val contentLen = res.header("Content-Length")?.toLongOrNull()
                            if (contentLen != null && contentLen > windowBytes) {
                                unsupportedRange = true
                                val err = IOException("range response exceeded window")
                                future.completeExceptionally(err)
                                return
                            }
                            startPos = 0L
                            totalLen = contentLen ?: -1L
                            expectedLen = contentLen?.toInt()?.coerceAtLeast(0) ?: -1
                        }
                        val initialCap = if (expectedLen > 0) expectedLen else minOf(windowBytes, 32 * 1024)
                        val streamWindow = StreamingWindow(
                            start = startPos,
                            totalLength = totalLen,
                            maxBytes = if (expectedLen >= 0) expectedLen else windowBytes,
                            initialCapacity = initialCap,
                        )
                        streamWindow.call = call
                        sw = streamWindow
                        future.complete(HeaderResult(statusCode = status, window = streamWindow))

                        val stream = res.body?.byteStream()
                        val chunk = ByteArray(16 * 1024)
                        if (stream != null) {
                            stream.use { input ->
                                while (!cancelled()) {
                                    val r = input.read(chunk)
                                    if (r < 0) break
                                    if (r == 0) continue
                                    synchronized(streamWindow.lock) {
                                        if (streamWindow.available + r > windowBytes ||
                                            (status == 206 && streamWindow.available + r > expectedLen)
                                        ) {
                                            if (status == 200) unsupportedRange = true
                                            val err = IOException(
                                                if (status == 200) "range response exceeded window"
                                                else "Audio server returned an invalid byte range",
                                            )
                                            streamWindow.error = err
                                            streamWindow.completed = true
                                            streamWindow.lock.notifyAll()
                                            throw err
                                        }
                                        val neededCap = streamWindow.available + r
                                        if (neededCap > streamWindow.buffer.size) {
                                            val newCap = minOf(windowBytes, maxOf(neededCap, streamWindow.buffer.size * 2))
                                            streamWindow.buffer = streamWindow.buffer.copyOf(newCap)
                                        }
                                        System.arraycopy(chunk, 0, streamWindow.buffer, streamWindow.available, r)
                                        streamWindow.available += r
                                        streamWindow.lock.notifyAll()
                                    }
                                }
                            }
                        }
                        if (cancelled()) {
                            synchronized(streamWindow.lock) {
                                streamWindow.completed = true
                                streamWindow.lock.notifyAll()
                            }
                            return
                        }
                        var completedBytes: ByteArray? = null
                        var resolvedTotal = totalLen
                        synchronized(streamWindow.lock) {
                            if (status == 206 && streamWindow.available != expectedLen) {
                                streamWindow.error = IOException("Audio range body timed out")
                                streamWindow.completed = true
                                streamWindow.lock.notifyAll()
                                return
                            }
                            if (status == 200) {
                                resolvedTotal = streamWindow.available.toLong()
                                streamWindow.totalLength = resolvedTotal
                            }
                            if (streamWindow.buffer.size != streamWindow.available) {
                                streamWindow.buffer = streamWindow.buffer.copyOf(streamWindow.available)
                            }
                            streamWindow.completed = true
                            streamWindow.lock.notifyAll()
                            completedBytes = streamWindow.buffer
                        }
                        val bytesToCache = completedBytes
                        val key = if (cache == null) null else cacheKey?.takeIf { expiresAt > System.currentTimeMillis() }
                        if (bytesToCache != null && cache != null && key != null && cacheAllowed) {
                            cache.write(key, startPos, bytesToCache, resolvedTotal, cacheExpiry)
                        }
                    }
                } catch (e: Throwable) {
                    val streamWindow = sw
                    val ioErr = when (e) {
                        is IOException -> if (call.isCanceled()) SocketTimeoutException("Audio range body timed out") else e
                        else -> IOException("Audio range request failed", e)
                    }
                    if (!future.isDone) {
                        future.completeExceptionally(ioErr)
                    } else if (streamWindow != null) {
                        synchronized(streamWindow.lock) {
                            if (streamWindow.error == null) streamWindow.error = ioErr
                            streamWindow.completed = true
                            streamWindow.lock.notifyAll()
                        }
                    }
                }
            }
        })
        return future
    }

    private class StreamingWindow(
        val start: Long,
        @Volatile var totalLength: Long,
        val maxBytes: Int,
        initialCapacity: Int,
    ) {
        val lock = Object()
        var buffer = ByteArray(initialCapacity.coerceAtLeast(1))
        var available = 0
        var completed = false
        var error: IOException? = null
        @Volatile var call: Call? = null
    }

    private class HeaderResult(
        val statusCode: Int,
        val contentRange: String? = null,
        val window: StreamingWindow? = null,
        val error: IOException? = null,
    )

    companion object {
        const val DEFAULT_WINDOW = 512 * 1024
        private val RANGE_HEADER = Regex("bytes (\\d+)-(\\d+)/(\\d+)")
    }
}

internal class DesktopWindowedAvio(
    url: String,
    headers: Map<String, String>,
    windowBytes: Int = DesktopRangeStream.DEFAULT_WINDOW,
    cacheIdentity: String = "",
    cache: DesktopAudioCache? = DesktopAudioCache.shared,
    cancelled: () -> Boolean = { false },
    rangeRead: ((Long) -> Unit)? = null,
    prefetchNext: Boolean = false,
) : AutoCloseable {
    val source = DesktopRangeStream(
        url = url,
        headers = headers,
        windowBytes = windowBytes,
        cacheIdentity = cacheIdentity,
        cache = cache,
        cancelled = cancelled,
        networkRead = rangeRead,
        prefetchNext = prefetchNext,
    )
    private var readPacket: Read_packet_Pointer_BytePointer_int?
    private var seekPacket: Seek_Pointer_long_int?
    private var avio: AVIOContext?
    val formatContext: AVFormatContext = avformat_alloc_context()

    init {
        val scratch = ByteArray(IO_BUFFER_BYTES)
        val read = object : Read_packet_Pointer_BytePointer_int() {
            override fun call(opaque: Pointer?, buffer: BytePointer?, size: Int): Int {
                if (buffer == null) return AVERROR_EOF
                val taken = source.read(scratch, minOf(size, scratch.size))
                if (taken <= 0) return if (source.failure != null) AVERROR_IO else AVERROR_EOF
                buffer.put(scratch, 0, taken)
                return taken
            }
        }
        val seek = object : Seek_Pointer_long_int() {
            override fun call(opaque: Pointer?, offset: Long, whence: Int): Long {
                if (whence == AVSEEK_SIZE) return source.length
                val target = when (whence) {
                    SEEK_CUR -> source.position() + offset
                    SEEK_END -> source.length + offset
                    else -> offset
                }
                source.seek(target)
                return target
            }
        }
        val buffer = BytePointer(av_malloc(IO_BUFFER_BYTES.toLong()))
        val io = avio_alloc_context(buffer, IO_BUFFER_BYTES, 0, null, read, null, seek)
        formatContext.pb(io)
        readPacket = read
        seekPacket = seek
        avio = io
    }

    override fun close() {
        source.close()
        avio?.let {
            av_free(it.buffer())
            it.buffer(null as BytePointer?)
            avio_context_free(it)
        }
        avio = null
        readPacket?.deallocate()
        seekPacket?.deallocate()
        readPacket = null
        seekPacket = null
    }

    companion object {
        const val IO_BUFFER_BYTES = 32 * 1024
        private const val AVERROR_IO = -5
        private const val SEEK_CUR = 1
        private const val SEEK_END = 2
    }
}
