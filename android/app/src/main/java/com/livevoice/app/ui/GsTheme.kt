package com.livevoice.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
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
    val bgTop = Color(0xFF0B0B0F)
    val bgBottom = Color(0xFF111318)

    // Thẻ "kính mờ": nền hơi sáng hơn nền, viền 1dp rất mờ, không đổ bóng nặng.
    val cardBg = Color(0xFF16181D)
    val cardBorder = Color(0xFF24272E)

    // Accent chính: xanh lá neon — reserved cho "đang chạy/đang dịch".
    val accent = Color(0xFF3DDC84)

    // Phụ trợ: cyan dữ liệu, amber cảnh báo, đỏ lỗi/dừng.
    val cyan = Color(0xFF38BDF8)
    val amber = Color(0xFFF59E0B)
    val red = Color(0xFFEF4444)

    // Chữ: hai mức, mức phụ vẫn ≥ 4.5:1 trên nền #16181D (đã kiểm tương phản).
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
        shape = RoundedCornerShape(20.dp),
        colors = CardDefaults.cardColors(containerColor = GsTheme.cardBg),
        // Không viền bằng CardDefaults.borderStroke vì cần alpha thấp — dùng Border bên ngoài.
        elevation = CardDefaults.cardElevation(defaultElevation = 0.dp),
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .border(1.dp, GsTheme.cardBorder, RoundedCornerShape(20.dp))
                .background(
                    Brush.verticalGradient(
                        listOf(Color.White.copy(alpha = 0.03f), Color.Transparent)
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
