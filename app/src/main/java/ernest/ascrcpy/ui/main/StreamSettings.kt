package ernest.ascrcpy.ui.main

import android.content.SharedPreferences
import ernest.ascrcpy.scrcpy.ScrcpyConfig

enum class StreamQuality(val preferenceValue: String, internal val config: ScrcpyConfig) {
  AUTO("auto", ScrcpyConfig(maxSize = 1920, videoBitRate = 8_000_000, maxFps = 60, adaptiveBitrate = true)),
  SMOOTH("smooth", ScrcpyConfig(maxSize = 1280, videoBitRate = 4_000_000, maxFps = 60)),
  CLEAR("clear", ScrcpyConfig()),
  DATA_SAVER("data_saver", ScrcpyConfig(maxSize = 960, videoBitRate = 2_000_000, maxFps = 30)),
  ORIGINAL("original", ScrcpyConfig(maxSize = 0, videoBitRate = 16_000_000, maxFps = 60)),
  TEXT_CLEAR("text_clear", ScrcpyConfig(maxSize = 1600, videoBitRate = 2_000_000, maxFps = 24)),
}

data class StreamSettings(
  val quality: StreamQuality = StreamQuality.CLEAR,
  val audioEnabled: Boolean = ScrcpyConfig().audioEnabled,
  val udpGatewayEnabled: Boolean = true,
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
      udpGatewayEnabled = preferences.getBoolean(UDP_GATEWAY_ENABLED_KEY, defaults.udpGatewayEnabled),
    )
  }

  fun save(settings: StreamSettings) {
    preferences.edit()
      .putString(QUALITY_KEY, settings.quality.preferenceValue)
      .putBoolean(AUDIO_ENABLED_KEY, settings.audioEnabled)
      .putBoolean(UDP_GATEWAY_ENABLED_KEY, settings.udpGatewayEnabled)
      .apply()
  }

  private companion object {
    const val QUALITY_KEY = "stream_quality_v1"
    const val AUDIO_ENABLED_KEY = "stream_audio_enabled_v1"
    const val UDP_GATEWAY_ENABLED_KEY = "stream_udp_gateway_enabled_v1"
  }
}
