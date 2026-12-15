package com.livevoice.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/** Nền mực cố định để cả biểu mẫu, hộp thoại và bảng dịch dùng cùng độ tương phản. */
object GsTheme {
    val ink = Color(0xFF081521)
    val cardBg = Color(0xFF112536)
    val raised = Color(0xFF1A3548)
    val cardBorder = Color(0xFF2B4456)
    val outline = Color(0xFF7894A7)
    val textPrimary = Color(0xFFF0F7FA)
    val textSecondary = Color(0xFFB9CDD8)
    val textHint = Color(0xFF9FB9C9)
    val accent = Color(0xFF5BE6CF)
    val onAccent = Color(0xFF042B30)
    val accentSoft = Color(0xFF134348)
    val cyan = Color(0xFF92D7FF)
    val amber = Color(0xFFFFCF89)
    val red = Color(0xFFFFA5A7)
    val onRed = Color(0xFF490F1B)
    val disabledBg = Color(0xFF263C4D)
    val panel = RoundedCornerShape(20.dp)
    val control = RoundedCornerShape(14.dp)

    val colors = darkColorScheme(
        primary = accent, onPrimary = onAccent,
        primaryContainer = accentSoft, onPrimaryContainer = accent,
        secondary = cyan, onSecondary = ink,
        secondaryContainer = raised, onSecondaryContainer = textPrimary,
        background = ink, onBackground = textPrimary,
        surface = cardBg, onSurface = textPrimary,
        surfaceVariant = raised, onSurfaceVariant = textSecondary,
        surfaceContainer = cardBg, surfaceContainerHigh = raised,
        surfaceContainerHighest = raised, surfaceTint = Color.Transparent,
        outline = outline, outlineVariant = cardBorder,
        error = red, onError = onRed,
    )
}

@Composable
fun LiveVoiceTheme(content: @Composable () -> Unit) {
    val prefs = LocalContext.current.getSharedPreferences("lv_prefs", 0)
    val tint = remember { mutableStateOf(prefs.getInt("tint", 0)) }
    val background = when (tint.value) {
        1 -> Color(0xFF062D29)
        2 -> Color(0xFF241B39)
        else -> GsTheme.ink
    }
    MaterialTheme(colorScheme = GsTheme.colors.copy(background = background)) {
        Surface(Modifier.fillMaxSize(), color = background) {
            Box(Modifier.fillMaxSize().safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
                Box(Modifier.widthIn(max = 608.dp).fillMaxSize()) { CompositionLocalProvider(LocalTint provides tint) { content() } }
            }
        }
    }
}

@Composable
fun GsCard(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        modifier.fillMaxWidth(), shape = GsTheme.panel, color = GsTheme.cardBg,
        border = BorderStroke(1.dp, GsTheme.cardBorder),
    ) { content() }
}

@Composable
fun SectionTitle(label: String, modifier: Modifier = Modifier) {
    Text(label, modifier.semantics { heading() }, fontSize = 18.sp, lineHeight = 24.sp,
        fontWeight = FontWeight.SemiBold)
}

@Composable
fun Hint(text: String, color: Color = GsTheme.textSecondary, modifier: Modifier = Modifier) {
    Text(text, modifier, color = color, fontSize = 14.sp, lineHeight = 20.sp)
}

@Composable
fun StatusChip(dotColor: Color, label: String) {
    Row(
        Modifier.semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
            .background(dotColor.copy(alpha = 0.1f), RoundedCornerShape(16.dp))
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.size(8.dp).background(dotColor, CircleShape))
        Text(label, color = dotColor, fontSize = 13.sp, lineHeight = 18.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun Notice(text: String, color: Color = GsTheme.amber) {
    Hint(text, color, Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }
        .background(color.copy(alpha = 0.08f), GsTheme.control).padding(12.dp))
}

@Composable
fun PrimaryAction(
    label: String,
    enabled: Boolean = true,
    stop: Boolean = false,
    icon: (@Composable () -> Unit)? = null,
    onClick: () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        shape = RoundedCornerShape(18.dp),
        colors = ButtonDefaults.buttonColors(
            containerColor = if (stop) GsTheme.red else GsTheme.accent,
            contentColor = if (stop) GsTheme.onRed else GsTheme.onAccent,
            disabledContainerColor = GsTheme.disabledBg, disabledContentColor = GsTheme.textSecondary,
        ),
    ) {
        if (icon != null) {
            icon()
            Spacer(Modifier.width(8.dp))
        }
        Text(label, fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.Bold,
            textAlign = TextAlign.Center)
    }
}

/** Một vùng chạm cho cả nhãn lẫn công tắc, tránh TalkBack đọc hai lần. */
@Composable
fun SwitchRow(
    label: String,
    checked: Boolean,
    enabled: Boolean = true,
    note: String? = null,
    onChange: (Boolean) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(GsTheme.control)
            .toggleable(checked, enabled, Role.Switch, onChange).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(Modifier.weight(1f)) {
            Text(label, fontWeight = FontWeight.Medium, color = if (enabled) GsTheme.textPrimary else GsTheme.textHint)
            if (note != null) Hint(note)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}

@Composable
fun <T> Choices(
    options: List<Pair<T, String>>,
    selected: T,
    enabled: Boolean = true,
    icon: (@Composable (T, Color) -> Unit)? = null,
    onPick: (T) -> Unit,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val textWidth = maxWidth.value / options.size / LocalDensity.current.fontScale
        val stacked = textWidth < 76f
        val choice: @Composable (Modifier, T, String) -> Unit = { modifier, value, label ->
            val active = selected == value
            val tint = if (active) GsTheme.accent else GsTheme.textSecondary
            Row(
                modifier.heightIn(min = 48.dp).clip(GsTheme.control)
                    .background(if (active) GsTheme.accentSoft else Color.Transparent)
                    .selectable(active, enabled, Role.RadioButton) { onPick(value) }
                    .padding(horizontal = 4.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            ) {
                if (icon != null && (stacked || textWidth >= 136f)) icon(value, tint)
                Text(label, color = tint, textAlign = TextAlign.Center, fontSize = 15.sp,
                    lineHeight = 20.sp, fontWeight = if (active) FontWeight.Bold else FontWeight.Normal)
            }
        }
        val rail = Modifier.fillMaxWidth().selectableGroup()
            .background(GsTheme.ink, RoundedCornerShape(18.dp)).padding(4.dp)
        if (stacked) {
            Column(rail) { options.forEach { (value, label) -> choice(Modifier.fillMaxWidth(), value, label) } }
        } else {
            Row(rail) { options.forEach { (value, label) -> choice(Modifier.weight(1f), value, label) } }
        }
    }
}

/** Dấu nhận diện tĩnh, không mô phỏng mức âm thanh từ micro. */
@Composable
fun VoiceMark(modifier: Modifier = Modifier, tint: Color = GsTheme.accent) {
    Canvas(modifier) {
        val s = size.minDimension / 32f
        listOf(4, 12, 22, 10, 18, 6).forEachIndexed { i, h ->
            val x = (3.5f + i * 5) * s
            drawLine(tint, Offset(x, center.y - h * s / 2), Offset(x, center.y + h * s / 2),
                strokeWidth = 3.2f * s, cap = StrokeCap.Round)
        }
    }
}

@Composable
fun Chevron(expanded: Boolean, modifier: Modifier = Modifier) {
    Canvas(modifier.size(20.dp)) {
        val step = size.width / 4
        val rise = if (expanded) step else -step
        val tip = Offset(center.x, center.y - rise / 2)
        for (side in listOf(-1, 1)) {
            drawLine(GsTheme.textSecondary, tip, tip + Offset(side * step, rise),
                strokeWidth = 2.dp.toPx(), cap = StrokeCap.Round)
        }
    }
}

@Composable
fun IconTranslate(tint: Color, modifier: Modifier = Modifier) {
    Canvas(modifier) {
        // Hai mũi tên ngược chiều: ký hiệu "dịch hai chiều".
        val s = size.width / 24f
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
        val s = size.width / 24f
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
            quadraticTo(13 * s, 11 * s, 22 * s, 12 * s)
            quadraticTo(13 * s, 13 * s, 12 * s, 22 * s)
            quadraticTo(11 * s, 13 * s, 2 * s, 12 * s)
            quadraticTo(11 * s, 11 * s, 12 * s, 2 * s)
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
internal val LocalTint = compositionLocalOf<MutableState<Int>> { error("LiveVoiceTheme required") }
