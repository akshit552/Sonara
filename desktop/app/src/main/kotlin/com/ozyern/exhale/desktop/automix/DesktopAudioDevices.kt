package com.ozyern.exhale.desktop.automix

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Mixer
import javax.sound.sampled.SourceDataLine

internal data class DesktopAudioDevice(val id: String, val name: String, val description: String)

internal object DesktopAudioDevices {

    const val SYSTEM_DEFAULT = ""

    private val _selected = MutableStateFlow(SYSTEM_DEFAULT)
    val selected: StateFlow<String> = _selected

    fun select(id: String) {
        _selected.value = id
    }

    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> = _changes

    internal fun systemChanged() = _changes.update { it + 1 }

    fun available(): List<DesktopAudioDevice> {
        if (DesktopPlatform.isWindows) {
            DesktopWindowsAudio.devices()?.let { endpoints ->
                adoptLegacyChoice(endpoints)
                return endpoints
            }
        }
        return runCatching {
            AudioSystem.getMixerInfo()
                .filter { info ->
                    runCatching {
                        AudioSystem.getMixer(info).isLineSupported(DataLine.Info(SourceDataLine::class.java, null))
                    }.getOrDefault(false)
                }
                .map { DesktopAudioDevice(it.name, it.name, it.description.orEmpty()) }
                .distinctBy { it.id }
        }.getOrDefault(emptyList())
    }

    private fun adoptLegacyChoice(endpoints: List<DesktopAudioDevice>) {
        val stored = _selected.value
        if (stored == SYSTEM_DEFAULT || endpoints.any { it.id == stored }) return
        endpoints.firstOrNull { it.name.equals(stored, ignoreCase = true) }?.let { select(it.id) }
    }

    fun mixerFor(id: String): Mixer? {
        if (id == SYSTEM_DEFAULT) return null
        return runCatching {
            AudioSystem.getMixerInfo()
                .firstOrNull { it.name == id }
                ?.let(AudioSystem::getMixer)
        }.getOrNull()
    }
}
