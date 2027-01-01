package ernest.ascrcpy.ui.main

import android.content.SharedPreferences
import ernest.ascrcpy.scrcpy.ScrcpyConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class StreamSettingsTest {
  @Test
  fun gatewayDefaultsToEnabledAndPersistsPreferenceChanges() {
    val preferences = TestPreferences()
    val store = StreamSettingsStore(preferences)
    assertEquals(ScrcpyConfig(udpGatewayHost = "localhost"), store.load().toScrcpyConfig("localhost"))
    assertEquals(ScrcpyConfig(), store.load().toScrcpyConfig(""))

    store.save(StreamSettings(udpGatewayEnabled = false))
    assertFalse(store.load().udpGatewayEnabled)
    assertEquals(ScrcpyConfig(), store.load().toScrcpyConfig("localhost"))

    store.save(StreamSettings(udpGatewayEnabled = true))
    assertEquals(ScrcpyConfig(udpGatewayHost = "localhost"), store.load().toScrcpyConfig("localhost"))
  }

  @Test
  fun missingPreferencesPreserveTheOriginalScrcpyDefaults() {
    val settings = StreamSettingsStore(TestPreferences()).load()

    assertEquals(StreamQuality.CLEAR, settings.quality)
    assertEquals(ScrcpyConfig(), settings.toScrcpyConfig())
  }

  @Test
  fun everyQualityMapsToItsVideoSettingsWithEitherAudioValue() {
    val videoConfigs = mapOf(
      StreamQuality.AUTO to ScrcpyConfig(maxSize = 1920, videoBitRate = 8_000_000, maxFps = 60, adaptiveBitrate = true),
      StreamQuality.SMOOTH to ScrcpyConfig(maxSize = 1280, videoBitRate = 4_000_000, maxFps = 60),
      StreamQuality.CLEAR to ScrcpyConfig(maxSize = 1920, videoBitRate = 8_000_000, maxFps = 60),
      StreamQuality.DATA_SAVER to ScrcpyConfig(maxSize = 960, videoBitRate = 2_000_000, maxFps = 30),
      StreamQuality.ORIGINAL to ScrcpyConfig(maxSize = 0, videoBitRate = 16_000_000, maxFps = 60),
      StreamQuality.TEXT_CLEAR to ScrcpyConfig(maxSize = 1600, videoBitRate = 2_000_000, maxFps = 24),
    )
    assertEquals(StreamQuality.entries.toSet(), videoConfigs.keys)
    for ((quality, videoConfig) in videoConfigs) {
      for (enabled in listOf(true, false)) {
        assertEquals(
          videoConfig.copy(audioEnabled = enabled),
          StreamSettings(quality, enabled).toScrcpyConfig(),
        )
      }
    }
  }

  @Test
  fun newStoreLoadsBothSavedValuesAndTheirSubsequentChanges() {
    val preferences = TestPreferences()
    val store = StreamSettingsStore(preferences)
    val initial = StreamSettings(StreamQuality.DATA_SAVER, audioEnabled = false)
    store.save(initial)

    assertEquals("data_saver", preferences.getString("stream_quality_v1", null))
    assertFalse(preferences.getBoolean("stream_audio_enabled_v1", true))
    assertEquals(initial, StreamSettingsStore(preferences).load())

    val updated = StreamSettings(StreamQuality.SMOOTH, audioEnabled = true)
    store.save(updated)

    assertEquals(updated, StreamSettingsStore(preferences).load())
  }

  @Test
  fun originalQualityRoundTripsWithItsStablePreferenceValue() {
    val preferences = TestPreferences()
    val original = StreamSettings(StreamQuality.ORIGINAL, audioEnabled = false)
    StreamSettingsStore(preferences).save(original)

    assertEquals("original", preferences.getString("stream_quality_v1", null))
    assertEquals(original, StreamSettingsStore(preferences).load())
  }

  @Test
  fun textClearQualityRoundTripsWithItsStablePreferenceValue() {
    val preferences = TestPreferences()
    val textClear = StreamSettings(StreamQuality.TEXT_CLEAR, audioEnabled = true)
    StreamSettingsStore(preferences).save(textClear)

    assertEquals("text_clear", preferences.getString("stream_quality_v1", null))
    assertEquals(textClear, StreamSettingsStore(preferences).load())
  }

  @Test
  fun autoQualityRoundTripsWithItsStablePreferenceValue() {
    val preferences = TestPreferences()
    val auto = StreamSettings(StreamQuality.AUTO, audioEnabled = true)
    StreamSettingsStore(preferences).save(auto)

    assertEquals("auto", preferences.getString("stream_quality_v1", null))
    assertEquals(auto, StreamSettingsStore(preferences).load())
  }

  @Test
  fun unknownQualityFallsBackToClearAndKeepsTheSavedAudioChoice() {
    val preferences = TestPreferences()
    preferences.edit()
      .putString("stream_quality_v1", "future_preset")
      .putBoolean("stream_audio_enabled_v1", false)
      .apply()

    assertEquals(StreamSettings(StreamQuality.CLEAR, audioEnabled = false), StreamSettingsStore(preferences).load())
  }

  internal class TestPreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()

    override fun getString(key: String, defValue: String?): String? = values[key] as String? ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as Boolean? ?: defValue
    override fun getAll() = values.toMap()
    override fun contains(key: String) = key in values
    override fun getStringSet(key: String, defValues: MutableSet<String>?) = unsupported()
    override fun getInt(key: String, defValue: Int) = unsupported()
    override fun getLong(key: String, defValue: Long) = unsupported()
    override fun getFloat(key: String, defValue: Float) = unsupported()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = unsupported()
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) = unsupported()

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
      private val updates = mutableMapOf<String, Any?>()

      override fun putString(key: String, value: String?) = apply { updates[key] = value }
      override fun putBoolean(key: String, value: Boolean) = apply { updates[key] = value }
      override fun apply() {
        values.putAll(updates)
      }
      override fun putStringSet(key: String, values: MutableSet<String>?) = unsupported()
      override fun putInt(key: String, value: Int) = unsupported()
      override fun putLong(key: String, value: Long) = unsupported()
      override fun putFloat(key: String, value: Float) = unsupported()
      override fun remove(key: String) = unsupported()
      override fun clear() = unsupported()
      override fun commit() = unsupported()
    }

    private fun unsupported(): Nothing = throw UnsupportedOperationException()
  }
}
