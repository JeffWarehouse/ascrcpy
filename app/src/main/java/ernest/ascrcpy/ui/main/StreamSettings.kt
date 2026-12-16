package ernest.ascrcpy.ui.main

import android.content.SharedPreferences
import ernest.ascrcpy.scrcpy.ScrcpyConfig

enum class StreamQuality(val preferenceValue: String, internal val config: ScrcpyConfig) {
  SMOOTH("smooth", ScrcpyConfig(maxSize = 1280, videoBitRate = 4_000_000, maxFps = 60)),
  CLEAR("clear", ScrcpyConfig()),
  DATA_SAVER("data_saver", ScrcpyConfig(maxSize = 960, videoBitRate = 2_000_000, maxFps = 30)),
  ORIGINAL("original", ScrcpyConfig(maxSize = 0, videoBitRate = 16_000_000, maxFps = 60)),
}

data class StreamSettings(
  val quality: StreamQuality = StreamQuality.CLEAR,
  val audioEnabled: Boolean = ScrcpyConfig().audioEnabled,
  // Deliberately excluded from preferences.
  val udpGatewayEnabled: Boolean = false,
) {
  internal fun toScrcpyConfig(host: String = ""): ScrcpyConfig = quality.config.copy(
    audioEnabled = audioEnabled,
    udpGatewayHost = host.takeIf { udpGatewayEnabled && it.isNotBlank() },
  )
}

internal class StreamSettingsStore(private val preferences: SharedPreferences) {
  fun load(): StreamSettings {
    val defaults = StreamSettings()
    val savedQuality = preferences.getString(QUALITY_KEY, null)
    return StreamSettings(
      quality = StreamQuality.entries.firstOrNull { it.preferenceValue == savedQuality } ?: defaults.quality,
      audioEnabled = preferences.getBoolean(AUDIO_ENABLED_KEY, defaults.audioEnabled),
    )
  }

  fun save(settings: StreamSettings) {
    preferences.edit()
      .putString(QUALITY_KEY, settings.quality.preferenceValue)
      .putBoolean(AUDIO_ENABLED_KEY, settings.audioEnabled)
      .apply()
  }

  private companion object {
    const val QUALITY_KEY = "stream_quality_v1"
    const val AUDIO_ENABLED_KEY = "stream_audio_enabled_v1"
  }
}
