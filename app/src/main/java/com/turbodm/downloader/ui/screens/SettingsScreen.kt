package com.turbodm.downloader.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.turbodm.downloader.data.AppSettings

@Composable
fun SettingsScreen(
    settings: AppSettings,
    activeAdBlockRules: Int = 0,
    isUpdatingAdBlock: Boolean = false,
    onUpdateAdBlockLists: () -> Unit = {},
    onUpdate: ((AppSettings) -> AppSettings) -> Unit,
    onClearCompleted: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Text(
            "Settings",
            style = MaterialTheme.typography.titleLarge,
            fontWeight = FontWeight.ExtraBold
        )

        SettingsSection("Multi-Part Download Engine") {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Default split parts (connections per file)", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(
                    "Higher counts split files into more parallel byte ranges for maximum speed.",
                    fontSize = 11.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 2, 4, 8, 16).forEach { count ->
                        FilterChip(
                            selected = settings.defaultConnections == count,
                            onClick = { onUpdate { it.copy(defaultConnections = count) } },
                            label = { Text("$count", fontFamily = FontFamily.Monospace) }
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Max simultaneous downloads", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(1, 2, 3, 4, 5).forEach { count ->
                        FilterChip(
                            selected = settings.maxConcurrentDownloads == count,
                            onClick = { onUpdate { it.copy(maxConcurrentDownloads = count) } },
                            label = { Text("$count", fontFamily = FontFamily.Monospace) }
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Global speed limit", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(0 to "Max", 512 to "512K", 1024 to "1M", 2048 to "2M", 5120 to "5M").forEach { (kbps, label) ->
                        FilterChip(
                            selected = settings.globalSpeedLimitKbps == kbps,
                            onClick = { onUpdate { it.copy(globalSpeedLimitKbps = kbps) } },
                            label = { Text(label, fontSize = 11.sp, fontFamily = FontFamily.Monospace) }
                        )
                    }
                }
            }

            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))

            SwitchRow(
                title = "Download on Wi-Fi only",
                subtitle = "Hold queued downloads when on mobile data",
                checked = settings.wifiOnly,
                onCheckedChange = { checked -> onUpdate { it.copy(wifiOnly = checked) } }
            )
        }

        SettingsSection("Browser, Ad Shield & Universal Grabber") {
            SwitchRow(
                title = "Block ads & trackers",
                subtitle = "Remove banner ads, ad networks, video ads & cosmetic clutter",
                checked = settings.adBlockEnabled,
                onCheckedChange = { checked -> onUpdate { it.copy(adBlockEnabled = checked) } }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
            SwitchRow(
                title = "Block click-ads & pop-unders",
                subtitle = "Stop window.open, synthetic <a>.click() & overlay traps",
                checked = settings.popupBlockEnabled,
                onCheckedChange = { checked -> onUpdate { it.copy(popupBlockEnabled = checked) } }
            )
            OutlinedButton(
                onClick = onUpdateAdBlockLists,
                enabled = !isUpdatingAdBlock,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    if (isUpdatingAdBlock) "Updating EasyList / uBO rules..."
                    else "Update AdBlock Lists ($activeAdBlockRules rules active)"
                )
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
            SwitchRow(
                title = "Auto-detect videos & all downloads",
                subtitle = "Sniff videos, HLS, audio, APKs/EXEs, PDFs/docs & archives",
                checked = settings.autoSniffer,
                onCheckedChange = { checked -> onUpdate { it.copy(autoSniffer = checked) } }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Default search engine", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    com.turbodm.downloader.data.SearchEngine.entries.forEach { engine ->
                        FilterChip(
                            selected = settings.searchEngine == engine,
                            onClick = { onUpdate { it.copy(searchEngine = engine) } },
                            label = { Text(engine.label, fontSize = 11.sp) }
                        )
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
            SwitchRow(
                title = "Desktop mode browser",
                subtitle = "Request desktop pages when browsing websites",
                checked = settings.desktopMode,
                onCheckedChange = { checked -> onUpdate { it.copy(desktopMode = checked) } }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
            SwitchRow(
                title = "Clipboard URL detection",
                subtitle = "Offer to add copied HTTP/HTTPS links when opening TurboDM",
                checked = settings.clipboardDetection,
                onCheckedChange = { checked -> onUpdate { it.copy(clipboardDetection = checked) } }
            )
        }

        SettingsSection("Appearance & Storage") {
            SwitchRow(
                title = "Dark theme",
                subtitle = "High-contrast slate navy interface",
                checked = settings.darkTheme,
                onCheckedChange = { checked -> onUpdate { it.copy(darkTheme = checked) } }
            )
            HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.3f))
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("Completed files location", fontSize = 13.sp, fontWeight = FontWeight.Medium)
                Text(
                    "Downloads/TurboDM (exported to public Downloads)",
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(4.dp))
            OutlinedButton(onClick = onClearCompleted, modifier = Modifier.fillMaxWidth()) {
                Text("Clear Completed Download History")
            }
        }
    }
}

@Composable
private fun SettingsSection(
    title: String,
    content: @Composable () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surface,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text(
                title,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            content()
        }
    }
}

@Composable
private fun SwitchRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
