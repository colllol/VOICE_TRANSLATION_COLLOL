package com.livevoice.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.ContextCompat

class MainActivity : ComponentActivity() {

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.RECORD_AUDIO] == true) {
                pendingStart?.invoke()
            } else {
                SessionBus.setError("Bạn đã từ chối quyền micro. Cần quyền RECORD_AUDIO để dịch.")
            }
            pendingStart = null
        }

    private var pendingStart: (() -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme {
                MainScreen(
                    onStart = { cfg -> ensurePermissionsThenStart(cfg) },
                    onStop = { stopService() },
                )
            }
        }
    }

    private fun ensurePermissionsThenStart(cfg: SessionConfig) {
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startServiceWith(cfg)
        } else {
            pendingStart = { startServiceWith(cfg) }
            permLauncher.launch(missing.toTypedArray())
        }
    }

    private fun startServiceWith(cfg: SessionConfig) {
        val intent = Intent(this, TranslationService::class.java).apply {
            action = TranslationService.ACTION_START
            putExtra(TranslationService.EXTRA_HOST, cfg.host.trim())
            putExtra(TranslationService.EXTRA_PORT, cfg.port.toIntOrNull() ?: 8765)
            putExtra(TranslationService.EXTRA_SRC, cfg.sourceLang)
            putExtra(TranslationService.EXTRA_TGT, cfg.targetLang)
            putExtra(TranslationService.EXTRA_DIR, cfg.direction.wire)
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun stopService() {
        val intent = Intent(this, TranslationService::class.java).apply {
            action = TranslationService.ACTION_STOP
        }
        startService(intent)
    }
}

data class SessionConfig(
    val host: String,
    val port: String,
    val sourceLang: String,
    val targetLang: String,
    val direction: Direction,
)

private val LANGS = listOf(
    "auto" to "Tự nhận diện",
    "vi" to "Tiếng Việt",
    "en" to "English",
    "zh" to "中文",
    "ja" to "日本語",
    "ko" to "한국어",
    "fr" to "Français",
    "es" to "Español",
)

private fun langLabel(code: String) = LANGS.firstOrNull { it.first == code }?.second ?: code

private fun connLabel(s: ConnState) = when (s) {
    ConnState.DISCONNECTED -> "Chưa kết nối"
    ConnState.CONNECTING -> "Đang kết nối…"
    ConnState.READY -> "Đã sẵn sàng"
    ConnState.ERROR -> "Lỗi kết nối"
    ConnState.STOPPED -> "Đã dừng"
}

private fun connColor(s: ConnState) = when (s) {
    ConnState.READY -> Color(0xFF2E7D32)
    ConnState.CONNECTING -> Color(0xFFF9A825)
    ConnState.ERROR -> Color(0xFFC62828)
    else -> Color(0xFF616161)
}

@Composable
private fun MainScreen(onStart: (SessionConfig) -> Unit, onStop: () -> Unit) {
    val ui by SessionBus.state.collectAsStateWithLifecycle()

    var host by remember { mutableStateOf("192.168.1.10") }
    var port by remember { mutableStateOf("8765") }
    var srcLang by remember { mutableStateOf("en") }
    var tgtLang by remember { mutableStateOf("vi") }
    var direction by remember { mutableStateOf(Direction.IN) }

    val running = ui.conn == ConnState.CONNECTING || ui.conn == ConnState.READY

    Scaffold { pad ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(pad)
                .padding(16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("LiveVoice", fontSize = 26.sp, fontWeight = FontWeight.Bold)
            Text(
                "Bên A cài app và dịch; bên B chỉ gọi điện bình thường.",
                fontSize = 13.sp, color = Color(0xFF616161),
            )

            // ---- Cấu hình engine ----
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Engine (máy của A)", fontWeight = FontWeight.SemiBold)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = host, onValueChange = { host = it },
                            label = { Text("Host / IP") }, singleLine = true,
                            modifier = Modifier.weight(2f), enabled = !running,
                        )
                        OutlinedTextField(
                            value = port, onValueChange = { port = it.filter(Char::isDigit) },
                            label = { Text("Cổng") }, singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f), enabled = !running,
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LangDropdown("Ngôn ngữ nguồn", srcLang, LANGS, !running) { srcLang = it }
                        LangDropdown("Ngôn ngữ đích", tgtLang, LANGS.filter { it.first != "auto" }, !running) { tgtLang = it }
                    }
                }
            }

            // ---- Chiều dịch ----
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Chiều dịch", fontWeight = FontWeight.SemiBold)
                    DirectionOption("A nghe B (dịch sang tiếng của A)", direction == Direction.IN, !running) {
                        direction = Direction.IN
                    }
                    DirectionOption("B nghe A (dịch sang tiếng của B)", direction == Direction.OUT, !running) {
                        direction = Direction.OUT
                    }
                    DirectionOption("Hai chiều", direction == Direction.BOTH, !running) {
                        direction = Direction.BOTH
                    }
                }
            }

            // ---- Nút điều khiển ----
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        onStart(
                            SessionConfig(host, port, srcLang, tgtLang, direction)
                        )
                    },
                    enabled = !running,
                    modifier = Modifier.weight(1f),
                ) { Text("Bắt đầu") }
                Button(
                    onClick = onStop,
                    enabled = running,
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                    modifier = Modifier.weight(1f),
                ) { Text("Dừng") }
            }

            // ---- Trạng thái ----
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Trạng thái: ", fontWeight = FontWeight.SemiBold)
                        Text(connLabel(ui.conn), color = connColor(ui.conn), fontWeight = FontWeight.SemiBold)
                    }
                    val e = ui.engine
                    if (e.asr.isNotEmpty() || e.nmt.isNotEmpty() || e.tts.isNotEmpty()) {
                        Text("ASR: ${e.asr.ifEmpty { "—" }}", fontSize = 13.sp)
                        Text("NMT: ${e.nmt.ifEmpty { "—" }}", fontSize = 13.sp)
                        Text("TTS: ${e.tts.ifEmpty { "—" }}", fontSize = 13.sp)
                        Text("VAD: ${e.vad.ifEmpty { "—" }}", fontSize = 13.sp)
                        if (e.budgetMs > 0) Text("Ngân sách độ trễ: ${e.budgetMs} ms", fontSize = 13.sp)
                    }
                    ui.errorMsg?.let {
                        Text("⚠ $it", color = Color(0xFFC62828), fontSize = 13.sp)
                    }
                }
            }

            // ---- Cảnh báo giọng tổng hợp ----
            if (ui.hud.syntheticVoice) {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFFFF3E0)),
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text("⚠ Giọng tổng hợp tạm", fontWeight = FontWeight.Bold, color = Color(0xFFE65100))
                        Text(
                            "Engine đang dùng \"${ui.hud.lastVoiceId}\" — đây là tín hiệu/tổng hợp tạm, " +
                                "KHÔNG phải giọng người. Cần cấu hình TTS thật để có giọng nói.",
                            fontSize = 13.sp, color = Color(0xFF5D4037),
                        )
                    }
                }
            }

            // ---- HUD ----
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("HUD", fontWeight = FontWeight.SemiBold)
                    Text("ASR gốc:", fontSize = 12.sp, color = Color(0xFF616161))
                    Text(ui.hud.sourceText.ifEmpty { "—" }, fontSize = 16.sp)
                    HorizontalDivider()
                    Text("Bản dịch:", fontSize = 12.sp, color = Color(0xFF616161))
                    Text(ui.hud.translatedText.ifEmpty { "—" }, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    HorizontalDivider()
                    val m = ui.metrics
                    Text(
                        "e2e: ${m.e2eMs} ms · rtf: ${"%.2f".format(m.rtf)} · tier: ${m.tier.ifEmpty { "—" }}",
                        fontSize = 13.sp,
                    )
                    if (m.asrMs > 0 || m.mtMs > 0 || m.ttsMs > 0) {
                        Text("asr ${m.asrMs} ms · mt ${m.mtMs} ms · tts ${m.ttsMs} ms", fontSize = 12.sp)
                    }
                }
            }

            Spacer(Modifier.height(8.dp))
            Text(
                "Ghi chú: chưa có emulator/thiết bị để chạy runtime; app này mới build OK.",
                fontSize = 11.sp, color = Color(0xFF9E9E9E),
            )
        }
    }
}

@Composable
private fun DirectionOption(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth(),
    ) {
        RadioButton(selected = selected, onClick = onClick, enabled = enabled)
        Text(label, fontSize = 14.sp)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun androidx.compose.foundation.layout.RowScope.LangDropdown(
    label: String,
    value: String,
    options: List<Pair<String, String>>,
    enabled: Boolean,
    onPick: (String) -> Unit,
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { if (enabled) expanded = it },
        modifier = Modifier.weight(1f),
    ) {
        OutlinedTextField(
            value = langLabel(value),
            onValueChange = {},
            readOnly = true,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            enabled = enabled,
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (code, name) ->
                DropdownMenuItem(
                    text = { Text(name) },
                    onClick = { onPick(code); expanded = false },
                )
            }
        }
    }
}
