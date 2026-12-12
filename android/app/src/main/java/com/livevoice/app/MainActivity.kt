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
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExposedDropdownMenuBox
import androidx.compose.material3.ExposedDropdownMenuDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuAnchorType
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.livevoice.app.asr.AsrModels
import com.livevoice.app.call.CallLoopbackSelfTest
import com.livevoice.app.data.TranscriptLog
import com.livevoice.app.local.OnDevicePipeline
import com.livevoice.app.mt.MtTranslator
import com.livevoice.app.ui.BreathingOrb
import com.livevoice.app.ui.GsCard
import com.livevoice.app.ui.GsSwitch
import com.livevoice.app.ui.GsTheme
import com.livevoice.app.ui.GsTheme.bgBottom
import com.livevoice.app.ui.GsTheme.bgTop
import com.livevoice.app.ui.HistoryTab
import com.livevoice.app.ui.IconGear
import com.livevoice.app.ui.IconHistory
import com.livevoice.app.ui.IconSpark
import com.livevoice.app.ui.IconTranslate
import com.livevoice.app.ui.PulsingDot
import com.livevoice.app.ui.SettingsTab
import com.livevoice.app.ui.SummaryTab
import com.livevoice.app.ui.pressScale
import com.livevoice.app.ui.staggerIn

/**
 * Intent extra kích hoạt bài self-test WebRTC loopback (chỉ có tác dụng ở bản debug):
 * `adb shell am start -n com.livevoice.app/.MainActivity --es lv_selftest webrtc-loopback`.
 */
private const val EXTRA_SELFTEST = "lv_selftest"

/**
 * Màn hình chính — khung kiểu Xiaomi Game Space:
 * nền tối sâu, hàng tiêu đề (tên app + chip trạng thái + nút cài đặt), bottom bar 4 tab
 * (Dịch / Lịch sử / Tóm tắt / Cài đặt), nội dung tab chuyển bằng fade + slide nhẹ.
 *
 * Vì sao chia tab thay vì một trang cuộn dài: khi đang phiên dịch, người dùng cần thấy
 * trạng thái trong 1 giây; một trang dài buộc họ phải cuộn tìm nút Dừng giữa đống cấu hình.
 * Hai chế độ dịch (local / ws) giữ nguyên hành vi cũ — chỉ đổi cách trình bày.
 */
class MainActivity : ComponentActivity() {

    /** Quyền vẽ đè (nút nổi). Đọc lại ở onResume vì người dùng cấp trong Settings. */
    private val overlayGranted = mutableStateOf(false)

    private val permLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result[Manifest.permission.RECORD_AUDIO] == true) {
                pendingStart?.invoke(Activity.RESULT_OK, null)
            } else {
                SessionBus.setError("Bạn đã từ chối quyền micro. Cần quyền RECORD_AUDIO để dịch.")
            }
            pendingStart = null
        }

    /**
     * Hộp thoại hệ thống "Bắt đầu ghi hoặc chia sẻ màn hình".
     *
     * Vì sao phải hỏi người dùng: muốn nghe tiếng phát ra từ app khác (Meet/Zalo) thì Android
     * bắt buộc có phiên MediaProjection do người dùng đồng ý — không có cách nào lấy tiếng
     * app khác mà bỏ qua bước này. Từ chối thì app quay về nguồn micro như cũ.
     */
    private val projLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
            val start = pendingStart
            pendingStart = null
            if (res.resultCode == Activity.RESULT_OK && res.data != null) {
                start?.invoke(res.resultCode, res.data)
            } else {
                SessionBus.setError(
                    "Bạn đã từ chối chia sẻ âm thanh. Không có quyền đó thì app chỉ nghe được " +
                        "micro của chính nó trong cuộc gọi (Android trả buffer rỗng). " +
                        "Bấm Bắt đầu lại và chọn Đồng ý, hoặc đổi nguồn sang Micro."
                )
            }
        }

    /** Việc cần làm ngay khi quyền/hộp thoại đã xong: nhận resultCode + data của MediaProjection. */
    private var pendingStart: ((Int, Intent?) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Self-test WebRTC loopback: CHỈ tồn tại ở bản debug (kiểm bằng FLAG_DEBUGGABLE của
        // chính APK), kích hoạt bằng intent extra riêng, không có UI và không ảnh hưởng đường
        // chạy bình thường. Xem CallLoopbackSelfTest để biết cách đọc kết quả trong logcat.
        CallLoopbackSelfTest.maybeStart(this, intent?.getStringExtra(EXTRA_SELFTEST))
        // Mở database lịch sử sớm để tab LỊCH SỬ có dữ liệu ngay lần vẽ đầu, và để phiên mồ côi
        // của lần chạy trước được đánh dấu interrupted (xem TranscriptLog.beginSession).
        TranscriptLog.init(this)
        setContent {
            // Tắt dynamic color: bảng màu Game Space phải cố định, không theo wallpaper.
            MaterialTheme(colorScheme = MaterialTheme.colorScheme.copy()) {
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
        // Nguồn "âm thanh cuộc gọi" không dùng micro nên không xin RECORD_AUDIO — chỉ cần
        // quyền thông báo (để service foreground hiện được) và hộp thoại chia sẻ âm thanh.
        val callSource = cfg.mode == TranslationService.MODE_LOCAL &&
            cfg.source == TranslationService.SOURCE_CALL

        val needed = mutableListOf<String>()
        if (!callSource) needed += Manifest.permission.RECORD_AUDIO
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
                putExtra(TranslationService.EXTRA_PORT, cfg.port.toIntOrNull() ?: 8765)
                putExtra(TranslationService.EXTRA_SRC, cfg.sourceLang)
                putExtra(TranslationService.EXTRA_TGT, cfg.targetLang)
                putExtra(TranslationService.EXTRA_DIR, cfg.direction.wire)
                putExtra(TranslationService.EXTRA_TTS, cfg.readAloud)
                putExtra(TranslationService.EXTRA_SOURCE, cfg.source)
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
    /** Nguồn âm thanh khi chạy on-device: micro, hoặc tiếng phát ra từ app gọi. */
    val source: String = TranslationService.SOURCE_MIC,
)

/**
 * 6 ngôn ngữ dự án cam kết hỗ trợ. Nguồn chuẩn là `engine/livevoice_engine/langs.py`
 * (`SUPPORTED_LANGS`) và `/health` trả lại đúng danh sách đó; sửa một bên phải
 * sửa bên kia, nếu không người dùng sẽ chọn được thứ engine từ chối.
 */
private val LANGS = listOf(
    "auto" to "Tự nhận diện",
    "vi" to "Tiếng Việt",
    "en" to "English",
    "zh" to "中文",
    "ja" to "日本語",
    "ko" to "한국어",
    "de" to "Deutsch",
)

private fun langLabel(code: String) = LANGS.firstOrNull { it.first == code }?.second ?: code

/** Tab dưới cùng — thứ tự theo spec: Dịch, Lịch sử, Tóm tắt, Cài đặt. */
private enum class Tab(val label: String) {
    DICH("Dịch"),
    LICH_SU("Lịch sử"),
    TOM_TAT("Tóm tắt"),
    CAI_DAT("Cài đặt"),
}

/** Nút/chạm không ripple: ripple của M3 vẽ vòng sáng trên nền tối rất khó coi, và đây
 * chỉ là điều hướng tab chứ không phải hành động phá huỷ. */
private fun Modifier.clickableNoRipple(onClick: () -> Unit): Modifier =
    this.clickable(
        interactionSource = MutableInteractionSource(),
        indication = null,
        onClick = onClick,
    )

/** Hàng tuỳ chọn kiểu radio tự vẽ — đồng bộ bảng màu Game Space, tránh RadioButton M3 tím nhạt. */
@Composable
private fun GsOption(label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxWidth()
            .clickableNoRipple { if (enabled) onClick() },
    ) {
        Box(
            Modifier
                .size(18.dp)
                .padding(3.dp)
                .background(
                    if (selected) GsTheme.accent else Color.Transparent,
                    CircleShape,
                )
                .border(
                    2.dp,
                    if (selected) GsTheme.accent else GsTheme.textHint,
                    CircleShape,
                ),
        )
        Text(
            label,
            fontSize = 14.sp,
            color = if (enabled) GsTheme.textPrimary else GsTheme.textHint,
            modifier = Modifier.padding(start = 10.dp),
        )
    }
}

@Composable
private fun MainApp(
    onStart: (SessionConfig) -> Unit,
    onStop: () -> Unit,
    overlayGranted: Boolean,
    onRequestOverlay: () -> Unit,
) {
    var tab by remember { mutableStateOf(Tab.DICH) }

    Scaffold(
        containerColor = Color.Transparent,
        bottomBar = { GsBottomBar(tab) { tab = it } },
    ) { pad ->
        Column(
            Modifier
                .fillMaxSize()
                .background(Brush.verticalGradient(listOf(bgTop, bgBottom)))
                .padding(pad),
        ) {
            // ---- hàng tiêu đề kiểu Game Space: tên app + chip trạng thái + nút cài đặt ----
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("LiveVoice", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = GsTheme.textPrimary)
                Spacer(Modifier.size(10.dp))
                TitleChip()
                Spacer(Modifier.weight(1f))
                // Nút icon mở thẳng tab Cài đặt — đúng vị trí góc phải như Game Space.
                Box(
                    Modifier
                        .size(44.dp)
                        .clickableNoRipple { tab = Tab.CAI_DAT },
                ) {
                    IconGear(GsTheme.textSecondary, Modifier.fillMaxSize())
                }
            }

            // ---- nội dung tab, chuyển bằng fade + slide nhẹ ----
            AnimatedContent(
                targetState = tab,
                transitionSpec = {
                    (fadeIn() + slideInVertically(initialOffsetY = { it / 24 }))
                        .togetherWith(fadeOut() + slideOutVertically(targetOffsetY = { -it / 24 }))
                },
                label = "tab",
            ) { t ->
                when (t) {
                    Tab.DICH -> TranslateScreen(onStart, onStop, overlayGranted, onRequestOverlay)
                    Tab.LICH_SU -> HistoryTab()
                    Tab.TOM_TAT -> SummaryTab(onOpenSettings = { tab = Tab.CAI_DAT })
                    Tab.CAI_DAT -> SettingsTab()
                }
            }
        }
    }
}

/** Chip trạng thái phiên: chấm + chữ, dùng chung bảng màu trạng thái với overlay bubble. */
@Composable
private fun TitleChip() {
    val ui by SessionBus.state.collectAsStateWithLifecycle()
    val (dot, label) = when (ui.conn) {
        ConnState.READY -> GsTheme.accent to "Đang dịch"
        ConnState.CONNECTING -> GsTheme.amber to "Đang kết nối…"
        ConnState.ERROR -> GsTheme.red to "Lỗi"
        ConnState.STOPPED -> GsTheme.textSecondary to "Đã dừng"
        ConnState.DISCONNECTED -> GsTheme.textSecondary to "Sẵn sàng"
    }
    // Chấm có nhịp ping khi phiên đang sống (READY/CONNECTING) — trạng thái "đang chạy"
    // phải tự chuyển động để người dùng liếc một cái cũng biết app còn hoạt động.
    val live = ui.conn == ConnState.READY || ui.conn == ConnState.CONNECTING
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        PulsingDot(dot, active = live)
        Text(
            label,
            color = dot,
            fontSize = 12.sp,
            modifier = Modifier.padding(start = 6.dp),
        )
    }
}

@Composable
private fun GsBottomBar(current: Tab, onPick: (Tab) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Color(0xE616181D.toInt()))
            .padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.SpaceEvenly,
    ) {
        Tab.entries.forEach { t ->
            val selected = t == current
            Box(
                Modifier
                    .weight(1f)
                    .clickableNoRipple { onPick(t) },
                contentAlignment = Alignment.Center,
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    // Icon tab đang chọn phóng nhẹ bằng animation — sự chuyển động giúp
                    // mắt khoá ngay vị trí tab mới mà không cần đọc nhãn.
                    val iconScale by animateFloatAsState(
                        targetValue = if (selected) 1.15f else 1f,
                        animationSpec = tween(200, easing = FastOutSlowInEasing),
                        label = "tabIcon",
                    )
                    Box(
                        Modifier
                            .size(24.dp)
                            .graphicsLayer {
                                scaleX = iconScale
                                scaleY = iconScale
                            },
                    ) {
                        when (t) {
                            Tab.DICH -> IconTranslate(if (selected) GsTheme.accent else GsTheme.textSecondary, Modifier.fillMaxSize())
                            Tab.LICH_SU -> IconHistory(if (selected) GsTheme.accent else GsTheme.textSecondary, Modifier.fillMaxSize())
                            Tab.TOM_TAT -> IconSpark(if (selected) GsTheme.accent else GsTheme.textSecondary, Modifier.fillMaxSize())
                            Tab.CAI_DAT -> IconGear(if (selected) GsTheme.accent else GsTheme.textSecondary, Modifier.fillMaxSize())
                        }
                    }
                    Text(
                        t.label,
                        fontSize = 11.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) GsTheme.accent else GsTheme.textSecondary,
                    )
                    // Chấm indicator dưới tab đang chọn, fade in/out mượt.
                    Box(
                        Modifier
                            .padding(top = 2.dp)
                            .size(if (selected) 5.dp else 0.dp)
                            .background(
                                GsTheme.accent.copy(alpha = if (selected) 1f else 0f),
                                CircleShape,
                            ),
                    )
                }
            }
        }
    }
}

@Composable
private fun TranslateScreen(
    onStart: (SessionConfig) -> Unit,
    onStop: () -> Unit,
    overlayGranted: Boolean,
    onRequestOverlay: () -> Unit = {},
) {
    val ui by SessionBus.state.collectAsStateWithLifecycle()

    var host by remember { mutableStateOf("192.168.1.10") }
    var port by remember { mutableStateOf("8765") }
    var srcLang by remember { mutableStateOf("en") }
    var tgtLang by remember { mutableStateOf("vi") }
    var direction by remember { mutableStateOf(Direction.IN) }
    var mode by remember { mutableStateOf(TranslationService.MODE_LOCAL) }
    // Nguồn âm thanh chỉ có nghĩa ở chế độ on-device: trong cuộc gọi Android chặn micro,
    // nên phải đọc phần tiếng mà app gọi đang phát ra.
    var source by remember { mutableStateOf(TranslationService.SOURCE_MIC) }
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("lv_prefs", Context.MODE_PRIVATE) }
    var readAloud by remember { mutableStateOf(prefs.getBoolean("readAloud", true)) }

    val running = ui.conn == ConnState.CONNECTING || ui.conn == ConnState.READY

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // ---- Chạy ở đâu ----
        GsCard(Modifier.staggerIn(0)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Chạy ở đâu", fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
                GsOption("Trên máy này — không cần server", mode == TranslationService.MODE_LOCAL, !running) {
                    mode = TranslationService.MODE_LOCAL
                }
                GsOption("Qua server LAN (cần PC chạy engine)", mode == TranslationService.MODE_WS, !running) {
                    mode = TranslationService.MODE_WS
                }
                if (mode == TranslationService.MODE_LOCAL) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Đọc bản dịch thành tiếng", fontSize = 14.sp, color = GsTheme.textPrimary)
                            Text(
                                "Dùng engine TTS của máy. Nếu engine chỉ có voice cần mạng, " +
                                    "app sẽ báo rõ thay vì im lặng.",
                                fontSize = 12.sp, color = GsTheme.textSecondary,
                            )
                        }
                        // Công tắc kiểu Game Space thay Checkbox: thể hiện bật/tắt rõ hơn
                        // và giữ vùng chạm ≥ 48dp.
                        GsSwitch(
                            checked = readAloud,
                            onCheckedChange = {
                                readAloud = it
                                prefs.edit().putBoolean("readAloud", it).apply()
                            },
                            enabled = !running,
                            description = "Đọc bản dịch thành tiếng",
                        )
                    }
                }
            }
        }

        // ---- Nguồn âm thanh (chỉ chế độ trên máy) ----
        // Vì sao phải cho chọn: khi có cuộc gọi Meet/Zalo, Android chỉ cấp micro cho app
        // đang gọi và trả buffer rỗng cho app khác (log AudioRecordImpl [mute] f:0). Chọn
        // "âm thanh cuộc gọi" sẽ đọc phần tiếng app gọi phát ra qua MediaProjection.
        if (mode == TranslationService.MODE_LOCAL) {
            GsCard(Modifier.staggerIn(1)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Nguồn âm thanh", fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
                    GsOption(
                        "Micro của máy (nói trực tiếp, hoặc loa ngoài)",
                        source == TranslationService.SOURCE_MIC, !running,
                    ) { source = TranslationService.SOURCE_MIC }
                    GsOption(
                        "Âm thanh cuộc gọi (Meet/Zalo đang phát)",
                        source == TranslationService.SOURCE_CALL, !running,
                    ) { source = TranslationService.SOURCE_CALL }
                    if (source == TranslationService.SOURCE_CALL) {
                        Text(
                            "Chỉ dùng được với ứng dụng phát tiếng dạng media/game (YouTube, " +
                                "trình duyệt, app xem phim). Android chặn tiếng cuộc gọi của " +
                                "Telegram/Zalo/Messenger nên nguồn này sẽ không nghe thấy gì khi " +
                                "đang gọi. Với cuộc gọi, hãy bật loa ngoài và chọn “Micro của máy”.",
                            fontSize = 12.sp, color = GsTheme.textSecondary,
                        )
                    }
                }
            }
        }

        // ---- Cấu hình engine ----
        GsCard(Modifier.staggerIn(2)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    if (mode == TranslationService.MODE_LOCAL) "Ngôn ngữ (chạy trên máy)"
                    else "Engine (máy của A)",
                    fontWeight = FontWeight.SemiBold,
                    color = GsTheme.textPrimary,
                )
                if (mode == TranslationService.MODE_WS) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        GsTextField("Host / IP", host, Modifier.weight(2f), !running) { host = it }
                        GsTextField(
                            "Cổng", port, Modifier.weight(1f), !running,
                            kb = KeyboardType.Number,
                        ) { port = it.filter(Char::isDigit) }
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
            GsCard(Modifier.staggerIn(3)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Chiều dịch", fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
                    GsOption("A nghe B (dịch sang tiếng của A)", direction == Direction.IN, !running) {
                        direction = Direction.IN
                    }
                    GsOption("B nghe A (dịch sang tiếng của B)", direction == Direction.OUT, !running) {
                        direction = Direction.OUT
                    }
                    GsOption("Hai chiều", direction == Direction.BOTH, !running) {
                        direction = Direction.BOTH
                    }
                }
            }
        } else {
            ModelStatusCard(srcLang, tgtLang)
        }

        // ---- Nút điều khiển: to và rõ, đây là hành động quan trọng nhất màn hình ----
        // Hai nút là hai trạng thái của cùng một hành động, nên đổi bằng AnimatedContent
        // (scale + fade) thay vì hiện/ẩn bật-tắt cứng — cặp nút "nảy" qua lại là hình ảnh
        // quen thuộc của app hiện đại.
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val startInteraction = remember { MutableInteractionSource() }
            Button(
                onClick = {
                    onStart(SessionConfig(host, port, srcLang, tgtLang, direction, mode, readAloud, source))
                },
                enabled = !running,
                interactionSource = startInteraction,
                colors = ButtonDefaults.buttonColors(
                    containerColor = GsTheme.accent,
                    contentColor = Color(0xFF0B0B0F),
                    // Nút bị vô hiệu vẫn phải đọc được: nền xám đặc + chữ sáng, thay vì
                    // chữ xám tối trên nền đen (tương phản dưới 2:1, gần như vô hình).
                    disabledContainerColor = GsTheme.disabledBg,
                    disabledContentColor = GsTheme.textSecondary,
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
                    .pressScale(startInteraction),
            ) { Text("Bắt đầu", fontWeight = FontWeight.Bold) }
            val stopInteraction = remember { MutableInteractionSource() }
            Button(
                onClick = onStop,
                enabled = running,
                interactionSource = stopInteraction,
                colors = ButtonDefaults.buttonColors(
                    containerColor = GsTheme.red,
                    contentColor = Color.White,
                    disabledContainerColor = GsTheme.disabledBg,
                    disabledContentColor = GsTheme.textSecondary,
                ),
                modifier = Modifier
                    .weight(1f)
                    .height(52.dp)
                    .pressScale(stopInteraction),
            ) { Text("Dừng", fontWeight = FontWeight.Bold) }
        }

        // ---- HUD: capsule kiểu game booster, câu gốc cyan, bản dịch to trắng ----
        // Orb "thở" + glow quay khi đang nghe: phần cứng dữ liệu cũng phải có trạng thái
        // sống — người dùng nhìn orb là biết pipeline còn chạy mà không cần đọc chữ.
        GsCard(Modifier.staggerIn(4)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    BreathingOrb(active = running, modifier = Modifier.size(148.dp))
                    Spacer(Modifier.size(14.dp))
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("HUD", fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
                        Text("Nghe được:", fontSize = 12.sp, color = GsTheme.textHint)
                        Text(ui.hud.sourceText.ifEmpty { "—" }, fontSize = 16.sp, color = GsTheme.textSecondary)
                        Text("Bản dịch:", fontSize = 12.sp, color = GsTheme.textHint)
                        Text(
                            ui.hud.translatedText.ifEmpty { "—" },
                            fontSize = 20.sp,
                            fontWeight = FontWeight.Medium,
                            color = GsTheme.textPrimary,
                        )
                    }
                }
                val m = ui.metrics
                Text(
                    "e2e: ${m.e2eMs} ms · rtf: ${"%.2f".format(m.rtf)} · tier: ${m.tier.ifEmpty { "—" }}",
                    fontSize = 13.sp, color = GsTheme.textSecondary,
                )
                if (m.asrMs > 0 || m.mtMs > 0 || m.ttsMs > 0) {
                    Text("asr ${m.asrMs} ms · mt ${m.mtMs} ms · tts ${m.ttsMs} ms", fontSize = 12.sp, color = GsTheme.textHint)
                }
            }
        }

        // ---- Nút nổi (overlay) ----
        // Bubble chỉ vẽ được khi app có SYSTEM_ALERT_WINDOW. Chưa cấp thì vẫn chạy
        // dịch bình thường, chỉ mất phần bubble nổi.
        GsCard(Modifier.staggerIn(5)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Nút nổi: ", fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
                    Text(
                        if (overlayGranted) "đã cấp quyền" else "chưa cấp quyền",
                        color = if (overlayGranted) GsTheme.accent else GsTheme.red,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    if (overlayGranted) {
                        "Khi phiên dịch chạy, bong bóng nổi hiện ở mép màn hình. " +
                            "Kéo để di chuyển, chạm để mở bảng câu gốc / bản dịch / Tóm tắt."
                    } else {
                        "Cần cấp quyền \"Hiển thị trên ứng dụng khác\" để bong bóng nổi hoạt động."
                    },
                    fontSize = 13.sp, color = GsTheme.textSecondary,
                )
                if (!overlayGranted) {
                    GsButtonAmber("Cấp quyền nút nổi", onRequestOverlay)
                }
            }
        }

        // ---- Trạng thái engine ----
        GsCard(Modifier.staggerIn(6)) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val e = ui.engine
                if (e.asr.isNotEmpty() || e.nmt.isNotEmpty() || e.tts.isNotEmpty()) {
                    Text("ASR: ${e.asr.ifEmpty { "—" }}", fontSize = 13.sp, color = GsTheme.textSecondary)
                    Text("NMT: ${e.nmt.ifEmpty { "—" }}", fontSize = 13.sp, color = GsTheme.textSecondary)
                    Text("TTS: ${e.tts.ifEmpty { "—" }}", fontSize = 13.sp, color = GsTheme.textSecondary)
                    Text("VAD: ${e.vad.ifEmpty { "—" }}", fontSize = 13.sp, color = GsTheme.textSecondary)
                    if (e.budgetMs > 0) Text("Ngân sách độ trễ: ${e.budgetMs} ms", fontSize = 13.sp, color = GsTheme.textSecondary)
                }
                ui.errorMsg?.let {
                    Text("⚠ $it", color = GsTheme.red, fontSize = 13.sp)
                }
            }
        }

        // ---- Cảnh báo giọng tổng hợp ----
        if (ui.hud.syntheticVoice) {
            GsCard(Modifier.staggerIn(7)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("⚠ Giọng tổng hợp tạm", fontWeight = FontWeight.Bold, color = GsTheme.amber)
                    Text(
                        "Engine đang dùng \"${ui.hud.lastVoiceId}\" — đây là tín hiệu/tổng hợp tạm, " +
                            "KHÔNG phải giọng người. Cần cấu hình TTS thật để có giọng nói.",
                        fontSize = 13.sp, color = GsTheme.textPrimary,
                    )
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        Text(
            "Chế độ on-device chỉ dùng file model trong bộ nhớ riêng của app " +
                "(/data/data/com.livevoice.app/files/models/). Không có model thì app báo " +
                "thiếu file chứ không tự chuyển sang server.",
            fontSize = 12.sp, color = GsTheme.textSecondary,
        )
        Spacer(Modifier.height(12.dp))
    }
}

/** Nút amber dùng cho cảnh báo hành động (cấp quyền...). */
@Composable
private fun GsButtonAmber(label: String, onClick: () -> Unit = {}) {
    Button(
        onClick = onClick,
        colors = ButtonDefaults.buttonColors(
            containerColor = GsTheme.amber,
            contentColor = Color(0xFF0B0B0F),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .height(48.dp),
    ) { Text(label, fontWeight = FontWeight.SemiBold) }
}

@Composable
private fun GsTextField(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
    enabled: Boolean,
    kb: KeyboardType = KeyboardType.Text,
    onChange: (String) -> Unit,
) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        enabled = enabled,
        keyboardOptions = KeyboardOptions(keyboardType = kb),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = GsTheme.textPrimary,
            unfocusedTextColor = GsTheme.textPrimary,
            focusedBorderColor = GsTheme.accent,
            unfocusedBorderColor = GsTheme.cardBorder,
            cursorColor = GsTheme.accent,
            focusedLabelColor = GsTheme.accent,
            unfocusedLabelColor = GsTheme.textSecondary,
            disabledTextColor = GsTheme.textHint,
            disabledBorderColor = GsTheme.cardBorder,
            disabledLabelColor = GsTheme.textHint,
        ),
        modifier = modifier,
    )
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
            colors = OutlinedTextFieldDefaults.colors(
                focusedTextColor = GsTheme.textPrimary,
                unfocusedTextColor = GsTheme.textPrimary,
                focusedBorderColor = GsTheme.accent,
                unfocusedBorderColor = GsTheme.cardBorder,
                cursorColor = GsTheme.accent,
                focusedLabelColor = GsTheme.accent,
                unfocusedLabelColor = GsTheme.textSecondary,
                disabledTextColor = GsTheme.textHint,
                disabledBorderColor = GsTheme.cardBorder,
                disabledLabelColor = GsTheme.textHint,
            ),
            modifier = Modifier.menuAnchor(MenuAnchorType.PrimaryNotEditable).fillMaxWidth(),
        )
        ExposedDropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            options.forEach { (code, name) ->
                DropdownMenuItem(
                    text = { Text(name, color = GsTheme.textPrimary) },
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

    GsCard {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Model trên máy", fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
            Text(
                if (asr != null) "✓ ASR: ${asr.model.id}" else "✗ ASR: thiếu model cho '$srcLang'",
                fontSize = 13.sp,
                color = if (asr != null) GsTheme.accent else GsTheme.red,
            )
            if (asr == null) {
                Text(
                    "Chép ggml-*.bin vào: ${asrDir.absolutePath}",
                    fontSize = 12.sp, color = GsTheme.textSecondary,
                )
            } else if (asr.fallback) {
                Text(
                    "Không có model riêng cho '$srcLang' — dùng model đa ngữ, chất lượng thấp hơn.",
                    fontSize = 12.sp, color = GsTheme.amber,
                )
            }
            Text(
                if (pair in pairs) "✓ Dịch: $pair" else "✗ Dịch: thiếu model $pair",
                fontSize = 13.sp,
                color = if (pair in pairs) GsTheme.accent else GsTheme.red,
            )
            if (pair !in pairs) {
                Text(
                    "Chép 3 file (tok.txt + 2 file .onnx) vào: ${mtRoot.absolutePath}/$pair",
                    fontSize = 12.sp, color = GsTheme.textSecondary,
                )
                if (pairs.isNotEmpty()) {
                    Text("Cặp đang có: ${pairs.joinToString(", ")}", fontSize = 12.sp, color = GsTheme.textSecondary)
                }
            }
        }
    }
}
