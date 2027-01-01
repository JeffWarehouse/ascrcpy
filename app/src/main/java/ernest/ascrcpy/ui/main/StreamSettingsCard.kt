package ernest.ascrcpy.ui.main

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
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
    shape = MaterialTheme.shapes.large,
    colors = CardDefaults.cardColors(
      containerColor = MaterialTheme.colorScheme.surface,
      contentColor = MaterialTheme.colorScheme.onSurface,
    ),
    border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
    elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
  ) {
    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
      Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
          stringResource(R.string.stream_settings_title),
          style = MaterialTheme.typography.titleLarge,
          fontWeight = FontWeight.SemiBold,
        )
        Text(
          stringResource(R.string.stream_settings_next_session),
          style = MaterialTheme.typography.bodySmall,
          color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
      }
      Column(
        modifier = Modifier.selectableGroup(),
        verticalArrangement = Arrangement.spacedBy(8.dp),
      ) {
        StreamQuality.entries.chunked(2).forEach { rowQualities ->
          Row(
            modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Max),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
          ) {
            rowQualities.forEach { quality ->
              val selected = settings.quality == quality
              Surface(
                modifier = Modifier
                  .weight(1f)
                  .fillMaxHeight()
                  .heightIn(min = 72.dp)
                  .clip(MaterialTheme.shapes.medium)
                  .selectable(selected, role = Role.RadioButton, onClick = { onQualityChange(quality) }),
                shape = MaterialTheme.shapes.medium,
                color = if (selected) {
                  MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                } else {
                  MaterialTheme.colorScheme.surfaceVariant
                },
                border = BorderStroke(
                  width = if (selected) 1.5.dp else 0.5.dp,
                  color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                ),
              ) {
                Column(
                  modifier = Modifier.padding(12.dp),
                  verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                  Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                  ) {
                    Text(
                      stringResource(when (quality) {
                        StreamQuality.AUTO -> R.string.stream_quality_auto
                        StreamQuality.SMOOTH -> R.string.stream_quality_smooth
                        StreamQuality.CLEAR -> R.string.stream_quality_clear
                        StreamQuality.DATA_SAVER -> R.string.stream_quality_data_saver
                        StreamQuality.ORIGINAL -> R.string.stream_quality_original
                        StreamQuality.TEXT_CLEAR -> R.string.stream_quality_text_clear
                      }),
                      style = MaterialTheme.typography.titleSmall,
                      fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                      color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                    )
                    SelectionDot(selected = selected)
                  }
                  Text(
                    when (quality) {
                      StreamQuality.AUTO -> stringResource(R.string.stream_quality_auto_details)
                      StreamQuality.ORIGINAL -> stringResource(R.string.stream_quality_original_details)
                      else -> stringResource(
                        R.string.stream_quality_details,
                        quality.config.maxSize,
                        quality.config.videoBitRate / 1_000_000,
                        quality.config.maxFps,
                      )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                  )
                }
              }
            }
          }
        }
      }
      Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceVariant,
        border = BorderStroke(0.5.dp, MaterialTheme.colorScheme.outlineVariant),
      ) {
        Column {
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 52.dp)
              .toggleable(settings.audioEnabled, role = Role.Switch, onValueChange = onAudioChange)
              .padding(horizontal = 14.dp, vertical = 10.dp),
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
          HorizontalDivider(
            modifier = Modifier.padding(horizontal = 14.dp),
            color = MaterialTheme.colorScheme.outlineVariant,
          )
          Row(
            modifier = Modifier
              .fillMaxWidth()
              .heightIn(min = 52.dp)
              .toggleable(settings.udpGatewayEnabled, role = Role.Switch, onValueChange = onUdpGatewayChange)
              .padding(horizontal = 14.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.CenterVertically,
          ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
              Text(stringResource(R.string.udp_gateway_title), style = MaterialTheme.typography.bodyLarge)
              Text(
                stringResource(R.string.udp_gateway_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
              )
            }
            Switch(checked = settings.udpGatewayEnabled, onCheckedChange = null)
          }
        }
      }
    }
  }
}

@Composable
private fun SelectionDot(selected: Boolean) {
  Box(
    modifier = Modifier
      .size(16.dp)
      .clip(CircleShape)
      .border(
        width = if (selected) 5.dp else 1.5.dp,
        color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
        shape = CircleShape,
      )
      .background(MaterialTheme.colorScheme.surface, CircleShape),
  )
}
