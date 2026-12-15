package com.livevoice.app.ui

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.livevoice.app.SessionBus
import com.livevoice.app.local.PersonalVoice
import com.livevoice.app.local.PocketSpeech
import com.livevoice.app.local.VoiceAudio
import kotlinx.coroutines.*

private const val PREVIEW = "Can you hear me clearly?"

@Composable
internal fun PersonalVoiceSettings(target: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val session by SessionBus.state.collectAsStateWithLifecycle()
    val available = remember(session.conn, expanded) { VoiceAudio.idle() }
    GsCard {
        Column {
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = if (expanded) "Đang mở" else "Đang thu gọn" }
                .padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                VoiceMark(Modifier.size(26.dp))
                Column(Modifier.weight(1f)) {
                    Text("Giọng cá nhân", fontWeight = FontWeight.SemiBold)
                    Hint("Đọc tiếng Anh theo giọng của bạn · Ngoại tuyến")
                }
                Chevron(expanded)
            }
            if (expanded) {
                HorizontalDivider(color = GsTheme.cardBorder)
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (available) PersonalVoiceEditor(target)
                    else Notice("Dừng phiên dịch hoặc cuộc gọi trước khi chỉnh giọng.")
                }
            }
        }
    }
}

@Composable
private fun PersonalVoiceEditor(target: String) {
    val context = LocalContext.current.applicationContext
    val store = remember(context) { PersonalVoice.local(context) }
    val scope = rememberCoroutineScope()
    var sample by remember { mutableStateOf<PersonalVoice.Sample?>(null) }
    var draft by remember { mutableStateOf<ShortArray?>(null) }
    var damaged by remember { mutableStateOf(false) }
    var ready by remember { mutableStateOf(false) }
    var job by remember { mutableStateOf<Job?>(null) }
    var recording by remember { mutableStateOf(false) }
    var frames by remember { mutableIntStateOf(0) }
    var status by remember { mutableStateOf("") }
    var askRecord by remember { mutableStateOf(false) }
    var askDelete by remember { mutableStateOf(false) }
    val button = Modifier.fillMaxWidth().heightIn(min = 48.dp)

    suspend fun refresh() {
        try {
            sample = withContext(Dispatchers.IO) { store.read() }
            damaged = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            sample = null
            damaged = true
        }
        ready = true
    }

    fun run(label: String, action: suspend () -> Unit) {
        if (job != null || !ready) return
        status = label
        job = scope.launch {
            try {
                check(VoiceAudio.idle())
                action()
            } catch (e: CancellationException) {
                status = "Đã dừng."
                throw e
            } catch (_: SecurityException) {
                status = "Không có quyền dùng micro. Hãy kiểm tra quyền ứng dụng."
            } catch (_: Exception) {
                status = "Không thực hiện được. Hãy kiểm tra micro, bộ nhớ hoặc thử thu lại."
            } catch (_: LinkageError) {
                status = "Không nạp được bộ đọc ngoại tuyến trên thiết bị này."
            } finally {
                recording = false
                job = null
            }
        }
    }

    LifecycleResumeEffect(store) {
        val load = scope.launch { refresh() }
        onPauseOrDispose {
            load.cancel()
            job?.cancel()
            ready = false
            sample = null
            draft = null
            askRecord = false
            askDelete = false
        }
    }
    val request = rememberLauncherForActivityResult(RequestPermission()) { granted ->
        status = if (granted) "Đã cấp quyền. Bấm Thu mẫu để bắt đầu."
        else "Chưa cấp quyền micro. Bạn có thể cấp lại trong cài đặt ứng dụng."
    }
    val current = draft ?: sample?.pcm
    val idle = job == null && ready
    Hint("Điện thoại → Micro → tiếng Anh. Bật đọc bản dịch khi bắt đầu phiên. Không dùng cho cuộc gọi.")
    if (target != "en") Notice("Chọn ngôn ngữ đích là tiếng Anh để dùng giọng này khi dịch.")
    if (damaged) Notice("Không mở được mẫu đã lưu. Hãy xóa hoặc thay mẫu.")
    if (!ready) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (recording) {
        val seconds = (PersonalVoice.COUNT - frames + PersonalVoice.RATE - 1) / PersonalVoice.RATE
        Text("Đang thu · còn $seconds giây", fontWeight = FontWeight.SemiBold)
        LinearProgressIndicator(progress = { frames.toFloat() / PersonalVoice.COUNT }, modifier = Modifier.fillMaxWidth())
        Text("Hôm nay trời rất đẹp. Tôi đang thử giọng nói của mình để đọc bản dịch tiếng Anh.")
    } else if (idle) {
        if (sample != null && draft == null) {
            SwitchRow("Dùng cho bản dịch tiếng Anh", sample?.enabled == true,
                note = "Áp dụng từ phiên tiếp theo, thay cho giọng hệ thống.") { enable ->
                run("Đang cập nhật…") {
                    withContext(Dispatchers.IO) { store.enable(enable) }
                    refresh()
                    status = if (enable) "Đã bật Giọng cá nhân." else "Đã chuyển về giọng hệ thống."
                }
            }
        }
        if (current != null) {
            Text(if (draft != null) "Mẫu mới · chưa lưu" else "Mẫu đã lưu · 6 giây", fontWeight = FontWeight.Medium)
            OutlinedButton(modifier = button, onClick = {
                run("Đang phát bản thu…") {
                    VoiceAudio.play(current) { check(VoiceAudio.idle()) }
                    status = "Đã phát bản thu."
                }
            }) { Text("Nghe lại bản thu") }
            Hint("Câu thử do AI tạo: “$PREVIEW”")
            OutlinedButton(modifier = button, onClick = {
                run("Đang tạo giọng trên máy…") {
                    val generated = PocketSpeech.use(context, current) { generate(PREVIEW) }
                    status = "Đang đọc câu thử…"
                    VoiceAudio.play(generated) { check(VoiceAudio.idle()) }
                    status = "Đã đọc câu thử bằng mẫu của bạn."
                }
            }) { Text("Nghe thử tiếng Anh") }
        }
        if (draft != null && current != null) {
            Button(modifier = button, onClick = {
                run("Đang mã hóa mẫu…") {
                    withContext(Dispatchers.IO) { store.save(current, consent = true) }
                    draft = null
                    refresh()
                    status = "Đã lưu. Bật công tắc ở trên để dùng khi dịch."
                }
            }) { Text(if (sample != null || damaged) "Lưu thay mẫu cũ" else "Lưu mẫu giọng") }
            OutlinedButton(modifier = button, onClick = { draft = null; status = "Đã bỏ mẫu mới." }) {
                Text("Bỏ mẫu mới")
            }
        } else {
            Button(modifier = button, onClick = {
                if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
                    askRecord = true
                } else request.launch(Manifest.permission.RECORD_AUDIO)
            }) { Text(if (sample == null) "Thu mẫu · 6 giây" else "Thu mẫu mới · 6 giây") }
            if (sample != null || damaged) {
                TextButton(modifier = button, onClick = { askDelete = true }) { Text("Xóa mẫu giọng") }
            }
        }
    }
    if (job != null) {
        if (!recording) LinearProgressIndicator(Modifier.fillMaxWidth())
        OutlinedButton(modifier = button, onClick = { job?.cancel() }) { Text("Dừng") }
    }
    if (status.isNotBlank()) Notice(status)
    Hint("Chỉ dùng giọng của chính bạn. Mẫu được mã hóa trên máy, không sao lưu hoặc tải lên mạng.")
    Hint("Pocket TTS · Kyutai (CC BY 4.0) · Bản ONNX INT8 qua sherpa-onnx. Giọng AI có thể khác giọng thật.")

    if (askRecord) AlertDialog(onDismissRequest = { askRecord = false },
        title = { Text("Thu giọng của bạn?") },
        text = { Text("Tôi đồng ý thu giọng của chính mình để tạo giọng AI. Mẫu chỉ được lưu khi tôi bấm Lưu. Không dùng để mạo danh người khác.\n\nĐọc đều trong 6 giây: “Hôm nay trời rất đẹp. Tôi đang thử giọng nói của mình để đọc bản dịch tiếng Anh.”") },
        confirmButton = { TextButton(onClick = {
            askRecord = false
            run("") {
                frames = 0
                recording = true
                val pcm = VoiceAudio.record(context) { frames = it }
                if (PersonalVoice.usable(pcm)) {
                    draft = pcm
                    status = "Nghe lại rồi lưu mẫu. Mẫu chưa lưu sẽ mất khi bạn rời màn hình."
                } else status = "Mẫu quá nhỏ, quá ngắn hoặc bị rè. Hãy thu lại ở nơi yên tĩnh."
            }
        }) { Text("Đồng ý và thu") } },
        dismissButton = { TextButton(onClick = { askRecord = false }) { Text("Hủy") } })
    if (askDelete) AlertDialog(onDismissRequest = { askDelete = false },
        title = { Text("Xóa mẫu giọng?") },
        text = { Text("Mẫu sẽ bị xóa khỏi máy và phiên tiếp theo sẽ dùng giọng hệ thống.") },
        confirmButton = { TextButton(onClick = {
            askDelete = false
            run("Đang xóa…") {
                withContext(Dispatchers.IO) { store.delete() }
                refresh()
                status = "Đã xóa mẫu giọng."
            }
        }) { Text("Xóa mẫu") } },
        dismissButton = { TextButton(onClick = { askDelete = false }) { Text("Hủy") } })
}
