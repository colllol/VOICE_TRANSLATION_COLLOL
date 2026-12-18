package com.livevoice.app.call

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Giao diện màn hình cuộc gọi 1-1 — **chỉ vẽ**, không sở hữu gì.
 *
 * Toàn bộ trạng thái nằm trong [CallUi] do `com.livevoice.app.CallActivity` giữ, và mọi thao tác
 * đi ra qua callback. Nhờ vậy lớp `call` không phụ thuộc vòng đời Activity: xoay máy, màn hình tắt
 * hay Activity bị huỷ đều không làm rớt cuộc gọi (đúng lý do F6 yêu cầu vòng đời FGS gắn với cuộc
 * gọi chứ không gắn với UI).
 */
@Composable
internal fun CallScreen(
    ui: CallUi,
    onMyLang: (String) -> Unit,
    onRemoteLang: (String) -> Unit,
    onReadAloud: (Boolean) -> Unit,
    onPasteText: (String) -> Unit,
    onStartCall: () -> Unit,
    onAccept: () -> Unit,
    onApplyAnswer: () -> Unit,
    onMute: (Boolean) -> Unit,
    onSpeaker: (Boolean) -> Unit,
    onHangUp: () -> Unit,
) {
    val idle = ui.state == CallController.CallState.IDLE
    val active = ui.state == CallController.CallState.CONNECTING ||
        ui.state == CallController.CallState.CONNECTED

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            "Cuộc gọi 1-1",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = Color(0xFFE8EAED),
        )
        Text(
            "Audio hai chiều trực tiếp máy-tới-máy, không qua máy chủ thoại. " +
                "Trao đổi SDP thủ công: gửi chuỗi của mình, dán chuỗi của người kia.",
            fontSize = 12.sp,
            color = Color(0xFF9AA0A6),
        )

        Text("Trạng thái: ${stateLabel(ui.state)}", fontSize = 13.sp, color = Color(0xFFE8EAED))
        if (ui.remoteAudio) {
            Text("Đã nhận được tiếng của người kia", fontSize = 12.sp, color = Color(0xFF3DDC84))
        }

        // --- Ngôn ngữ: bên kia nói gì -> mình đọc tiếng gì -------------------------------
        Text("Người kia nói", fontSize = 12.sp, color = Color(0xFF9AA0A6))
        LangPicker(ui.remoteLang, !active, onRemoteLang)
        Text("Mình nghe bằng", fontSize = 12.sp, color = Color(0xFF9AA0A6))
        LangPicker(ui.myLang, !active, onMyLang)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(checked = ui.readAloud, onCheckedChange = onReadAloud, enabled = !active)
            Spacer(Modifier.width(8.dp))
            Text(
                "Đọc bản dịch bằng loa máy (chỉ mình nghe — AEC khử nên bên kia không nghe được)",
                fontSize = 11.sp,
                color = Color(0xFF9AA0A6),
            )
        }

        if (idle) {
            Button(onClick = onStartCall, modifier = Modifier.fillMaxWidth()) {
                Text("Gọi — tạo lời mời")
            }
        }

        // --- Chuỗi của tôi -------------------------------------------------------------
        if (ui.localOffer.isNotEmpty()) {
            ShareableCode("Gửi chuỗi này cho người kia", ui.localOffer)
        }
        if (ui.localAnswer.isNotEmpty()) {
            ShareableCode("Gửi câu trả lời này lại cho người gọi", ui.localAnswer)
        }

        // --- Chuỗi của người kia -------------------------------------------------------
        OutlinedTextField(
            value = ui.paste,
            onValueChange = onPasteText,
            modifier = Modifier.fillMaxWidth(),
            minLines = 3,
            maxLines = 8,
            label = {
                Text(
                    if (idle) "Dán lời mời của người kia (LV1.…)"
                    else "Dán câu trả lời của người kia (LV1.…)",
                    fontSize = 12.sp,
                )
            },
            textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
        )
        if (idle) {
            Button(
                onClick = onAccept,
                modifier = Modifier.fillMaxWidth(),
                enabled = ui.paste.isNotBlank(),
            ) { Text("Nhận cuộc gọi") }
        } else {
            OutlinedButton(
                onClick = onApplyAnswer,
                modifier = Modifier.fillMaxWidth(),
                enabled = ui.paste.isNotBlank(),
            ) { Text("Áp dụng câu trả lời") }
        }

        // --- Điều khiển trong cuộc gọi -------------------------------------------------
        if (active || ui.state == CallController.CallState.FAILED) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = ui.muted, onCheckedChange = onMute)
                Spacer(Modifier.width(8.dp))
                Text("Tắt micro", fontSize = 12.sp, color = Color(0xFFE8EAED))
                Spacer(Modifier.width(20.dp))
                Switch(checked = ui.speaker, onCheckedChange = onSpeaker)
                Spacer(Modifier.width(8.dp))
                Text("Loa ngoài", fontSize = 12.sp, color = Color(0xFFE8EAED))
            }
            OutlinedButton(onClick = onHangUp, modifier = Modifier.fillMaxWidth()) {
                Text("Gác máy")
            }
        }

        if (ui.error.isNotEmpty()) {
            Text(ui.error, fontSize = 12.sp, color = Color(0xFFFF6B6B))
        }
        // Cảnh báo độ dài chuỗi SDP: khác màu lỗi vì cuộc gọi vẫn dùng được, chỉ là kênh gửi
        // (chat) có thể không chở nổi chuỗi này.
        if (ui.sdpWarning.isNotEmpty()) {
            Text(ui.sdpWarning, fontSize = 12.sp, color = Color(0xFFFFC857))
        }
        Spacer(Modifier.height(8.dp))
        Text(
            "Lưu ý: hai máy phải cùng một mạng hoặc có TURN thì mới nối được. " +
                "Tiếng của người kia được dịch ngay trên máy này — không gửi âm thanh đi đâu.",
            fontSize = 11.sp,
            color = Color(0xFF9AA0A6),
        )
    }
}

@Composable
private fun ShareableCode(title: String, code: String) {
    // Dùng ClipboardManager của framework qua LocalContext: `LocalClipboardManager` của Compose
    // đã deprecated (chuyển sang API suspend). Ở đây chỉ cần chép một chuỗi ngắn, không cần
    // suspend, nên đường framework là đủ và không sinh cảnh báo biên dịch.
    val context = LocalContext.current
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(title, fontSize = 12.sp, color = Color(0xFF9AA0A6))
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("LiveVoice SDP", code))
            }) {
                Text("Sao chép", fontSize = 12.sp)
            }
        }
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF1B1F23))
                .padding(10.dp),
        ) {
            SelectionContainer {
                Text(
                    code,
                    fontSize = 11.sp,
                    fontFamily = FontFamily.Monospace,
                    color = Color(0xFFE8EAED),
                )
            }
        }
    }
}

@Composable
private fun LangPicker(selected: String, enabled: Boolean, onSelect: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = CALL_LANGS.firstOrNull { it.first == selected }?.second ?: selected
    Box {
        OutlinedButton(onClick = { open = true }, enabled = enabled) {
            Text(label, fontSize = 13.sp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            CALL_LANGS.forEach { (code, name) ->
                DropdownMenuItem(
                    text = { Text(name, fontSize = 13.sp) },
                    onClick = {
                        open = false
                        onSelect(code)
                    },
                )
            }
        }
    }
}

private fun stateLabel(state: CallController.CallState): String = when (state) {
    CallController.CallState.IDLE -> "chưa gọi"
    CallController.CallState.CONNECTING -> "đang kết nối"
    CallController.CallState.CONNECTED -> "đã kết nối"
    CallController.CallState.FAILED -> "lỗi"
}

/** 6 ngôn ngữ dự án cam kết hỗ trợ (`engine/livevoice_engine/langs.py`), bỏ "auto". */
private val CALL_LANGS = listOf(
    "vi" to "Tiếng Việt",
    "en" to "English",
    "zh" to "中文",
    "ja" to "日本語",
    "ko" to "한국어",
    "de" to "Deutsch",
)

/** Toàn bộ trạng thái màn hình gọi. Một khối để `ui = ui.copy(...)` không lệch nhịp. */
internal data class CallUi(
    val state: CallController.CallState = CallController.CallState.IDLE,
    val localOffer: String = "",
    val localAnswer: String = "",
    /**
     * Cảnh báo về độ dài chuỗi SDP đã mã hoá (R2-4). Rỗng khi chuỗi vừa ngưỡng.
     *
     * Vì sao phải hiện: chuỗi quá dài thì ứng dụng chat cắt hoặc từ chối dán, người dùng chỉ
     * thấy "kết nối mãi không được" mà không biết vì sao. Chuỗi **không** bị cắt ở đây.
     */
    val sdpWarning: String = "",
    val paste: String = "",
    val error: String = "",
    val muted: Boolean = false,
    val speaker: Boolean = false,
    val remoteAudio: Boolean = false,
    val myLang: String = "vi",
    val remoteLang: String = "en",
    val readAloud: Boolean = true,
)