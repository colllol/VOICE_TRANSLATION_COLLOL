package com.livevoice.app

import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.livevoice.app.summary.SummaryController
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Nút nổi (bubble) + bảng dịch trực tiếp, vẽ đè lên app khác — kiểu "Game Space/Game Turbo".
 *
 * Vì sao phải là overlay riêng chứ không chỉ notification: người dùng đang ở trong app gọi
 * điện (Zalo/Messenger/điện thoại) mà muốn thấy bản dịch ngay tại đó. Chuyển app sang
 * LiveVoice là mất cuộc gọi — nên bản dịch phải nằm trên cửa sổ của app khác.
 *
 * Nguyên tắc:
 * - **Một nguồn sự thật duy nhất**: overlay chỉ *đọc* [SessionBus.state] và *gửi lệnh* qua
 *   Intent tới [TranslationService]. Không có state riêng, nên không thể lệch với Activity.
 * - **Không tự ý hiện**: chỉ chạy khi (a) có quyền SYSTEM_ALERT_WINDOW, (b) người dùng đã bật
 *   công tắc trong app. Thiếu quyền thì im lặng bỏ qua, không làm hỏng phiên dịch.
 * - **Fail-closed**: mọi lỗi WindowManager bị nuốt và ghi log; overlay chết không được kéo
 *   service dịch chết theo.
 *
 * Overlay KHÔNG phải foreground service — nó là service thường, sống chừng nào phiên dịch
 * còn sống, do [TranslationService] start/stop. Không giữ wakelock, không giữ micro.
 */
class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var job: Job? = null

    /** Cửa sổ bubble (luôn tồn tại khi service sống). */
    private var bubble: View? = null

    /** Cửa sổ bảng lớn; null khi đang thu gọn. */
    private var panel: View? = null

    /** View con cần cập nhật theo state. Giữ tham chiếu để không phải findViewById mỗi frame. */
    private var dotView: View? = null
    private var statusText: TextView? = null
    private var sourceText: TextView? = null
    private var targetText: TextView? = null
    private var metricsText: TextView? = null
    private var summaryStatus: TextView? = null
    private var summaryPreview: TextView? = null

    private var expanded = false

    /** Job vẽ vòng pulse quanh bubble; null khi phiên không ở trạng thái "đang nghe". */
    private var pulseJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_SHOW -> if (!Settings.canDrawOverlays(this)) {
                // Người dùng vừa thu hồi quyền, hoặc service bị start nhầm. Không crash.
                stopSelf(); return START_NOT_STICKY
            } else {
                ensureBubble()
            }
            ACTION_HIDE -> { removeAll(); stopSelf() }
        }
        // KHÔNG dùng START_STICKY: overlay sống bằng vòng đời phiên dịch. Nếu hệ thống
        // restart với intent null thì service sẽ thành xác không việc gì làm.
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        job?.cancel()
        scope.cancel()
        removeAll()
        super.onDestroy()
    }

    // ------------------------------------------------------------ bubble ----

    private fun ensureBubble() {
        if (bubble != null) return
        val size = dp(52)
        val view = FrameLayout(this).apply {
            background = ring(dp(52), dp(15), 0xE6101014.toInt(), 0xFF3DDC84.toInt())
            contentDescription = "LiveVoice — chạm để mở bảng dịch"
        }
        // Chấm trạng thái ở giữa: đổi màu theo ConnState nên liếc mắt là biết đang chạy/ lỗi.
        val dot = View(this).apply {
            background = circle(dp(18), 0xFF3DDC84.toInt())
        }
        view.addView(dot, FrameLayout.LayoutParams(dp(18), dp(18), Gravity.CENTER))
        dotView = dot
        val params = WindowManager.LayoutParams(
            size, size,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(180)
        }

        attachDrag(view, params, onTap = { togglePanel() }, onMove = {})
        runCatching { wm.addView(view, params) }
            .onFailure { android.util.Log.w(TAG, "không thêm được bubble: ${it.message}") }
        bubble = view

        observeState()
        startPulseIfListening(SessionBus.state.value)
    }

    /**
     * Hiệu ứng "đang nghe": vòng pulse lan từ bubble khi phiên đang chạy.
     * Vì sao tự vẽ bằng ValueAnimator thay vì dùng animation hệ thống: cửa sổ overlay
     * không thuộc cửa sổ Activity nên transition hệ thống không áp dụng được.
     */
    private fun startPulseIfListening(ui: UiState) {
        pulseJob?.cancel()
        if (ui.conn != ConnState.READY) {
            // Không chạy phiên → tắt pulse và trả viền về màu tĩnh của trạng thái hiện tại.
            (bubble as? FrameLayout)?.background = ring(dp(52), dp(15), 0xE6101014.toInt(), 0xFF3DDC84.toInt())
            return
        }
        pulseJob = scope.launch {
            val b = bubble ?: return@launch
            var t = 0f
            while (true) {
                t = (t + 0.04f) % 1f
                // Alpha giảm dần theo t: vòng loang ra rồi mờ dần, lặp liên tục.
                val ringSize = (dp(52) + t * dp(20)).toInt()
                // 0x66/255.0 đưa alpha về [0,1) — GradientDrawable.setStroke nhận alpha 8 bit
                // cao nhất, nhân 255 ở đây rồi shl lên khỏi che dấu thông tin.
                b.background = ringPulse(ringSize, ((1f - t) * 0x66 / 255.0).toFloat())
                b.invalidate()
                kotlinx.coroutines.delay(33) // ~30fps, đủ mượt mà không đốt CPU
            }
        }
    }

    /** Vòng pulse: fill trong suốt, chỉ viền accent alpha thay đổi. */
    private fun ringPulse(sizePx: Int, alphaFrac: Float) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setSize(sizePx, sizePx)
        setColor(Color.TRANSPARENT)
        // alphaFrac ∈ [0,1] → đổi thành 8 bit rồi shl lên byte alpha cao nhất.
        setStroke(dp(2), ((alphaFrac * 255).toInt() shl 24) or 0x3DDC84)
    }

    // ------------------------------------------------------------- panel ----

    private fun togglePanel() {
        if (expanded) collapsePanel() else expandPanel()
    }

    private fun expandPanel() {
        if (panel != null) return

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(20).toFloat()
                setColor(0xF2141418.toInt())
                setStroke(dp(1), 0x33FFFFFF)
            }
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }

        // ---- hàng tiêu đề: chấm + trạng thái + nút thu gọn ----
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val hDot = View(this).apply { background = circle(dp(9), 0xFF3DDC84.toInt()) }
        header.addView(hDot, LinearLayout.LayoutParams(dp(9), dp(9)).apply { marginEnd = dp(7) })
        dotView = hDot

        val status = TextView(this).apply {
            text = "Đang khởi động…"
            setTextColor(0xFFB0BEC5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
        }
        statusText = status
        header.addView(status, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val collapse = TextView(this).apply {
            text = "▾"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            setPadding(dp(8), dp(2), dp(2), dp(2))
            setOnClickListener { collapsePanel() }
        }
        header.addView(collapse)
        root.addView(header)

        // ---- câu gốc ----
        root.addView(label("Nghe được"))
        val src = TextView(this).apply {
            text = "—"
            setTextColor(0xFFECEFF1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            maxLines = 3
        }
        sourceText = src
        root.addView(src)

        // ---- bản dịch: to nhất, vì đây là thứ người dùng cần đọc ----
        root.addView(label("Bản dịch"))
        val tgt = TextView(this).apply {
            text = "—"
            setTextColor(0xFFFFFFFF.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
            setTypeface(typeface, Typeface.BOLD)
            maxLines = 4
        }
        targetText = tgt
        root.addView(tgt)

        val metrics = TextView(this).apply {
            text = ""
            setTextColor(0xFF78909C.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setPadding(0, dp(4), 0, dp(8))
        }
        metricsText = metrics
        root.addView(metrics)

        // ---- khu Tóm tắt: bấm mới gọi, panel chỉ hiển thị trạng thái + 3 dòng đầu ----
        root.addView(pill("Tóm tắt", 0xFF1E3A2A.toInt(), 0xFF3DDC84.toInt()) {
            // Gọi với applicationContext: service context sống đủ lâu, không dính Activity.
            SummaryController.summarize(applicationContext)
        })
        val sumStatus = TextView(this).apply {
            setTextColor(0xFF38BDF8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
        }
        summaryStatus = sumStatus
        root.addView(sumStatus)
        val sumPreview = TextView(this).apply {
            setTextColor(0xFFB0BEC5.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            maxLines = 3
        }
        summaryPreview = sumPreview
        root.addView(sumPreview)

        // ---- hàng nút: Mở app (tab Tóm tắt) / Dừng ----
        val actions = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END
        }
        actions.addView(
            pill("Mở app", 0xFF263238.toInt(), 0xFFFFFFFF.toInt()) {
                collapsePanel()
                startActivity(
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                )
            }
        )
        actions.addView(
            pill("Dừng", 0xFFC62828.toInt(), 0xFFFFFFFF.toInt()) {
                // Dừng qua đúng action của service — overlay không tự tắt micro của người khác.
                startService(
                    Intent(this, TranslationService::class.java).setAction(TranslationService.ACTION_STOP)
                )
                removeAll(); stopSelf()
            }
        )
        root.addView(actions)

        val params = WindowManager.LayoutParams(
            dp(300),
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_SECURE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(240)
        }

        // Kéo được ở vùng header, không kéo khi chạm vào nút.
        attachDrag(root, params, onTap = {}, onMove = {})

        runCatching { wm.addView(root, params) }
            .onFailure { android.util.Log.w(TAG, "không thêm được panel: ${it.message}"); return }
        panel = root
        expanded = true

        // Hiệu ứng mở: nhẹ và ngắn, không chặn thao tác.
        root.alpha = 0f
        root.animate().alpha(1f).setDuration(120).start()
        render(SessionBus.state.value)
    }

    private fun collapsePanel() {
        panel?.let { runCatching { wm.removeView(it) } }
        panel = null
        expanded = false
        // Các TextView của panel đã bị gỡ; đặt lại về bubble để render không ghi vào view chết.
        dotView = (bubble as? FrameLayout)?.getChildAt(0)
        statusText = null
        sourceText = null
        targetText = null
        metricsText = null
        summaryStatus = null
        summaryPreview = null
    }

    // ------------------------------------------------------------- state ----

    private fun observeState() {
        job?.cancel()
        job = scope.launch {
            launch {
                SessionBus.state.collect {
                    render(it)
                    // Pulse phải bật/tắt theo state, không chỉ theo vòng đời service.
                    startPulseIfListening(it)
                }
            }
            // Luồng riêng cho tóm tắt: SummaryController không đi qua SessionBus, nên không
            // có gì kích hoạt render() khi nó chuyển Running → Done.
            launch { SummaryController.state.collect { renderSummary() } }
        }
    }

    /** Vẽ lại theo state. Luôn ở main thread (scope dùng Main.immediate). */
    private fun render(ui: UiState) {
        // Bảng màu trạng thái khớp với GsTheme của app: xanh đang chạy, amber đang xử lý,
        // đỏ lỗi, xám chưa chạy.
        val color = when (ui.conn) {
            ConnState.READY -> 0xFF3DDC84.toInt()
            ConnState.CONNECTING -> 0xFFF59E0B.toInt()
            ConnState.ERROR -> 0xFFEF4444.toInt()
            else -> 0xFF78909C.toInt()
        }
        dotView?.background = circle(dp(18), color)
        statusText?.text = when (ui.conn) {
            ConnState.READY -> "Đang dịch"
            ConnState.CONNECTING -> "Đang khởi động…"
            ConnState.ERROR -> "Lỗi"
            ConnState.STOPPED -> "Đã dừng"
            ConnState.DISCONNECTED -> "Chưa chạy"
        }
        statusText?.setTextColor(color)

        if (ui.hud.sourceText.isNotEmpty()) sourceText?.text = ui.hud.sourceText
        if (ui.hud.translatedText.isNotEmpty()) targetText?.text = ui.hud.translatedText

        val m = ui.metrics
        metricsText?.text = buildString {
            if (ui.errorMsg != null) {
                append("⚠ ${ui.errorMsg}")
            } else {
                append("${m.processingLabel} ${m.e2eMs} ms")
                if (m.rtf > 0f) append(" · rtf ${"%.2f".format(m.rtf)}")
                if (m.tier.isNotEmpty()) append(" · ${m.tier}")
            }
        }
        metricsText?.setTextColor(if (ui.errorMsg != null) 0xFFEF9A9A.toInt() else 0xFF78909C.toInt())

        renderSummary()
    }

    /**
     * Khu tóm tắt trong panel: chỉ đọc state của SummaryController, không tự gọi gì.
     *
     * Vì sao phải là hàm riêng: SummaryController chạy ở thread của nó và không đẩy gì vào
     * SessionBus. Nếu chỉ vẽ trong [render] thì kết quả tóm tắt chỉ hiện khi tình cờ có một
     * câu dịch mới — đúng lỗi quan sát được trên máy: bấm "Tóm tắt", request đi, panel im lặng.
     */
    private fun renderSummary() {
        when (val s = SummaryController.state.value) {
            is SummaryController.State.Idle -> {
                summaryStatus?.text = ""
                summaryPreview?.text = ""
            }
            is SummaryController.State.Running -> {
                summaryStatus?.text = "Tóm tắt: đang chạy…"
                summaryStatus?.setTextColor(0xFF38BDF8.toInt())
                summaryPreview?.text = ""
            }
            is SummaryController.State.Done -> {
                summaryStatus?.text = "Tóm tắt: xong"
                summaryStatus?.setTextColor(0xFF3DDC84.toInt())
                // Chỉ 3 dòng đầu — panel nổi phải gọn; toàn văn ở tab Tóm tắt trong app.
                // Bỏ ký hiệu Markdown: panel dùng TextView thường nên "## Tóm tắt" sẽ hiện
                // nguyên dấu thăng, trông như lỗi.
                summaryPreview?.text = s.text.lines()
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                    .map { it.removePrefix("## ").removePrefix("- [ ]").removePrefix("- ") }
                    .take(3)
                    .joinToString("\n")
            }
            is SummaryController.State.Failed -> {
                summaryStatus?.text = "Tóm tắt: lỗi"
                summaryStatus?.setTextColor(0xFFEF4444.toInt())
                summaryPreview?.text = s.message
            }
        }
    }

    // ------------------------------------------------------------- utils ----

    /**
     * Kéo thả + tap. Ngưỡng 6 dp để phân biệt "chạm" với "run tay" — nếu không, mọi cú kéo
     * đều bị hiểu là tap và bảng mở ra ngoài ý muốn.
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun attachDrag(view: View, params: WindowManager.LayoutParams, onTap: () -> Unit, onMove: () -> Unit) {
        val threshold = dp(6)
        var downX = 0f
        var downY = 0f
        var startX = 0
        var startY = 0
        var moved = false

        view.setOnTouchListener { _, ev ->
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downX = ev.rawX; downY = ev.rawY
                    startX = params.x; startY = params.y
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = ev.rawX - downX
                    val dy = ev.rawY - downY
                    if (!moved && (kotlin.math.abs(dx) > threshold || kotlin.math.abs(dy) > threshold)) {
                        moved = true
                    }
                    if (moved) {
                        // Kẹp trong màn hình: không kẹp thì người dùng kéo bubble ra ngoài
                        // mép là mất luôn (không còn chỗ để chạm), phải tắt/bật lại phiên.
                        val dm = resources.displayMetrics
                        val maxX = (dm.widthPixels - view.width).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - view.height).coerceAtLeast(0)
                        params.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        params.y = (startY + dy.toInt()).coerceIn(0, maxY)
                        runCatching { wm.updateViewLayout(view, params) }
                        onMove()
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) onTap()
                    true
                }
                else -> false
            }
        }
    }

    private fun removeAll() {
        collapsePanel()
        bubble?.let { runCatching { wm.removeView(it) } }
        bubble = null
        dotView = null
    }

    private fun label(s: String) = TextView(this).apply {
        text = s.uppercase()
        setTextColor(0xFF78909C.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
        letterSpacing = 0.08f
        setPadding(0, dp(8), 0, dp(2))
    }

    private fun pill(text: String, bg: Int, fg: Int, onClick: () -> Unit) = TextView(this).apply {
        this.text = text
        setTextColor(fg)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
        setTypeface(typeface, Typeface.BOLD)
        gravity = Gravity.CENTER
        setPadding(dp(14), dp(8), dp(14), dp(8))
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(bg)
        }
        isClickable = true
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(8) }
    }

    private fun circle(size: Int, color: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setSize(size, size)
        setColor(color)
    }

    private fun ring(size: Int, radius: Int, fill: Int, stroke: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setSize(size, size)
        setColor(fill)
        setStroke(dp(2), stroke)
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

    private fun dp(v: Int): Int =
        (v * resources.displayMetrics.density).toInt().coerceAtLeast(1)

    companion object {
        private const val TAG = "LiveVoice/Overlay"

        const val ACTION_SHOW = "com.livevoice.OVERLAY_SHOW"
        const val ACTION_HIDE = "com.livevoice.OVERLAY_HIDE"

        /**
         * Bật overlay nếu người dùng đã cho phép. Gọi từ [TranslationService] — nghĩa là
         * overlay sống đúng bằng vòng đời phiên dịch, không có cửa sổ mồ côi.
         */
        fun show(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            // Không dùng startForegroundService: overlay KHÔNG phải foreground service, dùng
            // startForegroundService mà không gọi startForeground() trong 5 s sẽ bị ANR/crash.
            // Lúc gọi, TranslationService đã ở foreground nên startService() hợp lệ.
            runCatching {
                context.startService(
                    Intent(context, OverlayService::class.java).setAction(ACTION_SHOW)
                )
            }
        }

        fun hide(context: Context) {
            // Dùng stopService, KHÔNG dùng startService(ACTION_HIDE): hide() được gọi từ
            // TranslationService.stopSession(), mà hàm đó còn chạy trong onDestroy() —
            // startService lúc service đang chết có thể dựng lại overlay thành cửa sổ mồ
            // côi (và bị chặn khi app ở background). stopService luôn hợp lệ, và vẫn đi
            // qua onDestroy() → removeAll() nên gỡ sạch mọi cửa sổ.
            runCatching {
                context.stopService(Intent(context, OverlayService::class.java))
            }
        }
    }
}
