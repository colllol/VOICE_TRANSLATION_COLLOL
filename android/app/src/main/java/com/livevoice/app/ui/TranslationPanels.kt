package com.livevoice.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.livevoice.app.ConnState
import com.livevoice.app.Direction
import com.livevoice.app.SessionConfig
import com.livevoice.app.TranslationService
import com.livevoice.app.UiState
import com.livevoice.app.asr.AsrModels
import com.livevoice.app.local.OnDevicePipeline
import com.livevoice.app.mt.MtTranslator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

@Composable
internal fun ModePicker(mode: String, onPick: (String) -> Unit) {
    Choices(
        listOf(TranslationService.MODE_WS to "Qua PC", TranslationService.MODE_LOCAL to "Điện thoại"),
        selected = mode,
        icon = { value, tint -> DeviceIcon(value == TranslationService.MODE_WS, tint) },
        onPick = onPick,
    )
}

@Composable
private fun DeviceIcon(pc: Boolean, tint: Color) {
    Canvas(Modifier.size(20.dp)) {
        val s = size.width / 24
        drawRoundRect(tint, if (pc) Offset(2*s, 4*s) else Offset(6*s, 2*s),
            if (pc) Size(20*s, 13*s) else Size(12*s, 20*s),
            CornerRadius(2*s), style = Stroke(2*s))
        if (pc) drawLine(tint, Offset(12*s, 17*s), Offset(12*s, 20*s), 2*s)
        val w = if (pc) 4*s else 1*s
        val y = if (pc) 20*s else 18*s
        drawLine(tint, Offset(center.x - w, y), Offset(center.x + w, y), 2*s, StrokeCap.Round)
    }
}

@Composable
internal fun DirectionPicker(direction: Direction, src: String, tgt: String, onPick: (Direction) -> Unit) {
    Text("Chiều dịch", fontWeight = FontWeight.SemiBold)
    Choices(
        listOf(Direction.IN to "Nghe", Direction.OUT to "Nói", Direction.BOTH to "Hai chiều"),
        selected = direction, onPick = onPick,
    )
    val from = langLabel(src)
    val to = langLabel(tgt)
    if (direction == Direction.BOTH) {
        Column(Modifier.fillMaxWidth().background(GsTheme.ink, GsTheme.control).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Hint("Âm ứng dụng  ·  $from → $to", GsTheme.cyan)
            Hint("Micro của bạn  ·  $to → $from", GsTheme.accent)
        }
        Hint("Cần đồng ý chia sẻ âm thanh với PC. Chỉ nhận nội dung cho phép chia sẻ, không thu cuộc gọi Telegram, Zalo hay Messenger. Nên dùng tai nghe.")
    } else {
        Hint(if (direction == Direction.IN) "Nghe: đặt micro gần người nói."
            else "Nói: dùng micro để dịch lời của bạn.")
    }
}

/** Máy khách tự ghép giao thức, cổng và đường dẫn; chỉ nhận tên máy hoặc địa chỉ IP. */
internal fun SessionConfig.pcProblem(): String? {
    if (needsPlayback && android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.Q) {
        return "Hai chiều cần Android 10 trở lên. Hãy chọn Nghe hoặc Nói."
    }
    if (sourceLang == "auto" && direction == Direction.BOTH) {
        return "Chọn ngôn ngữ nguồn cụ thể để dịch hai chiều."
    }
    val address = host.trim()
    if (address.isEmpty() || address.any { it.isWhitespace() || it in "/\\?#@" } ||
        (':' in address && !(address.startsWith('[') && address.endsWith(']'))) ||
        "http://$address:8765/".toHttpUrlOrNull() == null
    ) return "Nhập IP hoặc tên PC, không kèm giao thức hay cổng."
    if (port.toIntOrNull() !in 1..65535) return "Nhập cổng từ 1 đến 65535."
    return null
}

@Composable
internal fun PcFields(host: String, port: String, onHost: (String) -> Unit, onPort: (String) -> Unit) {
    HorizontalDivider()
    Text("Kết nối PC", fontWeight = FontWeight.SemiBold)
    Hint("V3 dùng cổng 8767, V2 dùng 8765. Chỉ gửi âm thanh tới PC của bạn trên mạng tin cậy.")
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth.value / LocalDensity.current.fontScale < 292f
        val address: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(host, onHost, modifier, label = { Text("Tên hoặc IP của PC") },
                singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                shape = GsTheme.control)
        }
        val number: @Composable (Modifier) -> Unit = { modifier ->
            OutlinedTextField(port, { onPort(it.filter(Char::isDigit)) }, modifier,
                label = { Text("Cổng") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), shape = GsTheme.control)
        }
        if (compact) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                address(Modifier.fillMaxWidth())
                number(Modifier.fillMaxWidth())
            }
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                address(Modifier.weight(1f))
                number(Modifier.width(100.dp))
            }
        }
    }
}

@Composable
internal fun LocalAudio(source: String, onSource: (String) -> Unit, readAloud: Boolean, onRead: (Boolean) -> Unit) {
    HorizontalDivider()
    Text("Nguồn âm thanh", fontWeight = FontWeight.SemiBold)
    Choices(
        listOf(TranslationService.SOURCE_MIC to "Micro", TranslationService.SOURCE_CALL to "Âm ứng dụng"),
        selected = source, onPick = onSource,
    )
    if (source == TranslationService.SOURCE_CALL) {
        Notice("Chỉ thu nội dung mà ứng dụng cho phép chia sẻ. Android chặn âm thanh cuộc gọi Telegram, Zalo và Messenger.")
    }
    SwitchRow("Đọc bản dịch", readAloud, note = "Dùng giọng đọc của điện thoại.", onChange = onRead)
}

@Composable
internal fun SessionDisplay(ui: UiState) {
    val current = ui.conn == ConnState.CONNECTING || ui.conn == ConnState.READY
    GsCard {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                VoiceMark(Modifier.size(28.dp))
                SectionTitle(if (current) "Bản dịch trực tiếp" else "Phiên gần nhất")
            }
            if (ui.conn == ConnState.CONNECTING) {
                LinearProgressIndicator(Modifier.fillMaxWidth())
                Hint("Đang chuẩn bị phiên dịch…")
            }
            if (ui.duplex) {
                for (lane in listOf("in", "out")) {
                    val caption = ui.hud.captions[lane]
                    HorizontalDivider()
                    Hint(if (lane == "in") "Âm ứng dụng" else "Micro của bạn",
                        if (lane == "in") GsTheme.cyan else GsTheme.accent)
                    if (caption == null) {
                        Hint(if (lane == "in") "Chờ âm thanh được chia sẻ…" else "Chờ bạn nói…")
                    } else {
                        Text(caption.source, color = GsTheme.textSecondary, fontSize = 17.sp, lineHeight = 24.sp)
                        Text(caption.translation.ifBlank { "Đang dịch…" }, fontSize = 22.sp, lineHeight = 30.sp,
                            fontWeight = FontWeight.SemiBold, modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                    }
                }
            } else if (ui.hud.sourceText.isNotBlank()) {
                Hint("Lời gốc", GsTheme.cyan)
                Text(ui.hud.sourceText, color = GsTheme.textSecondary, fontSize = 18.sp, lineHeight = 26.sp)
            }
            if (!ui.duplex && ui.hud.translatedText.isNotBlank()) {
                HorizontalDivider()
                Hint("Bản dịch", GsTheme.accent)
                Text(ui.hud.translatedText, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    fontWeight = FontWeight.SemiBold, fontSize = 24.sp, lineHeight = 34.sp)
            } else if (!ui.duplex && ui.conn == ConnState.READY) {
                Hint(if (ui.hud.sourceText.isBlank()) "Đang chờ lời nói…" else "Chưa có bản dịch.")
            }
        }
    }
}

@Composable
internal fun SessionDetails(ui: UiState) {
    if (ui.conn == ConnState.CONNECTING) return
    val m = ui.metrics
    val e = ui.engine
    val rows = buildList {
        if (m.e2eMs > 0) add("Xử lý (E2E): ${m.e2eMs} ms")
        if (m.rtf.isFinite() && m.rtf > 0) add("Hệ số thời gian thực (RTF): ${m.rtf}")
        if (m.tier.isNotBlank()) add("Cấu hình: ${m.tier}")
        if (m.asrMs > 0) add("Nhận dạng: ${m.asrMs} ms")
        if (m.mtMs > 0) add("Dịch: ${m.mtMs} ms")
        if (m.ttsMs > 0) add("Tạo giọng: ${m.ttsMs} ms")
        if (e.asr.isNotBlank()) add("ASR: ${e.asr}")
        if (e.nmt.isNotBlank()) add("NMT: ${e.nmt}")
        if (e.tts.isNotBlank()) add("TTS: ${e.tts}")
        if (e.vad.isNotBlank()) add("VAD: ${e.vad}")
        if (e.budgetMs > 0) add("Ngân sách độ trễ: ${e.budgetMs} ms")
    }
    if (rows.isNotEmpty()) {
        ExpandablePanel(if (ui.conn == ConnState.READY) "Thông số phiên" else "Thông số gần nhất") {
            rows.forEach { Hint(it) }
            if (m.e2eMs > 0) Hint("Thời gian xử lý không bao gồm thời điểm người nghe thực sự nghe thấy âm thanh.")
        }
    }
}

@Composable
private fun ExpandablePanel(title: String, caption: String? = null, details: @Composable ColumnScope.() -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    GsCard {
        Column {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .semantics { stateDescription = if (open) "Đã mở rộng" else "Đã thu gọn" }
                    .clickable(role = Role.Button) { open = !open }.padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text(title, fontWeight = FontWeight.SemiBold)
                    if (caption != null) Hint(caption)
                }
                Chevron(open)
            }
            if (open) Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp), content = details)
        }
    }
}

private data class ModelStatus(val model: String?, val fallback: Boolean, val pairs: List<String>)

@Composable
internal fun ModelStatusCard(srcLang: String, tgtLang: String) {
    val filesDir = LocalContext.current.filesDir
    val asrDir = OnDevicePipeline.asrDir(filesDir)
    val mtRoot = MtTranslator.rootDir(filesDir)
    val pair = "$srcLang-$tgtLang"
    // Đọc tệp ngoài luồng giao diện và không hiển thị kết quả của cặp trước khi đổi nhanh.
    val status by produceState<ModelStatus?>(null, filesDir, pair) {
        value = null
        value = withContext(Dispatchers.IO) {
            val asr = AsrModels.resolve(asrDir, srcLang)
            ModelStatus(asr?.model?.id, asr?.fallback == true, MtTranslator.availablePairs(filesDir))
        }
    }
    val result = status
    val caption = when {
        result == null -> "Đang kiểm tra…"
        result.model == null -> "Thiếu mô hình nhận dạng cho ${langLabel(srcLang)}"
        pair !in result.pairs -> "Thiếu mô hình dịch $pair · chỉ nhận dạng"
        result.fallback -> "Dùng mô hình nhận dạng đa ngữ"
        else -> "Đã có mô hình nhận dạng và dịch $pair"
    }
    ExpandablePanel("Mô hình trên điện thoại", caption) {
        if (result != null) {
            if (result.model == null) Hint("Chép ggml-*.bin vào ${asrDir.absolutePath}", GsTheme.amber)
            else Hint("Nhận dạng: ${result.model}", GsTheme.accent)
            if (result.fallback) Hint("Mô hình đa ngữ có thể kém chính xác hơn mô hình riêng.", GsTheme.amber)
            if (pair !in result.pairs) {
                Hint("Chép tok.txt và hai tệp .onnx vào ${mtRoot.absolutePath}/$pair", GsTheme.amber)
                if (result.pairs.isNotEmpty()) Hint("Cặp đã có: ${result.pairs.joinToString()}")
            } else Hint("Dịch: $pair", GsTheme.accent)
            Hint("Khi thiếu mô hình, ứng dụng không tự chuyển sang PC.")
        }
    }
}

@Composable
internal fun OverlayCard(granted: Boolean, onRequest: () -> Unit) {
    GsCard {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(if (granted) "Nút nổi · Đã cấp quyền" else "Nút nổi · Chưa cấp quyền", fontWeight = FontWeight.SemiBold)
            if (granted) {
                Hint("Kéo để di chuyển nút khi dịch. Chạm để xem lời gốc, bản dịch và tóm tắt.")
            } else {
                Hint("Để xem bản dịch khi dùng ứng dụng khác, hãy cho phép hiển thị trên ứng dụng khác.")
                OutlinedButton(onClick = onRequest, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("Cấp quyền nút nổi")
                }
            }
        }
    }
}
