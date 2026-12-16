package ernest.ascrcpy.ui.main

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import ernest.ascrcpy.R

@Composable
internal fun StreamSettingsCard(
  settings: StreamSettings,
  onQualityChange: (StreamQuality) -> Unit,
  onAudioChange: (Boolean) -> Unit,
  onUdpGatewayChange: (Boolean) -> Unit,
) {
  Card(
    modifier = Modifier.fillMaxWidth(),
    shape = MaterialTheme.shapes.medium,
    colors = CardDefaults.cardColors(
      containerColor = MaterialTheme.colorScheme.surface,
      contentColor = MaterialTheme.colorScheme.onSurface,
    ),
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Text(stringResource(R.string.stream_settings_title), style = MaterialTheme.typography.titleLarge)
      Text(
        stringResource(R.string.stream_settings_next_session),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
      )
      Column(Modifier.selectableGroup()) {
        StreamQuality.entries.forEach { quality ->
          val selected = settings.quality == quality
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 48.dp)
              .selectable(selected, role = Role.RadioButton, onClick = { onQualityChange(quality) })
              .padding(vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            RadioButton(selected = selected, onClick = null)
            Column(Modifier.weight(1f)) {
              Text(
                stringResource(when (quality) {
                  StreamQuality.SMOOTH -> R.string.stream_quality_smooth
                  StreamQuality.CLEAR -> R.string.stream_quality_clear
                  StreamQuality.DATA_SAVER -> R.string.stream_quality_data_saver
                  StreamQuality.ORIGINAL -> R.string.stream_quality_original
                }),
                style = MaterialTheme.typography.bodyLarge,
              )
              Text(
                if (quality == StreamQuality.ORIGINAL) {
                  stringResource(R.string.stream_quality_original_details)
                } else {
                  stringResource(
                    R.string.stream_quality_details,
                    quality.config.maxSize,
                    quality.config.videoBitRate / 1_000_000,
                    quality.config.maxFps,
                  )
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
          }
        }
      }
      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = 48.dp)
          .toggleable(settings.audioEnabled, role = Role.Switch, onValueChange = onAudioChange),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Text(
          stringResource(R.string.stream_audio_title),
          modifier = Modifier.weight(1f),
          style = MaterialTheme.typography.bodyLarge,
        )
        Switch(checked = settings.audioEnabled, onCheckedChange = null)
      }
      HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
      Row(
        modifier = Modifier
          .fillMaxWidth()
          .heightIn(min = 48.dp)
          .toggleable(settings.udpGatewayEnabled, role = Role.Switch, onValueChange = onUdpGatewayChange),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
      ) {
        Column(Modifier.weight(1f)) {
          Text(stringResource(R.string.udp_gateway_title), style = MaterialTheme.typography.bodyLarge)
          Text(
            stringResource(R.string.udp_gateway_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
          )
        }
        Switch(checked = settings.udpGatewayEnabled, onCheckedChange = null)
      }
    }
  }
}
