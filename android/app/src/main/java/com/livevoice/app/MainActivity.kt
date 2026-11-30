package com.livevoice.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
import androidx.compose.material3.Checkbox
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.core.content.ContextCompat
import com.livevoice.app.asr.AsrModels
import com.livevoice.app.local.OnDevicePipeline
import com.livevoice.app.mt.MtTranslator

class MainActivity : ComponentActivity() {

    /** Quyền vẽ đè (nút nổi). Đọc lại ở onResume vì người dùng cấp trong Settings. */
    private val overlayGranted = mutableStateOf(false)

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
                    overlayGranted = overlayGranted.value,
                    onRequestOverlay = { requestOverlayPermission() },
                )
            }
        }
    }

    override fun onResume() {
        super.onResume()
        // Quyền này cấp/thu ở màn hình hệ thống, không có callback → phải đọc lại mỗi lần quay về.
        overlayGranted.value = canDrawOverlays()
    }

    private fun canDrawOverlays(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.M || Settings.canDrawOverlays(this)

    private fun requestOverlayPermission() {
        // SYSTEM_ALERT_WINDOW là quyền "đặc biệt": không có dialog runtime, chỉ mở được
        // màn hình cài đặt của từng app (ACTION_MANAGE_OVERLAY_PERMISSION).
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName"),
        )
        runCatching { startActivity(intent) }.onFailure {
            SessionBus.setError("Không mở được màn hình cấp quyền nút nổi trên máy này.")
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
                putExtra(TranslationService.EXTRA_MODE, cfg.mode)
                putExtra(TranslationService.EXTRA_HOST, cfg.host.trim())
                putExtra(TranslationService.EXTRA_PORT, cfg.port.toIntOrNull() ?: 8765)
                putExtra(TranslationService.EXTRA_SRC, cfg.sourceLang)
                putExtra(TranslationService.EXTRA_TGT, cfg.targetLang)
                putExtra(TranslationService.EXTRA_DIR, cfg.direction.wire)
                putExtra(TranslationService.EXTRA_TTS, cfg.readAloud)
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
    /** [TranslationService.MODE_LOCAL] hoặc [TranslationService.MODE_WS]. */
    val mode: String,
    /** OD-4: đọc bản dịch bằng TTS hệ thống. */
    val readAloud: Boolean = true,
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
private fun MainScreen(
    onStart: (SessionConfig) -> Unit,
    onStop: () -> Unit,
    overlayGranted: Boolean,
    onRequestOverlay: () -> Unit,
) {
    val ui by SessionBus.state.collectAsStateWithLifecycle()

    var host by remember { mutableStateOf("192.168.1.10") }
        var port by remember { mutableStateOf("8765") }
        var srcLang by remember { mutableStateOf("en") }
        var tgtLang by remember { mutableStateOf("vi") }
        var direction by remember { mutableStateOf(Direction.IN) }
        var mode by remember { mutableStateOf(TranslationService.MODE_LOCAL) }
        val ctx = LocalContext.current
        val prefs = remember { ctx.getSharedPreferences("lv_prefs", Context.MODE_PRIVATE) }
        var readAloud by remember { mutableStateOf(prefs.getBoolean("readAloud", true)) }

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

            // ---- Chạy ở đâu ----
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Chạy ở đâu", fontWeight = FontWeight.SemiBold)
                    DirectionOption(
                        "Trên máy này — không cần server",
                        mode == TranslationService.MODE_LOCAL, !running,
                    ) { mode = TranslationService.MODE_LOCAL }
                    DirectionOption(
                        "Qua server LAN (cần PC chạy engine)",
                        mode == TranslationService.MODE_WS, !running,
                    ) { mode = TranslationService.MODE_WS }
                    if (mode == TranslationService.MODE_LOCAL) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Checkbox(
                                checked = readAloud,
                                enabled = !running,
                                onCheckedChange = {
                                    readAloud = it
                                    prefs.edit().putBoolean("readAloud", it).apply()
                                },
                            )
                            Column {
                                Text("Đọc bản dịch thành tiếng", fontSize = 14.sp)
                                Text(
                                    "Dùng engine TTS của máy. Nếu engine chỉ có voice cần mạng, " +
                                        "app sẽ báo rõ thay vì im lặng.",
                                    fontSize = 11.sp, color = Color(0xFF616161),
                                )
                            }
                        }
                    }
                }
            }

            // ---- Cấu hình engine ----
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        if (mode == TranslationService.MODE_LOCAL) "Ngôn ngữ (chạy trên máy)"
                        else "Engine (máy của A)",
                        fontWeight = FontWeight.SemiBold,
                    )
                    if (mode == TranslationService.MODE_WS) {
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
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        LangDropdown("Ngôn ngữ nguồn", srcLang, LANGS, !running) { srcLang = it }
                        LangDropdown("Ngôn ngữ đích", tgtLang, LANGS.filter { it.first != "auto" }, !running) { tgtLang = it }
                    }
                }
            }

            // ---- Chiều dịch (chỉ có nghĩa khi qua server) ----
            if (mode == TranslationService.MODE_WS) {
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
            } else {
                ModelStatusCard(srcLang, tgtLang)
            }

            // ---- Nút điều khiển ----
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(
                    onClick = {
                        onStart(
                            SessionConfig(host, port, srcLang, tgtLang, direction, mode, readAloud)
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

            // ---- Nút nổi (overlay) ----
            // Bubble chỉ vẽ được khi app có SYSTEM_ALERT_WINDOW. Chưa cấp thì vẫn chạy
            // dịch bình thường, chỉ mất phần bubble nổi.
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Nút nổi: ", fontWeight = FontWeight.SemiBold)
                        Text(
                            if (overlayGranted) "đã cấp quyền" else "chưa cấp quyền",
                            color = if (overlayGranted) Color(0xFF2E7D32) else Color(0xFFC62828),
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    Text(
                        if (overlayGranted) {
                            "Khi phiên dịch chạy, bong bóng nổi hiện ở mép phải màn hình. " +
                                "Kéo để di chuyển, chạm để mở bảng câu gốc / bản dịch."
                        } else {
                            "Cần cấp quyền \"Hiển thị trên ứng dụng khác\" để bong bóng nổi hoạt động."
                        },
                        fontSize = 13.sp,
                    )
                    if (!overlayGranted) {
                        Button(onClick = onRequestOverlay, modifier = Modifier.fillMaxWidth()) {
                            Text("Cấp quyền nút nổi")
                        }
                    }
                }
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
                "Chế độ on-device chỉ dùng file model trong bộ nhớ riêng của app " +
                    "(/data/data/com.livevoice.app/files/models/). Không có model thì app báo " +
                    "thiếu file chứ không tự chuyển sang server.",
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

/**
 * Bảng model có/thiếu, đọc thẳng từ bộ nhớ app mỗi lần màn hình được vẽ lại.
 *
 * Mục đích không phải trang trí: người dùng bấm "Bắt đầu" rồi mới biết thiếu file là
 * trải nghiệm tệ, và tệ hơn nữa là app im lặng chạy tiếp mà không có model. Ở đây nói
 * trước, kèm đường dẫn chép file.
 */
@Composable
private fun ModelStatusCard(srcLang: String, tgtLang: String) {
    val ctx = LocalContext.current
    val filesDir = ctx.filesDir
    val asrDir = OnDevicePipeline.asrDir(filesDir)
    val mtRoot = MtTranslator.rootDir(filesDir)

    val asr = remember(srcLang, filesDir) { AsrModels.resolve(asrDir, srcLang) }
    val pairs = remember(tgtLang, filesDir) { MtTranslator.availablePairs(filesDir) }
    val pair = "$srcLang-$tgtLang"

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Model trên máy", fontWeight = FontWeight.SemiBold)
            Text(
                if (asr != null) "✓ ASR: ${asr.model.id}" else "✗ ASR: thiếu model cho '$srcLang'",
                fontSize = 13.sp,
                color = if (asr != null) Color(0xFF2E7D32) else Color(0xFFC62828),
            )
            if (asr == null) {
                Text(
                    "Chép ggml-*.bin vào: ${asrDir.absolutePath}",
                    fontSize = 11.sp, color = Color(0xFF616161),
                )
            } else if (asr.fallback) {
                Text(
                    "Không có model riêng cho '$srcLang' — dùng model đa ngữ, chất lượng thấp hơn.",
                    fontSize = 12.sp, color = Color(0xFFE65100),
                )
            }
            Text(
                if (pair in pairs) "✓ Dịch: $pair" else "✗ Dịch: thiếu model $pair",
                fontSize = 13.sp,
                color = if (pair in pairs) Color(0xFF2E7D32) else Color(0xFFC62828),
            )
            if (pair !in pairs) {
                Text(
                    "Chép 3 file (tok.txt + 2 file .onnx) vào: ${mtRoot.absolutePath}/$pair",
                    fontSize = 11.sp, color = Color(0xFF616161),
                )
                if (pairs.isNotEmpty()) {
                    Text("Cặp đang có: ${pairs.joinToString(", ")}", fontSize = 11.sp)
                }
            }
        }
    }
}
