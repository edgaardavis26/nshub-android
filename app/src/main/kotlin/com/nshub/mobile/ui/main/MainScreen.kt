package com.nshub.mobile.ui.main

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nshub.mobile.BuildConfig
import com.nshub.mobile.config.CombatPreset
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.MissionGrade
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.updater.UpdateUiState

@Composable
fun MainScreen(
    viewModel: MainScreenViewModel,
    onRequestOverlayPermission: () -> Unit,
    onRequestAccessibilityPermission: () -> Unit,
    onStartOverlayService: () -> Unit,
    onStopOverlayService: () -> Unit,
) {
    val cfg by viewModel.config.collectAsStateWithLifecycle()
    val overlayOk by viewModel.overlayGranted.collectAsStateWithLifecycle()
    val accOk by viewModel.accessibilityConnected.collectAsStateWithLifecycle()
    val runtime by viewModel.runtimeState.collectAsStateWithLifecycle()
    val updateState by viewModel.updateState.collectAsStateWithLifecycle()

    var missionMenuOpen by remember { mutableStateOf(false) }
    var presetMenuOpen by remember { mutableStateOf(false) }
    var customTitleText by remember(cfg.customMissionTitle) { mutableStateOf(cfg.customMissionTitle) }
    var customOrderText by remember(cfg.customSlotOrder) {
        mutableStateOf(cfg.customSlotOrder.joinToString(", "))
    }

    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Header
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "⚡ NSHUB Mobile v${BuildConfig.VERSION_NAME}",
                        fontSize = 20.sp,
                        fontWeight = FontWeight.ExtraBold,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        text = "Bot Ninja Saga Mandiri di Android (Tanpa PC & Tanpa Root)",
                        fontSize = 11.5.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                OutlinedButton(
                    onClick = { viewModel.checkForUpdates() },
                    enabled = updateState !is UpdateUiState.Checking && updateState !is UpdateUiState.Downloading,
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text(
                        text = if (updateState is UpdateUiState.Checking) "Cek..." else "🔄 Update",
                        fontSize = 12.sp,
                    )
                }
            }

            // In-App GitHub Updater Banner (appears when checking/available/downloading/up-to-date/error)
            when (val u = updateState) {
                is UpdateUiState.UpToDate -> {
                    Text(
                        text = "✓ Sudah versi terbaru (v${u.currentVersion})",
                        fontSize = 12.sp,
                        color = Color(0xFF10B981),
                    )
                }
                is UpdateUiState.Available -> {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF0F2937)),
                        border = BorderStroke(1.dp, Color(0xFF38BDF8)),
                        shape = RoundedCornerShape(12.dp),
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(
                                text = "🚀 Update Tersedia: ${u.release.tagName}",
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF38BDF8),
                                fontSize = 13.5.sp,
                            )
                            Text(
                                text = u.release.changelog.take(220),
                                fontSize = 11.5.sp,
                                color = Color(0xFFCBD5E1),
                            )
                            Button(
                                onClick = { viewModel.downloadAndInstallUpdate(u.release) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(10.dp),
                            ) {
                                Text("⬇ Download & Install ${u.release.tagName}", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
                is UpdateUiState.Downloading -> {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text(
                            text = "Mengunduh ${u.release.tagName}... ${u.progressPercent}%",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        LinearProgressIndicator(
                            progress = { u.progressPercent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                is UpdateUiState.ReadyToInstall -> {
                    Button(
                        onClick = { viewModel.installDownloadedApk() },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text("📦 Pasang Update ${u.tagName} Sekarang", fontWeight = FontWeight.Bold)
                    }
                }
                is UpdateUiState.Error -> {
                    Text(text = "⚠ ${u.message}", fontSize = 11.5.sp, color = Color(0xFFF59E0B))
                }
                else -> Unit
            }

            // Live Telemetry Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(
                    1.dp,
                    if (runtime.running) Color(0xFF10B981) else Color(0xFF334155),
                ),
                shape = RoundedCornerShape(14.dp),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = when {
                                runtime.running -> "● BERJALAN"
                                runtime.overlayActive -> "● OVERLAY SIAP (JEDA)"
                                else -> "○ NONAKTIF"
                            },
                            fontWeight = FontWeight.Bold,
                            fontSize = 13.sp,
                            color = when {
                                runtime.running -> Color(0xFF10B981)
                                runtime.overlayActive -> Color(0xFFF59E0B)
                                else -> MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                        Text(
                            text = "Viewport: ${runtime.metrics.viewportSummary}",
                            fontSize = 11.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Text(
                        text = runtime.metrics.lastAction,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        StatBadge("Misi", "${runtime.metrics.runsCompleted}")
                        StatBadge("Terakhir", formatDuration(runtime.metrics.lastRunSeconds))
                        StatBadge("Rata-rata", formatDuration(runtime.metrics.avgRunSeconds))
                        StatBadge(
                            "XP/Jam",
                            if (runtime.metrics.xpPerHour > 0) "${runtime.metrics.xpPerHour / 1000}k" else "--",
                        )
                    }
                }
            }

            // Permissions Checklist
            SectionCard("1. Izin Wajib (Sekali Setup)") {
                PermissionRow(
                    title = "Tampil di Atas Aplikasi (Floating HUD)",
                    granted = overlayOk,
                    onClick = onRequestOverlayPermission,
                )
                Spacer(Modifier.height(8.dp))
                PermissionRow(
                    title = "Accessibility Auto-Tap (NSHUB Mobile)",
                    granted = accOk,
                    onClick = onRequestAccessibilityPermission,
                )
            }

            // Mission & Combat Config
            SectionCard("2. Misi & Strategi Battle") {
                Text("Target Misi", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                Box {
                    OutlinedButton(
                        onClick = { missionMenuOpen = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(cfg.missionMode.label, modifier = Modifier.weight(1f))
                        Text("▼")
                    }
                    DropdownMenu(expanded = missionMenuOpen, onDismissRequest = { missionMenuOpen = false }) {
                        MissionMode.entries.forEach { mode ->
                            DropdownMenuItem(
                                text = { Text(mode.label) },
                                onClick = {
                                    viewModel.setMissionMode(mode)
                                    missionMenuOpen = false
                                },
                            )
                        }
                    }
                }

                if (cfg.missionMode == MissionMode.CUSTOM_MISSION) {
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(
                            MissionGrade.GRADE_S,
                            MissionGrade.GRADE_A,
                            MissionGrade.GRADE_B,
                            MissionGrade.GRADE_C,
                        ).forEach { g ->
                            val active = cfg.customMissionGrade == g
                            OutlinedButton(
                                onClick = { viewModel.setCustomMissionGrade(g) },
                                shape = RoundedCornerShape(8.dp),
                                colors = if (active) {
                                    ButtonDefaults.outlinedButtonColors(
                                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
                                    )
                                } else {
                                    ButtonDefaults.outlinedButtonColors()
                                },
                            ) {
                                Text(g.label, fontSize = 11.5.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = customTitleText,
                        onValueChange = {
                            customTitleText = it
                            viewModel.setCustomMissionTitle(it)
                        },
                        label = { Text("Judul Misi (misal: Another TP Scroll)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(Modifier.height(10.dp))
                Text("Preset Serangan", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                Box {
                    OutlinedButton(
                        onClick = { presetMenuOpen = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(cfg.combatPreset.label, modifier = Modifier.weight(1f))
                        Text("▼")
                    }
                    DropdownMenu(expanded = presetMenuOpen, onDismissRequest = { presetMenuOpen = false }) {
                        CombatPreset.entries.forEach { p ->
                            DropdownMenuItem(
                                text = {
                                    Column {
                                        Text(p.label, fontWeight = FontWeight.SemiBold)
                                        Text(p.description, fontSize = 11.sp, color = Color.Gray)
                                    }
                                },
                                onClick = {
                                    viewModel.setCombatPreset(p)
                                    presetMenuOpen = false
                                },
                            )
                        }
                    }
                }
                Spacer(Modifier.height(4.dp))
                Text(
                    text = cfg.combatPreset.description,
                    fontSize = 11.5.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                if (cfg.combatPreset == CombatPreset.CUSTOM_ORDER) {
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = customOrderText,
                        onValueChange = {
                            customOrderText = it
                            viewModel.setCustomSlotOrder(it)
                        },
                        label = { Text("Urutan Slot (B1..B8, ATTACK, CHARGE)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (cfg.combatPreset == CombatPreset.DEFAULT_FAST || cfg.combatPreset == CombatPreset.CUSTOM_ORDER) {
                    Spacer(Modifier.height(8.dp))
                    ToggleRow("Auto-Charge saat CP rendah", cfg.allowCharge) { viewModel.setAllowCharge(it) }
                    if (cfg.allowCharge) {
                        Text(
                            text = "Charge jika CP di bawah ${cfg.chargeBelowCpPercent}%",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Slider(
                            value = cfg.chargeBelowCpPercent.toFloat(),
                            onValueChange = { viewModel.setChargeThreshold(it.toInt()) },
                            valueRange = 5f..60f,
                        )
                    }
                }
            }

            // Display & Battery Settings
            SectionCard("3. Layar Game & Hemat Baterai") {
                DisplayAspectMode.entries.forEach { mode ->
                    val selected = cfg.aspectMode == mode
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { viewModel.setAspectMode(mode) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (selected) "◉" else "○",
                            color = if (selected) MaterialTheme.colorScheme.primary else Color.Gray,
                            fontSize = 16.sp,
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = mode.label,
                            fontSize = 13.sp,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        )
                    }
                }
                Spacer(Modifier.height(6.dp))
                ToggleRow("Layar Tetap Menyala (Keep Screen On)", cfg.keepScreenOn) {
                    viewModel.setKeepScreenOn(it)
                }
                ToggleRow("Redupkan Layar Saat Farming (Hemat Baterai)", cfg.dimScreenWhileRunning) {
                    viewModel.setDimScreen(it)
                }
            }

            // Primary Launch / Stop Buttons
            val ready = overlayOk && accOk
            if (!runtime.overlayActive) {
                Button(
                    onClick = onStartOverlayService,
                    enabled = ready,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFF10B981),
                        contentColor = Color.White,
                    ),
                ) {
                    Text(
                        text = if (ready) "▶ Buka Floating HUD & Mulai" else "Lengkapi 2 Izin di Atas Dulu",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            } else {
                Button(
                    onClick = onStopOverlayService,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(50.dp),
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = Color(0xFFDC2626),
                        contentColor = Color.White,
                    ),
                ) {
                    Text("⏹ Tutup Floating HUD & Hentikan Bot", fontSize = 15.sp, fontWeight = FontWeight.Bold)
                }
            }

            Text(
                text = "Tips: Setelah menekan tombol hijau & memberi izin rekam layar, langsung buka aplikasi Ninja Saga dalam mode Mobile (ada blackbar kiri/kanan), lalu tekan ▶ Mulai pada panel NSHUB kecil di pojok kiri atas.",
                fontSize = 11.5.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SectionCard(title: String, content: @Composable () -> Unit) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, Color(0xFF1E293B)),
        shape = RoundedCornerShape(14.dp),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Text(
                text = title,
                fontSize = 13.5.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(10.dp))
            content()
        }
    }
}

@Composable
private fun PermissionRow(title: String, granted: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(Color(0xFF1E293B), RoundedCornerShape(10.dp))
            .clickable { onClick() }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = title, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(8.dp))
        Text(
            text = if (granted) "✓ Aktif" else "Aktifkan →",
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
            color = if (granted) Color(0xFF10B981) else Color(0xFFF59E0B),
        )
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(text = label, fontSize = 13.sp, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}

@Composable
private fun StatBadge(label: String, value: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        Text(label, fontSize = 10.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text(value, fontSize = 14.sp, fontWeight = FontWeight.Bold, color = Color.White)
    }
}

private fun formatDuration(sec: Double?): String {
    if (sec == null || sec <= 0.0) return "--"
    val total = sec.toInt()
    val m = total / 60
    val s = total % 60
    return if (m > 0) "${m}m ${"%02d".format(s)}d" else "${s}d"
}
