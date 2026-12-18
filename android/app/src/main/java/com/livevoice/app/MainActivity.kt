package com.livevoice.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.livevoice.app.local.OfflineAssets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.livevoice.app.call.CallLoopbackSelfTest
import com.livevoice.app.data.TranscriptLog
import com.livevoice.app.ui.*

/**
 * Intent extra kích hoạt bài self-test WebRTC loopback (chỉ có tác dụng ở bản debug):
 * `adb shell am start -n com.livevoice.app/.MainActivity --es lv_selftest webrtc-loopback`.
 */
private const val EXTRA_SELFTEST = "lv_selftest"

/** Các thao tác quyền và khởi động dịch vụ vẫn do Activity giữ. */
class MainActivity : ComponentActivity() {

    /** Quyền vẽ đè (nút nổi). Đọc lại ở onResume vì người dùng cấp trong Settings. */
    private val overlayGranted = mutableStateOf(false)

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            val start = pendingStart
            pendingStart = null
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                start?.invoke(Activity.RESULT_OK, null)
            } else {
                SessionBus.setError("Bạn đã từ chối quyền micro. Cần quyền RECORD_AUDIO để dịch.")
            }
        }

    /** Hệ thống yêu cầu xác nhận riêng cho mỗi phiên chia sẻ âm thanh ứng dụng. */
    private val projLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val start = pendingStart
            pendingStart = null
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                start?.invoke(res.resultCode, res.data)
            } else {
                SessionBus.setError(
                    "Chưa chia sẻ âm thanh. Hãy thử lại và xác nhận với Android, hoặc chọn Micro."
                )
            }
        }

    /** Việc cần làm ngay khi quyền/hộp thoại đã xong: nhận resultCode + data của MediaProjection. */
    private var pendingStart: ((Int, Intent?) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bars = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bars, navigationBarStyle = bars)
        // Self-test WebRTC loopback: CHỈ tồn tại ở bản debug (kiểm bằng FLAG_DEBUGGABLE của
        // chính APK), kích hoạt bằng intent extra riêng, không có UI và không ảnh hưởng đường
        // chạy bình thường. Xem CallLoopbackSelfTest để biết cách đọc kết quả trong logcat.
        CallLoopbackSelfTest.maybeStart(this, intent?.getStringExtra(EXTRA_SELFTEST))
        // Mở database lịch sử sớm để tab LỊCH SỬ có dữ liệu ngay lần vẽ đầu, và để phiên mồ côi
        // của lần chạy trước được đánh dấu interrupted (xem TranscriptLog.beginSession).
        TranscriptLog.init(this)
        // Prepare in the background. A direct service launch also checks its own files.
        val app = applicationContext
        lifecycleScope.launch(Dispatchers.IO) {
            for (group in listOf("asr", "mt", "super", "zh")) {
                try { OfflineAssets.prepare(app, group) }
                catch (e: java.io.IOException) { break } // Service retries with a visible error.
                catch (e: IllegalStateException) { break }
            }
        }
        setContent {
            LiveVoiceTheme {
                MainApp(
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
        // AudioPlaybackCapture cũng yêu cầu RECORD_AUDIO, ngoài hộp thoại MediaProjection.
        if (pendingStart != null) return
        val callSource = cfg.needsPlayback
        val needed = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        val afterPermissions: () -> Unit = {
            if (callSource) requestCallAudio(cfg) else startServiceWith(cfg)
        }
        if (missing.isEmpty()) {
            afterPermissions()
        } else {
            // Xin quyền xong mới mở hộp thoại chia sẻ: hai cửa sổ hệ thống liên tiếp nhau
            // thì người dùng mất phương hướng, nên phải tuần tự.
            pendingStart = { _, _ -> afterPermissions() }
            permLauncher.launch(missing.toTypedArray())
        }
    }

    /**
     * Mở hộp thoại xin quyền chia sẻ âm thanh rồi mới khởi động service.
     *
     * Vì sao hỏi ngay lúc bấm Bắt đầu (chứ không phải trong service): API
     * `MediaProjectionManager.createScreenCaptureIntent()` phải được launch từ Activity,
     * service không mở được hộp thoại hệ thống.
     */
    private fun requestCallAudio(cfg: SessionConfig) {
        val mgr = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? MediaProjectionManager
        if (mgr == null) {
            SessionBus.setError("Máy không hỗ trợ chia sẻ âm thanh hệ thống. Hãy chọn nguồn Micro.")
            return
        }
        pendingStart = { code, data -> startServiceWith(cfg, code, data) }
        runCatching { projLauncher.launch(mgr.createScreenCaptureIntent()) }.onFailure { e ->
            pendingStart = null
            SessionBus.setError("Không mở được hộp thoại chia sẻ âm thanh: ${e.message}")
        }
    }

    private fun startServiceWith(cfg: SessionConfig, projCode: Int = 0, projData: Intent? = null) {
            val intent = Intent(this, TranslationService::class.java).apply {
                action = TranslationService.ACTION_START
                putExtra(TranslationService.EXTRA_MODE, cfg.mode)
                putExtra(TranslationService.EXTRA_HOST, cfg.host.trim())
                putExtra(TranslationService.EXTRA_PORT, cfg.port.toIntOrNull() ?: 8767)
                putExtra(TranslationService.EXTRA_SRC, cfg.sourceLang)
                putExtra(TranslationService.EXTRA_TGT, cfg.targetLang)
                putExtra(TranslationService.EXTRA_DIR, cfg.direction.wire)
                putExtra(TranslationService.EXTRA_TTS, cfg.readAloud)
                putExtra(TranslationService.EXTRA_SOURCE, cfg.source)
                putExtra(TranslationService.EXTRA_DEVICE_MIC, cfg.deviceMic)
                if (projData != null) {
                    putExtra(TranslationService.EXTRA_PROJ_CODE, projCode)
                    putExtra(TranslationService.EXTRA_PROJ_DATA, projData)
                }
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
    /** Nguồn âm thanh khi chạy on-device: micro hoặc âm thanh ứng dụng cho phép chia sẻ. */
    val source: String = TranslationService.SOURCE_MIC,
    val deviceMic: Boolean = false,
) {
    val needsPlayback: Boolean get() = when (mode) {
        TranslationService.MODE_LOCAL -> source == TranslationService.SOURCE_CALL
        TranslationService.MODE_WS -> captureRoutes(direction).any { it.playback }
        else -> false
    }
}

/** Tab dưới cùng — thứ tự theo spec: Dịch, Lịch sử, Tóm tắt, Cài đặt. */
private enum class Tab(val label: String) {
    DICH("Dịch"),
    LICH_SU("Lịch sử"),
    TOM_TAT("Tóm tắt"),
    CAI_DAT("Cài đặt"),
}

@Composable
private fun MainApp(
    onStart: (SessionConfig) -> Unit,
    onStop: () -> Unit,
    overlayGranted: Boolean,
    onRequestOverlay: () -> Unit,
) {
    var tab by rememberSaveable { mutableStateOf(Tab.DICH) }
    val pages = rememberSaveableStateHolder()
    val focus = LocalFocusManager.current
    val selectTab: (Tab) -> Unit = { focus.clearFocus(); tab = it }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val compact = maxHeight.value / LocalDensity.current.fontScale < 390f
        val keyboard = WindowInsets.ime.getBottom(LocalDensity.current) > 0
        Column(Modifier.fillMaxSize()) {
            if (!compact) AppHeader { selectTab(Tab.CAI_DAT) }
            Box(Modifier.weight(1f)) {
                // Chuyển tab không được làm mất cặp ngôn ngữ và địa chỉ PC của phiên đang chạy.
                pages.SaveableStateProvider(tab.name) {
                    when (tab) {
                        Tab.DICH -> TranslateScreen(onStart, onStop, overlayGranted, onRequestOverlay, compact)
                        Tab.LICH_SU -> HistoryTab { selectTab(Tab.TOM_TAT) }
                        Tab.TOM_TAT -> SummaryTab(onOpenSettings = { selectTab(Tab.CAI_DAT) })
                        Tab.CAI_DAT -> SettingsTab()
                    }
                }
            }
            if (!keyboard) GsBottomBar(tab, selectTab)
        }
    }
}

@Composable
private fun AppHeader(onSettings: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        VoiceMark(Modifier.size(32.dp))
        Text("LiveVoice", fontSize = 23.sp, lineHeight = 30.sp, fontWeight = FontWeight.Bold,
            letterSpacing = (-0.5).sp)
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) { TitleChip() }
        IconButton(onClick = onSettings, modifier = Modifier.size(48.dp).semantics {
            contentDescription = "Mở cài đặt tóm tắt"
        }) { IconGear(GsTheme.textSecondary, Modifier.size(24.dp)) }
    }
}

@Composable
private fun TitleChip() {
    val ui by SessionBus.state.collectAsStateWithLifecycle()
    val (color, label) = when (ui.conn) {
        ConnState.READY -> GsTheme.accent to "Đang dịch"
        ConnState.CONNECTING -> GsTheme.amber to "Đang mở…"
        ConnState.ERROR -> GsTheme.red to "Có lỗi"
        ConnState.STOPPED -> GsTheme.textSecondary to "Đã dừng"
        ConnState.DISCONNECTED -> GsTheme.textSecondary to "Chưa dịch"
    }
    StatusChip(color, label)
}

@Composable
private fun GsBottomBar(current: Tab, onPick: (Tab) -> Unit) {
    HorizontalDivider(color = GsTheme.cardBorder)
    Row(Modifier.fillMaxWidth().selectableGroup().padding(vertical = 4.dp)) {
        Tab.entries.forEach { item ->
            val active = item == current
            val tint = if (active) GsTheme.accent else GsTheme.textSecondary
            Column(
                Modifier.weight(1f).heightIn(min = 56.dp)
                    .selectable(active, role = Role.Tab) { onPick(item) },
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                Box(
                    Modifier.background(if (active) GsTheme.accentSoft else GsTheme.ink, RoundedCornerShape(18.dp))
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                ) {
                    val size = Modifier.size(24.dp)
                    when (item) {
                        Tab.DICH -> IconTranslate(tint, size)
                        Tab.LICH_SU -> IconHistory(tint, size)
                        Tab.TOM_TAT -> IconSpark(tint, size)
                        Tab.CAI_DAT -> IconGear(tint, size)
                    }
                }
                Text(item.label, color = tint, fontSize = 13.sp, lineHeight = 18.sp,
                    textAlign = TextAlign.Center, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
            }
        }
    }
}

@Composable
private fun TranslateScreen(
    onStart: (SessionConfig) -> Unit,
    onStop: () -> Unit,
    overlayGranted: Boolean,
    onRequestOverlay: () -> Unit,
    compact: Boolean,
) {
    val ui by SessionBus.state.collectAsStateWithLifecycle()
    val running = ui.conn == ConnState.CONNECTING || ui.conn == ConnState.READY
    val ctx = LocalContext.current
    val focus = LocalFocusManager.current
    val prefs = remember(ctx) { ctx.getSharedPreferences("lv_prefs", Context.MODE_PRIVATE) }
    var mode by rememberSaveable { mutableStateOf(TranslationService.MODE_LOCAL) }
    var source by rememberSaveable { mutableStateOf(TranslationService.SOURCE_MIC) }
    var readAloud by rememberSaveable { mutableStateOf(prefs.getBoolean("readAloud", true)) }
    var host by rememberSaveable { mutableStateOf("192.168.1.10") }
    var port by rememberSaveable { mutableStateOf("8767") }
    var srcLang by remember { mutableStateOf(prefs.getString("src", null) ?: "en") }
    var tgtLang by remember { mutableStateOf(prefs.getString("tgt", null) ?: "vi") }
    var direction by rememberSaveable { mutableStateOf(Direction.IN) }
    val pc = mode == TranslationService.MODE_WS
    var deviceMic by rememberSaveable { mutableStateOf(false) }
    val config = SessionConfig(host, port, srcLang, tgtLang, direction, mode, readAloud, source, deviceMic)
    val problem = when {
        pc -> config.pcProblem()
        srcLang == "auto" -> "Chọn ngôn ngữ nguồn để dịch ngoại tuyến."
        srcLang == tgtLang -> "Chọn hai ngôn ngữ khác nhau."
        else -> null
    }
    val scroll = rememberScrollState()
    var previousRunning by rememberSaveable { mutableStateOf(running) }
    LaunchedEffect(running, ui.errorMsg) {
        if (previousRunning != running || (!running && !ui.errorMsg.isNullOrBlank())) scroll.scrollTo(0)
        previousRunning = running
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Column(
            Modifier.weight(1f).verticalScroll(scroll).padding(top = 8.dp, bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            if (compact) TitleChip()
            if (running) SessionDisplay(ui)
            ui.errorMsg?.takeIf(String::isNotBlank)?.let {
                Notice(it, if (ui.conn == ConnState.READY) GsTheme.amber else GsTheme.red)
            }
            if (!running) {
                GsCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        SectionTitle("Dịch giọng nói")
                        ModePicker(mode) { focus.clearFocus(); mode = it }
                        LanguagePair(srcLang, tgtLang, { srcLang = it; prefs.edit().putString("src", it).apply() },
                    { tgtLang = it; prefs.edit().putString("tgt", it).apply() },
                            allowAuto = pc && direction != Direction.BOTH)
                        if (pc) {
                            DirectionPicker(direction, srcLang, tgtLang) { direction = it }
                            PcFields(host, port, { host = it }, { port = it })

                        } else {
                            LocalAudio(source, { source = it }, readAloud) {
                                readAloud = it
                                prefs.edit().putBoolean("readAloud", it).apply()
                            }
                        }
                        if (problem != null) Notice(problem, GsTheme.red)
                        if (pc || source == TranslationService.SOURCE_MIC) {
                            Text("Chế độ micro", fontWeight = FontWeight.SemiBold)
                            Choices(listOf(false to "Nhận giọng", true to "Micro máy"), deviceMic,
                                onPick = { deviceMic = it })
                            Hint(if (deviceMic) "Dùng tai nghe để tránh thu lại tiếng bản dịch."
                                else "Nếu mất đầu câu hoặc tiếng nhỏ, thử Micro máy.")
                        }
                    }
                }
                if (!pc) ModelStatusCard(srcLang, tgtLang)
                if (ui.hud.sourceText.isNotBlank() || ui.hud.translatedText.isNotBlank()) SessionDisplay(ui)
            }
            if (ui.hud.syntheticVoice) {
                Notice("Giọng tạm “${ui.hud.lastVoiceId}” chỉ là tín hiệu thử. Cần cấu hình bộ đọc để nghe giọng nói.")
            }
            SessionDetails(ui)
            OverlayCard(overlayGranted, onRequestOverlay)
        }
        Column(Modifier.padding(vertical = 8.dp)) {
            PrimaryAction(
                label = when {
                    ui.conn == ConnState.CONNECTING -> "Huỷ kết nối"
                    running -> "Dừng dịch"
                    pc -> "Bắt đầu dịch qua PC"
                    else -> "Bắt đầu dịch"
                },
                enabled = running || problem == null,
                stop = running,
                icon = {
                    if (running) Box(Modifier.size(16.dp).background(GsTheme.onRed, RoundedCornerShape(4.dp)))
                    else if (pc || source == TranslationService.SOURCE_MIC) IconMic(GsTheme.onAccent, Modifier.size(24.dp))
                    else VoiceMark(Modifier.size(24.dp), GsTheme.onAccent)
                },
            ) {
                focus.clearFocus()
                if (running) onStop() else onStart(config)
            }
        }
    }
}