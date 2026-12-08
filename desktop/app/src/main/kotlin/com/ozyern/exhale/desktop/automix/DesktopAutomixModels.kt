package com.ozyern.exhale.desktop.automix

import java.io.FileNotFoundException
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.TRUNCATE_EXISTING
import java.nio.file.StandardOpenOption.WRITE
import java.security.MessageDigest
import java.util.HexFormat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal data class DesktopAutomixModel(val name: String, val size: Long, val sha256: String)

internal sealed interface DesktopAutomixModelState {
    data object NotInstalled : DesktopAutomixModelState
    data class Downloading(val completed: Long, val total: Long) : DesktopAutomixModelState
    data object Ready : DesktopAutomixModelState
    data class Failed(val reason: String) : DesktopAutomixModelState
}

internal object DesktopAutomixModels {
    private const val SOURCE = "https://github.com/kushagrasinghx/BitChord/releases/download/v1.10/model_"

    val manifest = listOf(
        DesktopAutomixModel(
            BeatTracker.MODEL_ASSET, 23_138_816,
            "7801f9c1adfd5ff193f37ececa3320bf1fda1ddee2bf7de341cea4c25ffd0acd",
        ),
        DesktopAutomixModel(
            VocalTracker.MODEL_ASSET, 9_054_206,
            "a2be987b55a29bc149d3a6ae99b08175d81f85ee292a8ea21f96c3a473bc94cb",
        ),
    )

    val manager by lazy {
        val userHome = Path.of(System.getProperty("user.home"))
        val base = if (DesktopPlatform.isWindows) {
            System.getenv("LOCALAPPDATA")?.takeIf(String::isNotBlank)?.let(Path::of)
                ?: userHome.resolve("AppData/Local")
        } else {
            System.getenv("XDG_DATA_HOME")?.takeIf(String::isNotBlank)?.let(Path::of)
                ?: userHome.resolve(".local/share")
        }
        DesktopAutomixModelManager(
            base.resolve("sonara/automix-models/final0-umxhq-v1"),
            DesktopAnalysisRuntime.legacyHome(),
            manifest,
        ) { model -> URI.create(SOURCE + model.name) }
    }
}

internal class DesktopAutomixModelManager(
    private val directory: Path,
    private val legacyDirectory: Path,
    private val models: List<DesktopAutomixModel>,
    private val source: (DesktopAutomixModel) -> URI,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow<DesktopAutomixModelState>(DesktopAutomixModelState.NotInstalled)
    val state = _state.asStateFlow()
    private var checked = false
    private var working = false
    private var downloadRequested = false

    @Synchronized
    fun inspect() {
        if (!checked && !working) start()
    }

    @Synchronized
    fun download() {
        if (state.value == DesktopAutomixModelState.Ready) return
        downloadRequested = true
        if (!working) start()
    }

    @Synchronized
    fun delete() {
        if (working) return
        working = true
        _state.value = DesktopAutomixModelState.NotInstalled
        scope.launch {
            runOperation {
                for (model in models) {
                    Files.deleteIfExists(directory.resolve(model.name))
                    Files.deleteIfExists(partial(model))
                    Files.deleteIfExists(legacyDirectory.resolve(model.name))
                }
                DesktopAutomixModelState.NotInstalled
            }
        }
    }

    fun path(name: String): String {
        val path = directory.resolve(name)
        if (state.value != DesktopAutomixModelState.Ready || !Files.isRegularFile(path)) {
            if (DesktopAnalysisRuntime.hasBundledModel(name)) {
                return DesktopAnalysisRuntime.modelPath(name)
            }
            throw FileNotFoundException("AutoMix model is unavailable: $name")
        }
        return path.toAbsolutePath().toString()
    }

    private fun start() {
        working = true
        scope.launch {
            runOperation {
                val missing = models.filterNot(::installedOrMigrated)
                val fetch = synchronized(this@DesktopAutomixModelManager) {
                    downloadRequested.also { downloadRequested = false }
                }
                if (missing.isEmpty()) DesktopAutomixModelState.Ready
                else if (fetch) {
                    val total = models.sumOf { it.size }
                    var completed = total - missing.sumOf { it.size }
                    _state.value = DesktopAutomixModelState.Downloading(completed, total)
                    for (model in missing) {
                        fetch(model) {
                            _state.value = DesktopAutomixModelState.Downloading(completed + it, total)
                        }
                        completed += model.size
                    }
                    DesktopAutomixModelState.Ready
                } else DesktopAutomixModelState.NotInstalled
            }
        }
    }

    private fun runOperation(operation: () -> DesktopAutomixModelState) {
        val outcome = try {
            Files.createDirectories(directory)
            FileChannel.open(directory.resolve(".lock"), CREATE, WRITE).use { channel ->
                (channel.tryLock() ?: throw IOException("AutoMix models are in use by another Sonara process"))
                    .use { operation() }
            }
        } catch (failure: Exception) {
            DesktopTrackLog.log("automix models: ${failure.message}")
            DesktopAutomixModelState.Failed(failure.message ?: failure.javaClass.simpleName)
        }
        synchronized(this) {
            checked = true
            working = false
            _state.value = outcome
            if (downloadRequested && outcome == DesktopAutomixModelState.NotInstalled) start()
            else downloadRequested = false
        }
    }

    private fun installedOrMigrated(model: DesktopAutomixModel): Boolean {
        val target = directory.resolve(model.name)
        if (matches(target, model)) return true
        // Unpack bundled resource first if present, then check legacy/nova paths.
        if (DesktopAnalysisRuntime.hasBundledModel(model.name)) {
            val bundled = runCatching { Path.of(DesktopAnalysisRuntime.modelPath(model.name)) }.getOrNull()
            if (bundled != null && matches(bundled, model)) {
                runCatching { Files.copy(bundled, target, REPLACE_EXISTING) }
                if (matches(target, model)) return true
            }
        }
        val legacy = legacyDirectory.resolve(model.name)
        if (matches(legacy, model)) {
            val staging = partial(model)
            Files.copy(legacy, staging, REPLACE_EXISTING)
            moveIntoPlace(staging, target)
            return true
        }
        Files.deleteIfExists(target)
        return false
    }

    private fun fetch(model: DesktopAutomixModel, onProgress: (Long) -> Unit) {
        val target = directory.resolve(model.name)
        val partial = partial(model)
        var existing = if (Files.isRegularFile(partial)) Files.size(partial) else 0L
        if (existing > model.size) {
            Files.deleteIfExists(partial)
            existing = 0L
        }
        if (existing == model.size && matches(partial, model)) {
            moveIntoPlace(partial, target)
            onProgress(model.size)
            return
        }
        val connection = openDownload(source(model), existing)
        try {
            val code = connection.responseCode
            val resume = existing > 0L && code == HttpURLConnection.HTTP_PARTIAL
            if (existing > 0L && !resume) existing = 0L
            if (code !in 200..299) throw IOException("Model download failed (HTTP $code)")
            var transferred = existing
            onProgress(transferred)
            val options = if (resume) arrayOf(CREATE, WRITE, APPEND) else arrayOf(CREATE, WRITE, TRUNCATE_EXISTING)
            Files.newOutputStream(partial, *options).use { output ->
                connection.inputStream.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        transferred += read
                        onProgress(transferred)
                    }
                }
            }
        } finally {
            connection.disconnect()
        }
        if (!matches(partial, model)) {
            Files.deleteIfExists(partial)
            throw IOException("Downloaded AutoMix model failed verification: ${model.name}")
        }
        moveIntoPlace(partial, target)
    }

    private fun openDownload(uri: URI, offset: Long): HttpURLConnection {
        var current = uri
        repeat(8) {
            val connection = (current.toURL().openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 60_000
                if (offset > 0L) setRequestProperty("Range", "bytes=$offset-")
            }
            val code = connection.responseCode
            if (code !in setOf(301, 302, 303, 307, 308)) return connection
            val next = connection.getHeaderField("Location") ?: return connection
            connection.disconnect()
            current = current.resolve(next)
        }
        throw IOException("Too many redirects while downloading AutoMix model")
    }

    private fun moveIntoPlace(source: Path, target: Path) {
        try {
            Files.move(source, target, ATOMIC_MOVE, REPLACE_EXISTING)
        } catch (_: Exception) {
            Files.move(source, target, REPLACE_EXISTING)
        }
    }

    private fun partial(model: DesktopAutomixModel): Path = directory.resolve("${model.name}.part")

    private fun matches(file: Path, model: DesktopAutomixModel): Boolean {
        if (!Files.isRegularFile(file) || Files.size(file) != model.size) return false
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return HexFormat.of().formatHex(digest.digest()) == model.sha256
    }
}
