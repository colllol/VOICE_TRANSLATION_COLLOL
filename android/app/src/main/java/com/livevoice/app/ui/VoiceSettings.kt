package com.livevoice.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.livevoice.app.ConnState
import com.livevoice.app.SessionBus
import com.livevoice.app.local.AndroidTts
import com.livevoice.app.local.NeuralVoice
import com.livevoice.app.local.VoiceAudio
import com.livevoice.app.local.SpeechProfile
import com.livevoice.app.local.SpeechVoice
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale
import kotlin.math.roundToInt

private val speechLanguages = listOf("vi" to "Việt", "en" to "Anh", "zh" to "Trung",
    "ja" to "Nhật", "ko" to "Hàn", "de" to "Đức")
private fun factor(value: Int) = String.format(Locale.forLanguageTag("vi"), "%.2f×", value / 100.0)

@Composable
internal fun VoiceSettings(target: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var lang by rememberSaveable(target) {
        mutableStateOf(target.takeIf { code -> speechLanguages.any { it.first == code } } ?: "vi")
    }
    val context = LocalContext.current.applicationContext
    var profile by remember(lang) { mutableStateOf(SpeechProfile.load(context, lang)) }
    val session by SessionBus.state.collectAsStateWithLifecycle()
    val active = session.conn == ConnState.CONNECTING || session.conn == ConnState.READY
    GsCard {
        Column {
            Row(Modifier.fillMaxWidth().clickable(role = Role.Button) { expanded = !expanded }
                .semantics { stateDescription = if (expanded) "Đang mở" else "Đang thu gọn" }
                .padding(16.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                VoiceMark(Modifier.size(26.dp))
                Column(Modifier.weight(1f)) {
                    Text("Giọng nói bản dịch", fontWeight = FontWeight.SemiBold)
                    val mode = if (profile == SpeechProfile()) "Tự nhiên" else "Tuỳ chỉnh"
                    Hint("${langLabel(lang)} · $mode · ${factor(profile.rate)}")
                }
                Chevron(expanded)
            }
            if (expanded) {
                HorizontalDivider(color = GsTheme.cardBorder)
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Hint("Chế độ Điện thoại tự lưu cài đặt riêng cho từng ngôn ngữ và dùng từ phiên dịch tiếp theo.")
                    speechLanguages.chunked(3).forEach { row -> Choices(row, lang) { lang = it } }
                    if (active) Notice("Dừng phiên dịch để chọn và nghe thử giọng.")
                    else key(lang) {
                        VoiceEditor(lang, profile) {
                            profile = it
                            it.save(context, lang)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VoiceEditor(lang: String, profile: SpeechProfile, save: (SpeechProfile) -> Unit) {
    val context = LocalContext.current.applicationContext
    var catalog by remember { mutableStateOf<List<SpeechVoice>?>(null) }
    var status by remember { mutableStateOf("") }
    var playing by remember { mutableStateOf(false) }
    var resumed by remember { mutableStateOf(false) }
    var generation by remember { mutableIntStateOf(0) }
    val requests = remember(resumed, generation, profile.bundled) { Channel<SpeechProfile>(1) }
    LifecycleResumeEffect(Unit) {
        resumed = true
        onPauseOrDispose { resumed = false }
    }
    // Single owner for binding, preview and disposal. Never use the service's live TTS client.
    LaunchedEffect(requests) {
        catalog = null
        playing = false
        status = ""
        if (!resumed) return@LaunchedEffect
        val sample = when (lang) {
            "vi" -> "Xin chào! Hẹn gặp bạn lúc tám giờ sáng mai nhé."
            "zh" -> "你好！我们明天早上八点见。"
            "de" -> "Hallo! Wir sehen uns morgen früh um acht Uhr."
            "ja" -> "こんにちは。明日の朝八時に会いましょう。"
            "ko" -> "안녕하세요. 내일 아침 여덟 시에 만나요."
            else -> "Hello! Let's meet at eight tomorrow morning."
        }
        if (profile.bundled) {
            for (snapshot in requests) {
                status = "Đang chuẩn bị giọng ngoại tuyến…"
                try {
                    NeuralVoice.use(context, lang, snapshot) { generate ->
                        val audio = generate(sample)
                        try { VoiceAudio.play(audio, snapshot.volume / 100f, 44100, pitch = snapshot.pitch) }
                        finally { audio.fill(0) }
                    }
                    status = "Đã phát mẫu."
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (_: Exception) {
                    status = "Không phát được mẫu. Kiểm tra dung lượng trống hoặc thử giọng hệ thống."
                } catch (_: LinkageError) {
                    status = "Máy không hỗ trợ bộ đọc này. Thử giọng hệ thống."
                } finally { playing = false }
            }
            return@LaunchedEffect
        }
        val reader = AndroidTts(context)
        try {
            catalog = withContext(Dispatchers.IO) { reader.catalog(lang) }
            for (snapshot in requests) {
                status = "Đang chuẩn bị…"
                val ready = withContext(Dispatchers.IO) { reader.configure(lang, snapshot, 4_000) }
                if (ready.ok && reader.speak(sample)) {
                    status = "Đang phát · ${ready.label}"
                    while (reader.blocksMic()) delay(100)
                    status = if (reader.lastError == null) "" else "Bộ đọc gặp lỗi. Hãy chọn giọng khác."
                } else {
                    reader.stop()
                    status = if (ready.ok) "Không phát được mẫu. Hãy chọn giọng khác." else ready.message.orEmpty()
                }
                playing = false
            }
        } catch (cancelled: kotlinx.coroutines.CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            playing = false
            catalog = emptyList()
            status = "Không kết nối được bộ đọc. Hãy thử lại."
        } finally {
            reader.close()
            withContext(NonCancellable + Dispatchers.IO) { reader.release() }
        }
    }

    fun update(next: SpeechProfile) {
        status = ""
        save(next)
    }
    val available = catalog.orEmpty().filter { !profile.offlineOnly || !it.network }
    val selected = available.find { it.id == profile.voiceId }
    val missing = profile.voiceId.isNotEmpty() && selected == null
    val canPreview = profile.bundled || available.any { !it.network } || (!missing && available.isNotEmpty())
    Choices(listOf(true to "AI ngoại tuyến", false to "Hệ thống"), profile.bundled, !playing) {
        update(profile.copy(bundled = it))
    }
    if (profile.bundled) {
        Hint(if (lang == "zh") "MeloTTS · Có sẵn trong ứng dụng."
            else "Supertonic 3 · Có sẵn trong ứng dụng. Áp dụng các giới hạn sử dụng của OpenRAIL-M, mục 5.")
    } else if (catalog == null) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        Hint("Đang tìm giọng trên máy…")
    } else {
        VoicePicker(available, selected, !playing) { update(profile.copy(voiceId = it)) }
        if (missing) Notice(if (canPreview) "Giọng đã lưu không còn sẵn. Tạm dùng giọng ngoại tuyến khác."
            else "Giọng đã lưu không còn sẵn. Hãy chọn lại giọng đọc.")
        if (available.isEmpty()) {
            Notice(if (catalog.orEmpty().isEmpty()) "Bộ đọc không báo giọng đã cài cho ngôn ngữ này."
                else "Không có giọng ngoại tuyến cho ngôn ngữ này.")
            TextButton(onClick = { generation++ }) { Text("Tìm lại giọng") }
        }
    }
    if (!profile.bundled) SwitchRow("Chỉ dùng giọng ngoại tuyến", profile.offlineOnly, enabled = !playing,
        note = "Nếu tắt, bộ đọc có thể gửi văn bản qua Internet. Tự chọn vẫn ưu tiên giọng trên máy.") {
        update(profile.copy(offlineOnly = it, voiceId = if (it && selected?.network == true) "" else profile.voiceId))
    }
    VoiceSlider("Tốc độ", profile.rate, 70, 150, !playing) { update(profile.copy(rate = it)) }
    VoiceSlider("Cao độ", profile.pitch, 80, 120, !playing) { update(profile.copy(pitch = it)) }
    VoiceSlider("Âm lượng", profile.volume, 10, 100, !playing, percent = true) { update(profile.copy(volume = it)) }
    SwitchRow("Ngắt nghỉ thông minh", profile.pauses, enabled = !playing,
        note = "Nghỉ lâu hơn sau dấu kết câu khi đọc nhiều đoạn liên tiếp.") {
        update(profile.copy(pauses = it))
    }
    Button(onClick = {
        if (playing) generation++ else playing = requests.trySend(profile).isSuccess
    }, enabled = resumed && (playing || canPreview),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = GsTheme.control) {
        Text(if (playing) "Dừng nghe thử" else "Nghe thử")
    }
    if (status.isNotEmpty()) Hint(status, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    OutlinedButton(onClick = { update(SpeechProfile()) }, enabled = !playing && profile != SpeechProfile(),
        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp), shape = GsTheme.control) {
        Text("Khôi phục giọng tự nhiên")
    }
    Hint("Với Micro → tiếng Anh, Giọng cá nhân được ưu tiên nếu đã bật.")
}

@Composable
private fun VoicePicker(voices: List<SpeechVoice>, chosen: SpeechVoice?, enabled: Boolean, pick: (String) -> Unit) {
    var expanded by remember(enabled) { mutableStateOf(false) }
    val context = LocalContext.current
    val labels = remember(voices) {
        voices.map { it.engine }.distinct().associateWith { pkg ->
            runCatching { context.packageManager.run { getApplicationLabel(getApplicationInfo(pkg, 0)).toString() } }
                .getOrDefault(pkg)
        }
    }
    fun title(voice: SpeechVoice) = "${labels[voice.engine]} · ${voice.locale} · " +
        (if (voice.network) "Cần mạng" else "Ngoại tuyến")
    Box {
        OutlinedButton(onClick = { expanded = true }, enabled = enabled && voices.isNotEmpty(),
            modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), shape = GsTheme.control) {
            Column(Modifier.weight(1f)) {
                Text(chosen?.name ?: "Tự chọn · ${voices.size} giọng")
                chosen?.let { Hint(title(it)) }
            }
            Chevron(expanded)
        }
        DropdownMenu(expanded, { expanded = false }, modifier = Modifier.heightIn(max = 340.dp)) {
            DropdownMenuItem(text = { Text("Tự chọn") }, onClick = { expanded = false; pick("") },
                modifier = Modifier.semantics { selected = chosen == null })
            voices.forEach { voice ->
                DropdownMenuItem(text = {
                    Column(Modifier.padding(vertical = 8.dp)) {
                        Text(voice.name, color = if (voice == chosen) GsTheme.accent else GsTheme.textPrimary)
                        Hint(title(voice))
                    }
                }, onClick = { expanded = false; pick(voice.id) },
                    modifier = Modifier.semantics { selected = voice == chosen })
            }
        }
    }
}

@Composable
private fun VoiceSlider(label: String, value: Int, min: Int, max: Int, enabled: Boolean,
                        percent: Boolean = false, change: (Int) -> Unit) {
    val display = if (percent) "$value%" else factor(value)
    Column {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(label, Modifier.weight(1f))
            Text(display, color = GsTheme.accent, fontWeight = FontWeight.SemiBold)
        }
        Slider(value.toFloat(), { change(it.roundToInt()) }, enabled = enabled,
            valueRange = min.toFloat()..max.toFloat(), steps = (max - min) / 5 - 1,
            modifier = Modifier.semantics { contentDescription = label; stateDescription = display })
    }
}