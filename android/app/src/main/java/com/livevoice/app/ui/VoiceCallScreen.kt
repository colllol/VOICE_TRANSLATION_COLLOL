package com.livevoice.app.ui

import android.content.ClipData
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.livevoice.app.call.CallController.CallState
import com.livevoice.app.call.CallUi
import kotlinx.coroutines.launch

/** Không giữ bản sao trạng thái cuộc gọi hay lưu mã mời vào trạng thái khôi phục. */
@Composable
internal fun VoiceCallScreen(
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
    val idle = ui.state == CallState.IDLE
    val prefs = androidx.compose.ui.platform.LocalContext.current.getSharedPreferences("lv_prefs", 0)
    var ended by remember { mutableStateOf(false) }
    val active = ui.state == CallState.CONNECTING || ui.state == CallState.CONNECTED
    val scroll = rememberScrollState()
    LaunchedEffect(ui.state, ui.error) { scroll.scrollTo(0) }
    Column(
        Modifier.fillMaxSize().verticalScroll(scroll).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            VoiceMark(Modifier.size(32.dp))
            SectionTitle("Cuộc gọi 1-1", Modifier.weight(1f))
        }
        when (ui.state) {
            CallState.IDLE -> StatusChip(GsTheme.textSecondary, "Chưa gọi")
            CallState.CONNECTING -> StatusChip(GsTheme.amber, "Đang kết nối…")
            CallState.CONNECTED -> StatusChip(GsTheme.accent, "Đã kết nối")
            CallState.FAILED -> StatusChip(GsTheme.red, "Kết nối thất bại")
        }
        if (ui.error.isNotBlank()) Notice(ui.error, GsTheme.red)
        if (ui.remoteAudio) Hint("Đã nhận luồng âm thanh từ người kia.", GsTheme.accent)
        if (!idle) {
            GsCard {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SwitchRow("Tắt micro", ui.muted, onChange = onMute)
                    SwitchRow("Loa ngoài", ui.speaker, onChange = onSpeaker)
                    OutlinedButton(onClick = { ended = true; onHangUp() }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Gác máy", color = GsTheme.red)
                    }
                }
            }
        }
        GsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                LanguagePair(ui.remoteLang, ui.myLang, onRemoteLang, onMyLang, enabled = !active,
                    allowAuto = false, sourceLabel = "Người kia nói", targetLabel = "Bạn nghe")
                SwitchRow("Đọc bản dịch", ui.readAloud, enabled = !active,
                    note = "Phát trên điện thoại của bạn.", onChange = onReadAloud)
            }
        }
        if (ui.sdpWarning.isNotBlank()) Notice(ui.sdpWarning)
        if (ui.localOffer.isNotBlank()) ShareableCode("Gửi mã mời cho người kia", ui.localOffer)
        if (ui.localAnswer.isNotBlank()) ShareableCode("Gửi mã trả lời cho người gọi", ui.localAnswer)
        if (idle) {
            Hint("Tạo mã mời để gọi, hoặc dán mã đã nhận để tham gia. Hai bên tự trao đổi mã qua tin nhắn.")
            if (ui.paste.isBlank()) PrimaryAction(if (ended && prefs.getBoolean("retry", true)) "Gọi lại · tạo mã mới" else "Tạo lời mời", onClick = onStartCall)
            else TextButton(onClick = onStartCall, modifier = Modifier.heightIn(min = 48.dp)) { Text("Tạo lời mời mới") }
        }
        OutlinedTextField(
            value = ui.paste, onValueChange = onPasteText,
            modifier = Modifier.fillMaxWidth(), minLines = 2, maxLines = 5,
            label = { Text(if (idle) "Mã mời" else "Mã trả lời") },
            placeholder = { Text("Dán mã LV1.…") },
            shape = GsTheme.control,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = FontFamily.Monospace),
        )
        if (idle && ui.paste.isNotBlank()) PrimaryAction("Nhận cuộc gọi", onClick = onAccept)
        if (!idle) PrimaryAction("Áp dụng mã trả lời", enabled = ui.paste.isNotBlank(), onClick = onApplyAnswer)
        Hint("Cuộc gọi dùng WebRTC. Hai máy cần cùng mạng hoặc có máy chủ TURN. Lời người kia được dịch trên điện thoại này.")
    }
}

@Composable
private fun ShareableCode(title: String, code: String) {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    var expanded by remember(code) { mutableStateOf(false) }
    var copied by remember(code) { mutableStateOf<Boolean?>(null) }
    GsCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title, fontWeight = FontWeight.SemiBold)
            OutlinedButton(
                onClick = {
                    scope.launch {
                        copied = runCatching {
                            clipboard.setClipEntry(ClipEntry(ClipData.newPlainText("LiveVoice SDP", code)))
                        }.isSuccess
                    }
                },
                modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
            ) { Text(if (copied == true) "Đã sao chép" else "Sao chép toàn bộ mã") }
            if (copied == false) Notice("Không sao chép được. Mở mã để chọn văn bản thủ công.")
            TextButton(onClick = { expanded = !expanded }, modifier = Modifier.heightIn(min = 48.dp)) {
                Text(if (expanded) "Ẩn mã" else "Xem mã đầy đủ")
            }
            if (expanded) SelectionContainer {
                Text(code, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
            }
        }
    }
}