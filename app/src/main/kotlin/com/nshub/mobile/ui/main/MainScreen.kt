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
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.nshub.mobile.BuildConfig
import com.nshub.mobile.config.ChargeCombatScope
import com.nshub.mobile.config.CombatPreset
import com.nshub.mobile.config.DisplayAspectMode
import com.nshub.mobile.config.EnemyTargetPriority
import com.nshub.mobile.config.EudemonMonster
import com.nshub.mobile.config.MissionGrade
import com.nshub.mobile.config.MissionMode
import com.nshub.mobile.config.RecruitMode
import com.nshub.mobile.engine.CombatScriptEngine
import com.nshub.mobile.engine.XpProgressTracker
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
    val discordStatus by viewModel.discordTestStatus.collectAsStateWithLifecycle()

    var missionMenuOpen by remember { mutableStateOf(false) }
    var eudemonMenuOpen by remember { mutableStateOf(false) }
    var presetMenuOpen by remember { mutableStateOf(false) }
    var targetPriorityMenuOpen by remember { mutableStateOf(false) }
    var chargeScopeMenuOpen by remember { mutableStateOf(false) }

    var customTitleText by remember(cfg.customMissionTitle) { mutableStateOf(cfg.customMissionTitle) }
    var scriptEditorText by remember(cfg.combatScriptText) { mutableStateOf(cfg.combatScriptText) }
    var customOrderText by remember(cfg.customSlotOrder) { mutableStateOf(cfg.customSlotOrder.joinToString(", ")) }
    var customWave12Text by remember(cfg.customWave12Order) { mutableStateOf(cfg.customWave12Order.joinToString(", ")) }
    var recruitNamesText by remember(cfg.recruitFriendNames) { mutableStateOf(cfg.recruitFriendNames) }
    var targetLevelText by remember(cfg.targetLevel) { mutableStateOf(if (cfg.targetLevel > 0) cfg.targetLevel.toString() else "") }
    var targetRunsText by remember(cfg.targetRuns) { mutableStateOf(if (cfg.targetRuns > 0) cfg.targetRuns.toString() else "") }
    var fleetRunsText by remember(cfg.fleetRunsPerChar) { mutableStateOf(cfg.fleetRunsPerChar.toString()) }
    var webhookText by remember(cfg.discordWebhookUrl) { mutableStateOf(cfg.discordWebhookUrl) }
    var botTokenText by remember(cfg.discordBotToken) { mutableStateOf(cfg.discordBotToken) }
    var channelIdText by remember(cfg.discordChannelId) { mutableStateOf(cfg.discordChannelId) }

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

            // In-App GitHub Updater Banner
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

            // Live Telemetry Card (including Live Level, XP Bar, Target ETA & Team Count)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                border = BorderStroke(
                    1.dp,
                    if (runtime.running) Color(0xFF10B981) else Color(0xFF334155),
                ),
                shape = RoundedCornerShape(14.dp),
            ) {
                val xp = runtime.metrics.xpProgress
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
                        val teamBadge = runtime.metrics.teamCount?.let { "👥 $it/${runtime.metrics.teamMax} · " } ?: ""
                        val scanBadge = if (runtime.metrics.lastScanMs > 0) "⚡ ${runtime.metrics.lastScanMs}ms · " else ""
                        Text(
                            text = "$scanBadge$teamBadge${runtime.metrics.viewportSummary}",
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

                    if (xp.currentLevel != null) {
                        val pct = xp.xpPercent ?: 0f
                        val curStr = xp.currentXp?.let { XpProgressTracker.formatCompactXp(it) } ?: "?"
                        val maxStr = xp.maxXp?.let { XpProgressTracker.formatCompactXp(it) } ?: "?"
                        val etaPart = xp.targetLevel?.let { tl ->
                            val r = xp.runsRemainingToTarget?.let { "~${it} run" } ?: ""
                            val t = XpProgressTracker.formatDurationShort(xp.etaSeconds)
                            " → Lv $tl ($r · $t)"
                        } ?: ""
                        Text(
                            text = "Lv ${xp.currentLevel} · $curStr / $maxStr (${String.format("%.1f%%", pct)})$etaPart",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFF34D399),
                        )
                        LinearProgressIndicator(
                            progress = { (pct / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp),
                            color = Color(0xFF10B981),
                            trackColor = Color(0xFF1E293B),
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        StatBadge("Misi", "${runtime.metrics.runsCompleted}")
                        StatBadge("Terakhir", XpProgressTracker.formatDurationShort(runtime.metrics.lastRunSeconds))
                        StatBadge("Rata-rata", XpProgressTracker.formatDurationShort(runtime.metrics.avgRunSeconds))
                        StatBadge(
                            "XP/Jam",
                            if (runtime.metrics.xpPerHour > 0) XpProgressTracker.formatCompactXp(runtime.metrics.xpPerHour.toLong()) else "--",
                        )
                    }
                    if (runtime.roiTopProfiles.isNotEmpty()) {
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "📈 Top ROI: ${runtime.roiTopProfiles.first().profileKey} (${XpProgressTracker.formatDurationShort(runtime.roiTopProfiles.first().avgSeconds)} · ${XpProgressTracker.formatCompactXp(runtime.roiTopProfiles.first().xpPerHour.toLong())}/j)",
                            fontSize = 11.sp,
                            color = Color(0xFF38BDF8),
                        )
                    }
                }
            }

            // 1. Permissions Checklist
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

            // 2. Mission, Combat Preset & Smart Enemy Targeting
            SectionCard("2. Misi, Strategi Battle & Targeting") {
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

                if (cfg.missionMode == MissionMode.EUDEMON_GARDEN) {
                    Spacer(Modifier.height(8.dp))
                    Text("Target Boss Eudemon", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Box {
                        OutlinedButton(
                            onClick = { eudemonMenuOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text(cfg.eudemonMonster.label, modifier = Modifier.weight(1f))
                            Text("▼")
                        }
                        DropdownMenu(expanded = eudemonMenuOpen, onDismissRequest = { eudemonMenuOpen = false }) {
                            EudemonMonster.entries.forEach { m ->
                                DropdownMenuItem(
                                    text = { Text(m.label) },
                                    onClick = {
                                        viewModel.setEudemonMonster(m)
                                        eudemonMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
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
                        value = customWave12Text,
                        onValueChange = {
                            customWave12Text = it
                            viewModel.setCustomWave12Order(it)
                        },
                        label = { Text("Rotasi Combat 1–2 (B1..B8, T1..T8, TALENT, ATTACK)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = customOrderText,
                        onValueChange = {
                            customOrderText = it
                            viewModel.setCustomSlotOrder(it)
                        },
                        label = { Text("Rotasi Combat 3+ / Boss (B1..B8, T1..T8, TALENT, ATTACK)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (cfg.combatPreset == CombatPreset.MARKDOWN_SCRIPT) {
                    Spacer(Modifier.height(8.dp))
                    Text("Muat Template Script PC:", fontSize = 11.5.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        CombatScriptEngine.PRESET_SCRIPTS.entries.take(3).forEach { (name, body) ->
                            OutlinedButton(
                                onClick = {
                                    scriptEditorText = body
                                    viewModel.setCombatScriptText(body)
                                },
                                shape = RoundedCornerShape(8.dp),
                            ) {
                                Text(name.take(12), fontSize = 10.5.sp)
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = scriptEditorText,
                        onValueChange = {
                            scriptEditorText = it
                            viewModel.setCombatScriptText(it)
                        },
                        label = { Text("Aturan Bahasa Natural (.md)") },
                        minLines = 5,
                        maxLines = 9,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                // Enemy Priority Targeting
                Spacer(Modifier.height(10.dp))
                Text("Prioritas Target Musuh", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Spacer(Modifier.height(4.dp))
                Box {
                    OutlinedButton(
                        onClick = { targetPriorityMenuOpen = true },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(10.dp),
                    ) {
                        Text(cfg.enemyTargetPriority.label, modifier = Modifier.weight(1f), fontSize = 12.5.sp)
                        Text("▼")
                    }
                    DropdownMenu(expanded = targetPriorityMenuOpen, onDismissRequest = { targetPriorityMenuOpen = false }) {
                        EnemyTargetPriority.entries.forEach { tp ->
                            DropdownMenuItem(
                                text = { Text(tp.label, fontSize = 12.5.sp) },
                                onClick = {
                                    viewModel.setEnemyTargetPriority(tp)
                                    targetPriorityMenuOpen = false
                                },
                            )
                        }
                    }
                }

                // Finisher Basic Attack Threshold
                Spacer(Modifier.height(8.dp))
                Text(
                    text = if (cfg.finisherAttackHpPercent > 0) {
                        "Finisher Attack biasa jika HP musuh ≤ ${cfg.finisherAttackHpPercent}% (hemat CP & animasi)"
                    } else {
                        "Finisher Attack biasa: Nonaktif"
                    },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = cfg.finisherAttackHpPercent.toFloat(),
                    onValueChange = { viewModel.setFinisherAttackHpPercent(it.toInt()) },
                    valueRange = 0f..40f,
                )

                // Per-Combat Auto-Charge Controls
                ToggleRow("Auto-Charge saat CP rendah", cfg.allowCharge) { viewModel.setAllowCharge(it) }
                if (cfg.allowCharge) {
                    Spacer(Modifier.height(4.dp))
                    Box {
                        OutlinedButton(
                            onClick = { chargeScopeMenuOpen = true },
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(10.dp),
                        ) {
                            Text("Scope Charge: ${cfg.chargeCombatScope.label}", modifier = Modifier.weight(1f), fontSize = 12.5.sp)
                            Text("▼")
                        }
                        DropdownMenu(expanded = chargeScopeMenuOpen, onDismissRequest = { chargeScopeMenuOpen = false }) {
                            ChargeCombatScope.entries.forEach { sc ->
                                DropdownMenuItem(
                                    text = { Text(sc.label) },
                                    onClick = {
                                        viewModel.setChargeCombatScope(sc)
                                        chargeScopeMenuOpen = false
                                    },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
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

            // 3. Auto-Recruit 2 Friends (0/2 -> 2/2)
            SectionCard("3. Auto-Recruit Teman (0/2 → 2/2)") {
                ToggleRow("Aktifkan Auto-Recruit sebelum masuk misi", cfg.autoRecruitFriends) {
                    viewModel.setAutoRecruitFriends(it)
                }
                if (cfg.autoRecruitFriends) {
                    Spacer(Modifier.height(6.dp))
                    RecruitMode.entries.forEach { rm ->
                        val sel = cfg.recruitMode == rm
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { viewModel.setRecruitMode(rm) }
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(if (sel) "◉" else "○", color = if (sel) MaterialTheme.colorScheme.primary else Color.Gray)
                            Spacer(Modifier.width(8.dp))
                            Text(rm.label, fontSize = 12.5.sp)
                        }
                    }
                    if (cfg.recruitMode == RecruitMode.MANUAL) {
                        Spacer(Modifier.height(6.dp))
                        OutlinedTextField(
                            value = recruitNamesText,
                            onValueChange = {
                                recruitNamesText = it
                                viewModel.setRecruitFriendNames(it)
                            },
                            label = { Text("Nama Teman (pisahkan koma, misal: Wyz, emdiphi)") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Jumlah Teman:", fontSize = 12.5.sp, modifier = Modifier.weight(1f))
                        listOf(1, 2).forEach { cnt ->
                            val active = cfg.recruitTargetCount == cnt
                            OutlinedButton(
                                onClick = { viewModel.setRecruitTargetCount(cnt) },
                                shape = RoundedCornerShape(8.dp),
                                colors = if (active) {
                                    ButtonDefaults.outlinedButtonColors(
                                        containerColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.22f),
                                    )
                                } else {
                                    ButtonDefaults.outlinedButtonColors()
                                },
                            ) {
                                Text("$cnt/2", fontSize = 12.sp)
                            }
                        }
                    }
                }
            }

            // 4. Target Level, Auto-Reconnect & Anti-Stuck Watchdog
            SectionCard("4. Target Level & Auto-Reconnect Watchdog") {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = targetLevelText,
                        onValueChange = { raw ->
                            val digits = raw.filter { it.isDigit() }.take(3)
                            targetLevelText = digits
                            viewModel.setTargetLevel(digits.toIntOrNull() ?: 0)
                        },
                        label = { Text("Target Lv (0=Next)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = targetRunsText,
                        onValueChange = { raw ->
                            val digits = raw.filter { it.isDigit() }.take(4)
                            targetRunsText = digits
                            viewModel.setTargetRuns(digits.toIntOrNull() ?: 0)
                        },
                        label = { Text("Batas Run (0=∞)") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.weight(1f),
                    )
                }
                Spacer(Modifier.height(4.dp))
                ToggleRow("Berhenti otomatis saat capai Target Level", cfg.stopAtTargetLevel) {
                    viewModel.setStopAtTargetLevel(it)
                }
                ToggleRow("Auto-Claim Popup Harian Desa (Kage Gift/Spin)", cfg.autoClaimVillagePopups) {
                    viewModel.setAutoClaimVillagePopups(it)
                }
                ToggleRow("Auto-Reconnect & Watchdog Anti-Stuck", cfg.autoReconnectEnabled) {
                    viewModel.setAutoReconnectEnabled(it)
                }
                if (cfg.autoReconnectEnabled) {
                    Text(
                        text = "Batas idle/freeze Watchdog: ${cfg.stuckTimeoutSeconds} detik",
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Slider(
                        value = cfg.stuckTimeoutSeconds.toFloat(),
                        onValueChange = { viewModel.setStuckTimeoutSeconds(it.toInt()) },
                        valueRange = 25f..180f,
                    )
                    ToggleRow("Auto-Relaunch game jika freeze total", cfg.autoRelaunchOnFreeze) {
                        viewModel.setAutoRelaunchOnFreeze(it)
                    }
                }
                Spacer(Modifier.height(4.dp))
                ToggleRow("Fleet Mode (Auto-Ganti Slot Karakter)", cfg.fleetModeEnabled) {
                    viewModel.setFleetModeEnabled(it)
                }
                if (cfg.fleetModeEnabled) {
                    Spacer(Modifier.height(4.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Rotasi:", fontSize = 12.sp, modifier = Modifier.weight(1f))
                        (1..6).forEach { slot ->
                            val active = slot in cfg.fleetSlots
                            Box(
                                modifier = Modifier
                                    .background(
                                        if (active) Color(0xFF10B981).copy(alpha = 0.28f) else Color(0xFF1E293B),
                                        RoundedCornerShape(6.dp),
                                    )
                                    .clickable { viewModel.toggleFleetSlot(slot) }
                                    .padding(horizontal = 9.dp, vertical = 5.dp),
                            ) {
                                Text(
                                    text = "$slot",
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                    color = if (active) Color(0xFF34D399) else Color.Gray,
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = fleetRunsText,
                        onValueChange = { raw ->
                            val digits = raw.filter { it.isDigit() }.take(3)
                            fleetRunsText = digits
                            digits.toIntOrNull()?.let { viewModel.setFleetRunsPerChar(it) }
                        },
                        label = { Text("Ganti karakter tiap X misi selesai") },
                        singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                Spacer(Modifier.height(4.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Slot Char:", fontSize = 12.sp, modifier = Modifier.weight(1f))
                    (1..6).forEach { slot ->
                        val active = cfg.characterSlot == slot
                        Box(
                            modifier = Modifier
                                .background(
                                    if (active) MaterialTheme.colorScheme.primary.copy(alpha = 0.25f) else Color(0xFF1E293B),
                                    RoundedCornerShape(6.dp),
                                )
                                .clickable { viewModel.setCharacterSlot(slot) }
                                .padding(horizontal = 9.dp, vertical = 5.dp),
                        ) {
                            Text(
                                text = "$slot",
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                color = if (active) MaterialTheme.colorScheme.primary else Color.White,
                            )
                        }
                    }
                }
            }

            // 5. Discord Notifications & Remote Control
            SectionCard("5. Notifikasi & Remote Control Discord") {
                OutlinedTextField(
                    value = webhookText,
                    onValueChange = {
                        webhookText = it
                        viewModel.setDiscordWebhookUrl(it)
                    },
                    label = { Text("Discord Webhook URL") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    text = if (cfg.discordReportEveryRuns > 0) {
                        "Kirim laporan otomatis tiap ${cfg.discordReportEveryRuns} misi selesai"
                    } else {
                        "Laporan berkala per misi: Nonaktif"
                    },
                    fontSize = 12.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Slider(
                    value = cfg.discordReportEveryRuns.toFloat(),
                    onValueChange = { viewModel.setDiscordReportEveryRuns(it.toInt()) },
                    valueRange = 0f..50f,
                )
                ToggleRow("Kirim notif saat Level Up", cfg.discordNotifyLevelUp) {
                    viewModel.setDiscordNotifyLevelUp(it)
                }
                ToggleRow("Kirim peringatan saat Stuck / Reconnect", cfg.discordNotifyStuck) {
                    viewModel.setDiscordNotifyStuck(it)
                }
                ToggleRow("Lampirkan screenshot layar HP", cfg.discordIncludeScreenshot) {
                    viewModel.setDiscordIncludeScreenshot(it)
                }
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    onClick = { viewModel.testDiscordWebhook() },
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(10.dp),
                ) {
                    Text("🔔 Tes Kirim Discord Sekarang")
                }
                if (!discordStatus.isNullOrBlank()) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = discordStatus!!,
                        fontSize = 11.5.sp,
                        color = if (discordStatus!!.startsWith("✓")) Color(0xFF10B981) else Color(0xFFF59E0B),
                    )
                }

                Spacer(Modifier.height(8.dp))
                ToggleRow("Remote Control Chat (!status, !ss, !on, !off)", cfg.discordRemoteEnabled) {
                    viewModel.setDiscordRemoteEnabled(it)
                }
                if (cfg.discordRemoteEnabled) {
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = botTokenText,
                        onValueChange = {
                            botTokenText = it
                            viewModel.setDiscordBotToken(it)
                        },
                        label = { Text("Discord Bot Token") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(6.dp))
                    OutlinedTextField(
                        value = channelIdText,
                        onValueChange = {
                            channelIdText = it
                            viewModel.setDiscordChannelId(it)
                        },
                        label = { Text("Channel ID (opsional · otomatis dari Webhook)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // 6. Display, Speed & Battery Settings
            SectionCard("6. Kecepatan Scan, Layar & Baterai") {
                Text(
                    text = "Mode Kecepatan Scan & Next Move",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
                Spacer(Modifier.height(6.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    listOf(
                        Triple(18L, "⚡ Turbo", "18ms"),
                        Triple(40L, "⚖ Normal", "40ms"),
                        Triple(85L, "🔋 Hemat", "85ms"),
                    ).forEach { (ms, label, sub) ->
                        val active = when (ms) {
                            18L -> cfg.loopIntervalMs <= 25L
                            40L -> cfg.loopIntervalMs in 26L..60L
                            else -> cfg.loopIntervalMs > 60L
                        }
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .background(
                                    if (active) Color(0xFF10B981).copy(alpha = 0.24f) else Color(0xFF1E293B),
                                    RoundedCornerShape(8.dp),
                                )
                                .clickable { viewModel.setLoopIntervalMs(ms) }
                                .padding(vertical = 8.dp, horizontal = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Text(
                                text = label,
                                fontSize = 12.sp,
                                fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                color = if (active) Color(0xFF34D399) else Color.White,
                            )
                            Text(
                                text = sub,
                                fontSize = 10.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(10.dp))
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
                text = "Tips: Semua setting otomatis tersimpan. Gunakan tombol 🔄 Update di pojok kanan atas kapan saja untuk 1-tap update langsung dari GitHub Releases!",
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
