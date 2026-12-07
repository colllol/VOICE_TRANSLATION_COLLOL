package com.livevoice.app.ui

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.semantics.contentDescription
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Bảng màu kiểu Xiaomi Game Space áp cho app dịch thoại.
 *
 * Vì sao cố định giá trị thay vì dùng MaterialTheme mặc định: mặc định của Material3 có nền
 * trắng/tím nhạt — app dịch thoại cần chạy trong phòng tối cạnh cuộc gọi, nền tối sâu giảm
 * chói mắt và trông "thiết bị game". Đổi màu phải qua đây để các màn hình không lệch nhau.
 */
object GsTheme {
    // Nền: gần đen, hai tầng để có chiều sâu kiểu launcher game.
    val bgTop = Color(0xFF07070B)
    val bgBottom = Color(0xFF0E1015)

    // Thẻ "kính mờ": nền hơi sáng hơn nền, viền 1dp rất mờ, không đổ bóng nặng.
    val cardBg = Color(0xFF14161B)
    val cardBorder = Color(0xFF262A33)

    // Accent chính: xanh lá neon — reserved cho "đang chạy/đang dịch".
    val accent = Color(0xFF3DDC84)
    // Accent nhạt để tô nền chip/viền glow mà không chói.
    val accentSoft = Color(0x143DDC84)

    // Phụ trợ: cyan dữ liệu, amber cảnh báo, đỏ lỗi/dừng.
    val cyan = Color(0xFF38BDF8)
    val amber = Color(0xFFF59E0B)
    val red = Color(0xFFEF4444)

    // Chữ: hai mức, mức phụ vẫn ≥ 4.5:1 trên nền #14161B (đã kiểm tương phản).
    val textPrimary = Color(0xFFE8EAED)
    val textSecondary = Color(0xFFA8ADB8)
    val textHint = Color(0xFF8B909C)

    /** Nền của control bị vô hiệu — đủ sáng để thấy khung, đủ tối để không giả là đang bật. */
    val disabledBg = Color(0xFF23262D)
}

/**
 * Thẻ kiểu Game Space: gradient alpha rất nhẹ tạo cảm giác kính mờ + viền 1dp.
 * Không dùng elevation vì bóng đổ nặng trên nền tối trông bẩn và tốn GPU vô ích.
 */
@Composable
fun GsCard(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    Card(
        modifier = modifier,
        shape = RoundedCornerShape(24.dp),
        colors = CardDefaults.cardColors(containerColor = GsTheme.cardBg),
        // Không viền bằng CardDefaults.borderStroke vì cần alpha thấp — dùng Border bên ngoài.
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .border(1.dp, GsTheme.cardBorder, RoundedCornerShape(24.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.045f), Color.Transparent)
                    )
                )
        ) {
            content()
        }
    }
}

/** Chip trạng thái "chấm + chữ" ở đầu mỗi màn hình, kiểu Game Space. */
@Composable
fun StatusChip(dotColor: Color, label: String) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .background(Color.White.copy(alpha = 0.06f), RoundedCornerShape(999.dp))
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Box(
            Modifier
                .size(8.dp)
                .background(dotColor, CircleShape)
        )
        Text(
            label,
            color = dotColor,
            fontSize = 12.sp,
            modifier = Modifier.padding(start = 6.dp),
        )
    }
}

/**
 * Công tắc tự tạo kiểu Game Space thay cho Switch mặc định của Material3.
 *
 * Vì sao không dùng Switch thường: thumb trắng + track accent khi bật là ngôn ngữ hình ảnh
 * của Xiaomi; Switch M3 trên nền tối hiện màu tím nhạt, lạc quẻ với bảng màu của app.
 */
@Composable
fun GsSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    description: String,
) {
    // Vùng chạm ≥ 48dp: chỉ có track nhỏ thì người dùng khó bấm, nên mở rộng vùng bấm
    // bằng padding trong khi track vẽ 44x24.
    Box(
        modifier = modifier
            .size(48.dp, 48.dp)
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
                enabled = enabled,
            ) { onCheckedChange(!checked) }
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(44.dp, 24.dp)) {
            // Track: đổi màu theo trạng thái; màu tắt là xám đậm, không dùng viền.
            drawRoundRect(
                color = if (checked) GsTheme.accent else Color(0xFF2A2E36),
                cornerRadius = androidx.compose.ui.geometry.CornerRadius(12.dp.toPx()),
            )
            // Thumb trắng lệch trái/phải — dùng fill tròn đơn giản, không cần shadow.
            val r = 9.dp.toPx()
            val cx = if (checked) size.width - r - 3.dp.toPx() else r + 3.dp.toPx()
            drawCircle(Color.White, radius = r, center = Offset(cx, size.height / 2))
        }
    }
}

// ------------------------------------------------------------- icons ----
// Icon vẽ tay bằng Canvas: app không được thêm asset ngoài, mà icon path vector đơn giản
// cũng đủ nhận diện ở 24dp. Mỗi icon nhận màu để sáng lên khi tab đang chọn.

@Composable
fun IconTranslate(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        // Hai mũi tên ngược chiều: ký hiệu "dịch hai chiều".
        val w = size.width; val h = size.height; val s = w / 24f
        fun arrowLeft(y: Float, color: Color) {
            drawLine(color, Offset(4 * s, y), Offset(20 * s, y), strokeWidth = 2 * s, cap = StrokeCap.Round)
            drawLine(color, Offset(4 * s, y), Offset(8 * s, y - 3 * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
            drawLine(color, Offset(4 * s, y), Offset(8 * s, y + 3 * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
        }
        arrowLeft(9 * s, tint)
        fun arrowRight(y: Float) {
            drawLine(tint, Offset(4 * s, y), Offset(20 * s, y), strokeWidth = 2 * s, cap = StrokeCap.Round)
            drawLine(tint, Offset(20 * s, y), Offset(16 * s, y - 3 * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
            drawLine(tint, Offset(20 * s, y), Offset(16 * s, y + 3 * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
        }
        arrowRight(16 * s)
    }
}

@Composable
fun IconHistory(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width; val h = size.height; val s = w / 24f
        // Đồng hồ xoay ngược: vòng tròn + kim + vạch đuôi.
        drawCircle(tint, radius = 8 * s, center = Offset(12 * s, 13 * s), style = Stroke(2 * s))
        drawLine(tint, Offset(12 * s, 13 * s), Offset(12 * s, 8 * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
        drawLine(tint, Offset(12 * s, 13 * s), Offset(16 * s, 13 * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
        drawLine(tint, Offset(4 * s, 5 * s), Offset(8 * s, 3.5f * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
        drawLine(tint, Offset(20 * s, 5 * s), Offset(16 * s, 3.5f * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
    }
}

@Composable
fun IconSpark(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        // Tia lửa/tinh tự: hình sao 4 cánh — gợi "AI tóm tắt".
        val w = size.width; val s = w / 24f
        val path = Path().apply {
            moveTo(12 * s, 2 * s)
            quadraticBezierTo(13 * s, 11 * s, 22 * s, 12 * s)
            quadraticBezierTo(13 * s, 13 * s, 12 * s, 22 * s)
            quadraticBezierTo(11 * s, 13 * s, 2 * s, 12 * s)
            quadraticBezierTo(11 * s, 11 * s, 12 * s, 2 * s)
            close()
        }
        drawPath(path, tint)
    }
}

@Composable
fun IconGear(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        val w = size.width; val s = w / 24f
        // Bánh răng rút gọn: vòng tròn + 8 răng — đủ nhận diện ở 24dp.
        drawCircle(tint, radius = 6 * s, center = Offset(12 * s, 12 * s), style = Stroke(2 * s))
        for (i in 0 until 8) {
            // Tự tính cos/sin bằng kotlin.math thay vì Math.* (Double) — trộn Float mà
            // không phải toFloat() ở mỗi phép nhân.
            val rad = (i * 45f) * (PI.toFloat() / 180f)
            val cosf = cos(rad)
            val sinf = sin(rad)
            val c = 12 * s
            val r1 = 7.5f * s
            val r2 = 10f * s
            drawLine(
                tint,
                Offset(c + r1 * cosf, c + r1 * sinf),
                Offset(c + r2 * cosf, c + r2 * sinf),
                strokeWidth = 2 * s,
                cap = StrokeCap.Round,
            )
        }
        drawCircle(tint, radius = 2 * s, center = Offset(12 * s, 12 * s))
    }
}

@Composable
fun IconMic(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        // Micro: viên nang + vòng cung giá + chân đế — ký hiệu "đang nghe" chuẩn nhất.
        val s = size.width / 24f
        // Thân micro (viên nang dọc từ y=3 tới y=13).
        drawRoundRect(
            color = tint,
            topLeft = Offset(9 * s, 3 * s),
            size = androidx.compose.ui.geometry.Size(6 * s, 10 * s),
            cornerRadius = androidx.compose.ui.geometry.CornerRadius(3 * s, 3 * s),
        )
        // Vòng cung giá đỡ: nửa vòng dưới từ (6,10) qua (12,17) tới (18,10).
        drawArc(
            color = tint,
            startAngle = 0f,
            sweepAngle = 180f,
            useCenter = false,
            topLeft = Offset(6 * s, 10 * s),
            size = androidx.compose.ui.geometry.Size(12 * s, 7 * s),
            style = Stroke(2 * s),
        )
        // Chân đế + trục.
        drawLine(tint, Offset(12 * s, 17 * s), Offset(12 * s, 20 * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
        drawLine(tint, Offset(8 * s, 20 * s), Offset(16 * s, 20 * s), strokeWidth = 2 * s, cap = StrokeCap.Round)
    }
}

/** Hàng dưới cùng của tab chọn — dùng chung cho bottom bar và dropdown cài đặt. */
@Composable
fun TabIcon(
    selected: Boolean,
    description: String,
    icon: @Composable (Color) -> Unit,
) {
    val tint = if (selected) GsTheme.accent else GsTheme.textSecondary
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
        modifier = Modifier
            .height(48.dp)
            .semantics { contentDescription = description },
    ) {
        Box(Modifier.size(24.dp)) { icon(tint) }
    }
}

// ------------------------------------------------- animation helpers ----
// Hiện đại hoá UX = chuyển động có mục đích: trạng thái "sống" phải tự thở,
// nội dung mới phải trượt vào có trễ (stagger) thay vì hiện simultaneously.

/**
 * Chấm trạng thái có nhịp "ping" — sóng tròn lan ra rồi mờ dần quanh chấm.
 * Chỉ chạy khi [active]; khi inactive chấm đứng yên (tiết kiệm redraw).
 */
@Composable
fun PulsingDot(color: Color, active: Boolean, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "pulseDot")
    val ping by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(1400, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "ping",
    )
    Box(modifier.size(10.dp), contentAlignment = Alignment.Center) {
        if (active) {
            // Sóng lan: kích thước và alpha theo pha ping; alpha = 1..0.
            Box(
                Modifier
                    .size((10 + 16 * ping).dp)
                    .background(color.copy(alpha = (1f - ping) * 0.45f), CircleShape)
            )
        }
        Box(Modifier.size(8.dp).background(color, CircleShape))
    }
}

/**
 * Orb mic "thở": scale nhẹ + glow thay đổi liên tục khi [active] (đang nghe).
 * Khi không chạy chỉ hiện orb tĩnh — nền tối không cần animation phá sự tập trung.
 */
@Composable
fun BreathingOrb(active: Boolean, modifier: Modifier = Modifier) {
    val transition = rememberInfiniteTransition(label = "orb")
    val breathe by transition.animateFloat(
        initialValue = 1f,
        targetValue = 1.05f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "breathe",
    )
    val glow by transition.animateFloat(
        initialValue = 0.30f,
        targetValue = 0.55f,
        animationSpec = infiniteRepeatable(
            animation = tween(1600, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "glow",
    )
    val scale = if (active) breathe else 1f
    val glowAlpha = if (active) glow else 0.18f

    Box(modifier.size(148.dp), contentAlignment = Alignment.Center) {
        // Vầng sáng phía sau orb: hai vòng tròn alpha thấp chồng nhau tạo gradient mềm.
        Box(
            Modifier
                .size(148.dp)
                .graphicsAlpha(glowAlpha)
                .background(
                    Brush.radialGradient(
                        listOf(GsTheme.accent.copy(alpha = 0.5f), Color.Transparent),
                    ),
                    CircleShape,
                )
        )
        Box(
            Modifier
                .size(128.dp)
                .rotatingGlow(active, GsTheme.accent)
                .graphicsScale(scale)
                .background(
                    Brush.radialGradient(
                        listOf(Color(0xFF26313F), Color(0xFF141922)),
                    ),
                    CircleShape,
                )
                .border(1.5.dp, GsTheme.accent.copy(alpha = 0.45f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            IconMic(GsTheme.accent, Modifier.size(44.dp))
        }
    }
}

/**
 * Wrappers nhỏ vì Compose không cho chain `graphicsLayer` giá trị động trực tiếp
 * mà phải qua lambda — bọc để lời gọi ở màn hình gọn.
 */
private fun Modifier.graphicsAlpha(a: Float): Modifier =
    this.graphicsLayer { alpha = a }

private fun Modifier.graphicsScale(s: Float): Modifier =
    this.graphicsLayer { scaleX = s; scaleY = s }

/**
 * Nhấn co giãn: scale xuống 0.96 khi đang giữ, nảy về 1 khi thả bằng spring.
 * Vì sao spring thay tween: hành vi vật lý (overshoot nhẹ) là ngôn ngữ "nhấn được"
 * mà tween tuyến tính không có; dùng cho mọi nút chính của app.
 */
@Composable
fun Modifier.pressScale(
    interactionSource: MutableInteractionSource,
    pressedScale: Float = 0.96f,
): Modifier {
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = tween(120),
        label = "pressScale",
    )
    return this.graphicsLayer {
        scaleX = scale
        scaleY = scale
    }
}

/**
 * Vòng glow quay quanh viền tròn — hiệu ứng "radar" cho orb đang nghe.
 * Chỉ chạy khi [active]; inactive vẽ viền tĩnh (không animation, tiết kiệm pin).
 */
@Composable
fun Modifier.rotatingGlow(active: Boolean, color: Color, modifier: Modifier = Modifier): Modifier {
    val transition = rememberInfiniteTransition(label = "glowRing")
    val sweep by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(2200, easing = LinearEasing),
            repeatMode = RepeatMode.Restart,
        ),
        label = "sweep",
    )
    return this.drawBehind {
        if (!active) {
            drawCircle(color.copy(alpha = 0.35f), radius = size.minDimension / 2f, style = Stroke(2.dp.toPx()))
            return@drawBehind
        }
        // Cung sáng quay: vẽ 1/4 vòng, alpha theo vị trí để đầu cung sáng đuôi mờ.
        val radius = size.minDimension / 2f - 2.dp.toPx()
        val sweepAngle = 90f
        for (i in 0 until 24) {
            val start = sweep + i * (sweepAngle / 24f)
            val alpha = (1f - i / 24f) * 0.55f
            drawArc(
                color = color.copy(alpha = alpha),
                startAngle = start,
                sweepAngle = sweepAngle / 24f + 2f,
                useCenter = false,
                style = Stroke(2.5.dp.toPx()),
            )
        }
    }
}

/**
 * Entrée staggered cho nội dung tab: mỗi block trượt lên + fade vào với độ trễ
 * theo [index]. Dùng cho các card của màn Dịch để màn hình "mở" tuần tự thay vì
 * mọi thứ hiện cùng lúc — cảm giác ứng dụng nhẹ nhàng, có chủ đích.
 *
 * Vì sao tự viết bằng MutableTransitionState thay vì animateEnterExit: enter/exit
 * animation chỉ tồn tại trong AnimatedVisibility/AnimatedContent scope; các card ở
 * đây nằm trong Column thường nên phải tự lái một transition chạy một lần khi
 * composition mới xuất hiện.
 */
@Composable
fun Modifier.staggerIn(index: Int): Modifier {
    // LaunchedEffect + Animatable: chạy một lần 0 -> 1 khi composition xuất hiện,
    // có delay theo index để các card vào tuần tự (stagger). Animatable là API
    // đơn giản nhất cho transition "một lần chạy rồi dừng" như enter animation.
    val anim = remember { androidx.compose.animation.core.Animatable(0f) }
    androidx.compose.runtime.LaunchedEffect(Unit) {
        kotlinx.coroutines.delay(index.coerceIn(0, 8) * 55L)
        anim.animateTo(
            1f,
            androidx.compose.animation.core.tween(320, easing = FastOutSlowInEasing),
        )
    }
    return this.graphicsLayer {
        alpha = anim.value
        translationY = (1f - anim.value) * 40f
    }
}
