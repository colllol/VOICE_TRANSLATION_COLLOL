package com.livevoice.app.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.CreateDocument
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.livevoice.app.CallActivity
import com.livevoice.app.summary.SummaryWord
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
internal fun TranslationSettings() {
    val ctx = LocalContext.current
    val prefs = remember(ctx) { ctx.getSharedPreferences("lv_prefs", 0) }
    var source by remember { mutableStateOf(prefs.getString("src", null) ?: "en") }
    var target by remember { mutableStateOf(prefs.getString("tgt", null) ?: "vi") }
    var protect by remember { mutableStateOf(prefs.getBoolean("protectMic", true)) }
    var retry by remember { mutableStateOf(prefs.getBoolean("retry", true)) }
    var tint by LocalTint.current
    SectionTitle("Dịch và giao diện")
    GsCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Ngôn ngữ dịch · ghi nhớ lựa chọn gần nhất")
            LanguagePair(source, target,
                { source = it; prefs.edit().putString("src", it).apply() },
                { target = it; prefs.edit().putString("tgt", it).apply() })
            SwitchRow("Chống thu lại giọng đọc", protect,
                note = "Từ phiên micro tiếp theo, bỏ qua tiếng bạn nói trong lúc máy đọc và 240 ms sau đó.") {
                protect = it
                prefs.edit().putBoolean("protectMic", it).apply()
            }
            Text("Màu nền")
            Choices(listOf(0 to "Biển đêm", 1 to "Ngọc", 2 to "Tím"), tint) {
                tint = it
                prefs.edit().putInt("tint", it).apply()
            }
        }
    }
    PersonalVoiceSettings(target)
    VoiceSettings(target)
    SectionTitle("Cuộc gọi LiveVoice")
    SwitchRow("Hiện nút gọi lại", retry, note = "Sau khi gác máy, bạn có thể tạo mã mời mới. Không tự gọi.") {
        retry = it
        prefs.edit().putBoolean("retry", it).apply()
    }
    OutlinedButton(onClick = { ctx.startActivity(Intent(ctx, CallActivity::class.java)) },
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Mở cuộc gọi 1-1") }
}

@Composable
internal fun ExportWord(text: String) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    val save = rememberLauncherForActivityResult(CreateDocument(SummaryWord.MIME)) { uri ->
        if (uri != null) {
            busy = true
            scope.launch {
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val bytes = SummaryWord.create(text)
                        checkNotNull(ctx.contentResolver.openOutputStream(uri, "wt")).use { it.write(bytes) }
                    }.isSuccess
                }
                status = if (ok) "Đã lưu bản Word" else "Không lưu được. Hãy chọn thư mục khác."
                busy = false
            }
        }
    }
    OutlinedButton(enabled = !busy, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), onClick = {
        status = ""
        runCatching { save.launch("LiveVoice-${System.currentTimeMillis()}.docx") }
            .onFailure { status = "Không mở được trình lưu tệp." }
    }) { Text(if (busy) "Đang lưu…" else "Xuất Word (.docx)") }
    if (status.isNotBlank()) Hint(status)
}
