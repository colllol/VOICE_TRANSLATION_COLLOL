package com.livevoice.app.ui

import android.content.ClipData
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.livevoice.app.data.LineRow
import com.livevoice.app.data.SessionRow
import com.livevoice.app.data.SessionStatus
import com.livevoice.app.data.TranscriptLog
import com.livevoice.app.summary.SummaryController
import com.livevoice.app.summary.SummaryPrefs
import com.livevoice.app.summary.SummaryPresets
import com.livevoice.app.summary.Transcript
import com.livevoice.app.summary.TranscriptExport
import com.livevoice.app.summary.TranscriptLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private fun fmtClock(atMs: Long): String {
    val mm = atMs / 60_000
    val ss = (atMs % 60_000) / 1000
    return "%02d:%02d".format(mm, ss)
}

// ------------------------------------------------------------- Lịch sử ----

/** Nguồn của danh sách đang xem ở tab Lịch sử. */
private enum class HistorySource { LIVE, SAVED }

@Composable
fun HistoryTab(openSummary: () -> Unit) {
    var source by rememberSaveable { mutableStateOf(HistorySource.LIVE) }
    val lines by Transcript.lines.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val copy = rememberClipboardWriter()
    val share: (String) -> Unit = { text ->
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        ctx.startActivity(Intent.createChooser(send, "Chia sẻ nhật ký"))
    }
    val header: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            SectionTitle("Nhật ký hội thoại")
            Choices(listOf(HistorySource.LIVE to "Phiên hiện tại", HistorySource.SAVED to "Đã lưu"),
                selected = source) { source = it }
        }
    }
    if (source == HistorySource.LIVE) {
        var confirm by remember { mutableStateOf(false) }
        HistoryList {
            item { header() }
            if (lines.isEmpty()) {
                item { EmptyLog("Chưa có câu nào", "Bắt đầu một phiên ở mục Dịch. Các câu đã hoàn tất sẽ hiện tại đây.") }
            } else {
                item {
                    Hint("${lines.size} câu trong bộ nhớ tạm")
                    LogActions(
                        onSummary = { SummaryController.select(null); openSummary() },
                        onCopy = { copy(TranscriptExport.plainText(lines)) },
                        onShare = { share(TranscriptExport.plainText(lines)) },
                        onDelete = { confirm = true },
                    )
                }
                items(lines, key = { it.seq }) { TranscriptRow(it) }
            }
        }
        if (confirm) ConfirmDelete("Xoá nhật ký tạm?", "Các phiên đã lưu không bị xoá.", { confirm = false }) {
            confirm = false
            Transcript.clear()
        }
    } else {
        SavedTranscriptPane(header, copy, share, openSummary)
    }
}

@Composable
private fun HistoryList(content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    LazyColumn(
        Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp), content = content,
    )
}

@Composable
private fun EmptyLog(title: String, description: String) {
    GsCard {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            IconHistory(GsTheme.accent, Modifier.size(28.dp))
            Text(title, fontWeight = FontWeight.SemiBold)
            Hint(description)
        }
    }
}

@Composable
private fun LogActions(onCopy: () -> Unit, onShare: () -> Unit, onDelete: () -> Unit, onSummary: () -> Unit, hasText: Boolean = true) {
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        val narrow = maxWidth.value / androidx.compose.ui.platform.LocalDensity.current.fontScale < 224f
        val actions = listOf(
            Triple("Tóm tắt", onSummary, false), Triple("Chép hết", onCopy, false),
            Triple("Chia sẻ", onShare, false), Triple("Xoá", onDelete, true),
        )
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            actions.chunked(if (narrow) 1 else 2).forEach { row ->
                Row(Modifier.fillMaxWidth().height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    row.forEach { (label, action, delete) ->
                        GsActionButton(label, Modifier.weight(1f).fillMaxHeight(), enabled = hasText || delete,
                            danger = delete, onClick = action)
                    }
                }
            }
        }
    }
}

@Composable
private fun ConfirmDelete(title: String, message: String, onCancel: () -> Unit, onDelete: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = { Text(title) }, text = { Text(message) },
        confirmButton = { TextButton(onClick = onDelete) { Text("Xoá", color = GsTheme.red) } },
        dismissButton = { TextButton(onClick = onCancel) { Text("Huỷ") } },
    )
}

@Composable
private fun SavedTranscriptPane(
    header: @Composable () -> Unit,
    onCopy: (String) -> Unit,
    onShare: (String) -> Unit,
    openSummary: () -> Unit,
) {
    var revision by remember { mutableStateOf(0) }
    var expandedId by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<SessionRow?>(null) }
    var clearAll by remember { mutableStateOf(false) }
    var deleteError by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val sessions by produceState<List<SessionRow>?>(null, revision) {
        value = withContext(Dispatchers.IO) { TranscriptLog.recentSessions(50) }
    }
    // Đổi phiên phải bỏ dữ liệu cũ ngay, tránh chép nhầm nội dung trước khi truy vấn mới trả về.
    val details by key(expandedId) {
        produceState<List<LineRow>?>(null) {
            val id = expandedId ?: return@produceState
            value = withContext(Dispatchers.IO) { TranscriptLog.linesOf(id) }
        }
    }
    val fmt = remember { java.text.DateFormat.getDateTimeInstance(java.text.DateFormat.SHORT, java.text.DateFormat.SHORT) }
    val list = sessions
    HistoryList {
        item { header() }
        if (deleteError) item { Notice("Không xoá được. Hãy dừng phiên đang chạy rồi thử lại.", GsTheme.red) }
        when {
            list == null -> item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            list.isEmpty() -> item { EmptyLog("Chưa có phiên đã lưu", "Các phiên được lưu trong bộ nhớ riêng của ứng dụng trên điện thoại.") }
            else -> {
                item { Hint("${list.size} phiên gần nhất") }
                list.forEach { session ->
                    val open = expandedId == session.id
                    item(key = session.id) {
                        GsCard {
                            Row(
                                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                                    .semantics { stateDescription = if (open) "Đã mở rộng" else "Đã thu gọn" }
                                    .clickable(role = Role.Button) { expandedId = if (open) null else session.id }
                                    .padding(16.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Text(fmt.format(java.util.Date(session.startedAtMs)), fontWeight = FontWeight.Medium)
                                    Hint(sessionDescription(session))
                                    Hint(statusLabel(session.status), statusColor(session.status))
                                }
                                Chevron(open)
                            }
                        }
                    }
                    if (open) {
                        val rows = details
                        if (rows == null) {
                            item { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                        } else {
                            item {
                                if (rows.isEmpty()) Hint("Phiên này không có câu nào được lưu.")
                                LogActions(
                                    onSummary = {
                                    SummaryController.select(SummaryController.Selection(
                                        session.id, fmt.format(java.util.Date(session.startedAtMs)) + " · " + sessionDescription(session),
                                        rows.map { it.asLine(session) },
                                    ))
                                    openSummary()
                                },
                                onCopy = { onCopy(savedExport(session, rows)) },
                                    onShare = { onShare(savedExport(session, rows)) },
                                    onDelete = { deleting = session }, hasText = rows.isNotEmpty(),
                                )
                            }
                            items(rows, key = { "${session.id}:${it.seq}" }) { line ->
                                TranscriptRow(line.asLine(session))
                            }
                        }
                    }
                }
                item { GsActionButton("Xoá toàn bộ lịch sử", Modifier.fillMaxWidth(), danger = true) { clearAll = true } }
            }
        }
    }
    val pending = deleting
    if (clearAll || pending != null) {
        val close = { clearAll = false; deleting = null }
        ConfirmDelete(
            if (pending == null) "Xoá toàn bộ lịch sử?" else "Xoá phiên đã lưu?",
            if (pending == null) "Xoá mọi phiên đã lưu trừ phiên đang chạy, kể cả các phiên cũ không có trong danh sách. Không thể hoàn tác."
            else "Phiên ${fmt.format(java.util.Date(pending.startedAtMs))} sẽ bị xoá. Không thể hoàn tác.",
            close,
        ) {
            close()
            scope.launch {
                deleteError = !withContext(Dispatchers.IO) {
                    if (pending == null) TranscriptLog.deleteAll() else TranscriptLog.deleteSession(pending.id)
                }
                if (!deleteError && (pending == null || pending.id == SummaryController.selection.value?.id)) {
                    SummaryController.select(null)
                }
                expandedId = null
                revision++
            }
        }
    }
}

private fun statusLabel(status: String): String = when (status) {
    SessionStatus.RUNNING -> "chưa đóng"
    SessionStatus.STOPPED -> "đã dừng"
    SessionStatus.INTERRUPTED -> "bị ngắt"
    else -> status
}

private fun statusColor(status: String): Color = when (status) {
    SessionStatus.RUNNING -> GsTheme.amber
    SessionStatus.STOPPED -> GsTheme.textSecondary
    SessionStatus.INTERRUPTED -> GsTheme.red
    else -> GsTheme.textHint
}

private fun sessionDescription(session: SessionRow): String {
    val source = when (session.audioSource) {
        "playback" -> "âm ứng dụng"
        "webrtc-remote-track" -> "cuộc gọi 1-1"
        else -> "micro"
    }
    val mode = if (session.executionMode == "local") "điện thoại" else "PC"
    return "${session.sourceLang.uppercase()} → ${session.targetLang.uppercase()} · $source · $mode"
}

private fun LineRow.asLine(session: SessionRow) = TranscriptLine(
    seq, elapsedMs, sourceText, translatedText.orEmpty(), session.sourceLang, session.targetLang, asrMs, mtMs,
)

private fun savedExport(session: SessionRow, lines: List<LineRow>): String {
    val head = "Phiên ${sessionDescription(session)}"
    val body = lines.joinToString("\n\n") { l ->
        "[${fmtClock(l.elapsedMs)}]\n${l.sourceText}\n${l.translatedText.orEmpty()}"
    }
    return "$head\n\n$body"
}

@Composable
private fun TranscriptRow(line: TranscriptLine) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Hint(fmtClock(line.atMs), GsTheme.cyan)
        if (line.asrMs != null && line.mtMs != null) {
            Hint("Xử lý ${line.asrMs + line.mtMs} ms · Nhận dạng ${line.asrMs} ms · Dịch ${line.mtMs} ms")
        } else Hint(line.asrMs?.let { "Nhận dạng $it ms" } ?: "Chưa có số đo")
        if (line.source.isNotBlank()) Hint(line.source)
        if (line.translated.isNotBlank()) Text(line.translated, fontWeight = FontWeight.Medium)
        HorizontalDivider(Modifier.padding(top = 8.dp))
    }
}

@Composable
fun SummaryTab(onOpenSettings: () -> Unit) {
    val state by SummaryController.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val rev by SummaryPrefs.revision.collectAsStateWithLifecycle()
    val cfg = remember(rev) { SummaryPrefs.load(ctx) }
    val copyText = rememberClipboardWriter()
    val selected by SummaryController.selection.collectAsStateWithLifecycle()
    val live by Transcript.lines.collectAsStateWithLifecycle()
    val lines = selected?.lines ?: live
    val configured = cfg.readyToCall()
    val canCall = configured && lines.isNotEmpty()
    val scroll = rememberScrollState()
    LaunchedEffect(state) { scroll.scrollTo(0) }
    Column(
        Modifier.fillMaxSize().verticalScroll(scroll).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        SectionTitle("Tóm tắt hội thoại")
        selected?.let {
            Hint(it.title, GsTheme.cyan)
            TextButton(onClick = { SummaryController.select(null) }) { Text("Dùng phiên hiện tại") }
        }
        when (val s = state) {
            is SummaryController.State.Idle -> {
                GsCard {
                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        IconSpark(GsTheme.accent, Modifier.size(28.dp))
                        Text(if (lines.isEmpty()) "Chưa có nội dung" else "${lines.size} câu trong phiên",
                            fontWeight = FontWeight.SemiBold)
                        Hint("Khi bạn yêu cầu tóm tắt, nội dung văn bản của phiên đã chọn sẽ được gửi tới dịch vụ đã chọn.")
                        if (!configured) Hint("Chọn nhà cung cấp và bật tóm tắt trong Cài đặt.", GsTheme.amber)
                        if (lines.isEmpty()) Hint("Bắt đầu phiên ở mục Dịch để có nội dung tóm tắt.")
                    }
                }
                if (!configured) PrimaryAction("Mở cài đặt", onClick = onOpenSettings)
                else PrimaryAction("Tạo bản tóm tắt", enabled = canCall) { SummaryController.summarize(ctx, lines) }
            }
            is SummaryController.State.Running -> {
                Hint("Đang tóm tắt…", GsTheme.accent, Modifier.semantics { liveRegion = LiveRegionMode.Polite })
                LinearProgressIndicator(Modifier.fillMaxWidth())
                GsActionButton("Huỷ", Modifier.fillMaxWidth(), danger = true) { SummaryController.cancel() }
            }
            is SummaryController.State.Done -> {
                GsCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Hint("${s.model} · ${s.lineCount} câu · ${"%.1f".format(s.elapsedMs / 1000f)} giây")
                        SummaryBody(s.text)
                ExportWord(s.text)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GsActionButton("Chép", Modifier.weight(1f)) { copyText(s.text) }
                    GsActionButton("Chia sẻ", Modifier.weight(1f)) {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, s.text)
                        }
                        ctx.startActivity(Intent.createChooser(send, "Chia sẻ bản tóm tắt"))
                    }
                    GsActionButton("Đặt lại", Modifier.weight(1f)) { SummaryController.reset() }
                }
                PrimaryAction("Tóm tắt lại", enabled = canCall) { SummaryController.summarize(ctx, lines) }
            }
            is SummaryController.State.Failed -> {
                Notice("Không tóm tắt được. ${s.message}", GsTheme.red)
                PrimaryAction("Thử lại", enabled = canCall) { SummaryController.summarize(ctx, lines) }
                GsActionButton("Mở cài đặt", Modifier.fillMaxWidth(), onClick = onOpenSettings)
            }
        }
    }
}

/**
 * Hiện bản tóm tắt theo đúng cấu trúc model trả về.
 *
 * Vì sao không dùng Markdown renderer: chỉ cần hai dạng (tiêu đề `##` và gạch đầu dòng `-`)
 * mà model luôn trả theo prompt; tự tách dòng rẻ hơn nhiều so với kéo thêm thư viện, và giữ
 * được chữ thô khi người dùng bấm "Chép".
 */
@Composable
private fun SummaryBody(text: String) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        text.lineSequence().forEach { raw ->
            val line = raw.trimEnd()
            when {
                line.isBlank() -> Unit
                line.startsWith("## ") -> Text(
                    line.removePrefix("## ").trim(),
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold,
                    color = GsTheme.accent,
                    modifier = Modifier.padding(top = 6.dp),
                )
                // Ô việc cần làm: giữ dấu hiệu để người đọc biết đây là checklist chưa xong.
                line.startsWith("- [ ]") -> BulletLine("Cần làm: " + line.removePrefix("- [ ]").trim())
                line.startsWith("- [x]") || line.startsWith("- [X]") ->
                    BulletLine("Đã xong: " + line.substring(5).trim(), color = GsTheme.textSecondary)
                line.startsWith("- ") || line.startsWith("• ") -> BulletLine("• " + line.substring(2).trim())
                else -> Text(line, fontSize = 16.sp, color = GsTheme.textPrimary, lineHeight = 24.sp)
            }
        }
    }
}

@Composable
private fun BulletLine(text: String, color: Color = GsTheme.textPrimary) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(text, fontSize = 16.sp, color = color, lineHeight = 24.sp)
    }
}

// ----------------------------------------------------------- Cài đặt ----

/**
 * Tab cấu hình tóm tắt. Key lưu dạng bản rõ trong SharedPreferences riêng của app —
 * nói rõ ở đây và ở khối cảnh báo để người dùng không tưởng nó được mã hoá.
 */
@Composable
fun SettingsTab() {
    val ctx = LocalContext.current
    val copyText = rememberClipboardWriter()
    var cfg by remember { mutableStateOf(SummaryPrefs.load(ctx)) }
    var showKey by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        TranslationSettings()
        SectionTitle("Cài đặt tóm tắt")
        GsCard {
            Column(Modifier.padding(16.dp).selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Nhà cung cấp", fontWeight = FontWeight.SemiBold)
                SummaryPresets.ALL.forEach { p ->
                    val active = cfg.presetId == p.id
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(active, role = Role.RadioButton) {
                                cfg = cfg.copy(presetId = p.id, baseUrl = p.baseUrl, model = p.model)
                                saved = false
                            }.padding(vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        RadioButton(selected = active, onClick = null)
                        Column(Modifier.weight(1f)) {
                            Text(p.label, fontWeight = FontWeight.Medium)
                            Hint(p.note)
                        }
                    }
                }
            }
        }

        GsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GsField("Địa chỉ dịch vụ", cfg.baseUrl, KeyboardType.Uri) {
                    cfg = cfg.copy(baseUrl = it); saved = false
                }
                GsField("Mô hình", cfg.model, KeyboardType.Text) {
                    cfg = cfg.copy(model = it); saved = false
                }
                OutlinedTextField(
                    value = cfg.apiKey,
                    onValueChange = { cfg = cfg.copy(apiKey = it); saved = false },
                    label = { Text("Khoá API") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showKey = !showKey }) {
                            Text(if (showKey) "Ẩn" else "Hiện", fontSize = 12.sp)
                        }
                    },
                    shape = GsTheme.control,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        GsCard {
            Box(Modifier.padding(16.dp)) {
                SwitchRow("Bật tóm tắt", cfg.enabled, note = "Chỉ gửi nội dung khi bạn yêu cầu.") {
                    cfg = cfg.copy(enabled = it)
                    saved = false
                }
            }
        }
        GsCard {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Quyền riêng tư", color = GsTheme.amber, fontWeight = FontWeight.SemiBold)
                Hint("Khi bạn yêu cầu tóm tắt, nội dung hội thoại sẽ được gửi tới địa chỉ dịch vụ ở trên.")
                Hint("Khoá API được lưu không mã hoá trong bộ nhớ riêng của ứng dụng. Người có quyền truy cập vùng nhớ này có thể đọc khoá.")
            }
        }
        PrimaryAction(if (saved) "Đã lưu" else "Lưu cài đặt") {
            SummaryPrefs.save(ctx, cfg)
            saved = true
        }
        TextButton(onClick = { copyText(cfg.apiKey) }, modifier = Modifier.heightIn(min = 48.dp)) {
            Text("Sao chép khoá API")
        }
    }
}

@Composable
private fun GsField(label: String, value: String, kb: KeyboardType, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value,
        onValueChange = onChange,
        label = { Text(label) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = kb),
        shape = GsTheme.control,
        modifier = Modifier.fillMaxWidth(),
    )
}

/**
 * Trả về hàm chép văn bản vào clipboard hệ thống.
 *
 * Vì sao bọc thành helper thay vì gọi thẳng chỗ dùng: API mới của Compose
 * (`LocalClipboard` + `Clipboard.setClipEntry`) là `suspend`, trong khi 4 nút "Chép" trong file
 * này đều là `onClick` không phải suspend context. Nếu mỗi nơi tự viết
 * `scope.launch { ... }` thì chỗ nào quên scope sẽ gọi suspend giữa composition.
 *
 * Vì sao `suspend`: từ Compose 1.7 clipboard đi qua `ClipboardManager` của Android và có thể
 * chặn main thread khi dịch vụ clipboard bận — API cũ `setText` che mất chi tiết đó.
 *
 * Lỗi được nuốt: chép thất bại (clipboard bị hệ thống từ chối) không đáng làm sập app; cùng
 * lý do đã áp dụng cho tầng ghi lịch sử.
 */
@Composable
private fun rememberClipboardWriter(): (String) -> Unit {
    val clipboard = LocalClipboard.current
    val scope = rememberCoroutineScope()
    return remember(clipboard, scope) {
        { text: String ->
            scope.launch {
                runCatching {
                    // ClipEntry cần ClipData của Android: clipboard Compose không có kiểu "một
                    // chuỗi", nó chỉ nhận ClipData/URI. Chép API key đi đường này nên nhãn
                    // phải trung tính — nội dung không hiện trong thông báo clipboard.
                    val data = ClipData.newPlainText("LiveVoice", text)
                    clipboard.setClipEntry(ClipEntry(data))
                }
            }
        }
    }
}

@Composable
private fun GsActionButton(
    label: String,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val tint = if (danger) GsTheme.red else GsTheme.accent
    TextButton(
        onClick = onClick, enabled = enabled,
        modifier = modifier.heightIn(min = 48.dp), shape = GsTheme.control,
        colors = ButtonDefaults.textButtonColors(
            containerColor = tint.copy(alpha = 0.1f), contentColor = tint,
            disabledContainerColor = GsTheme.disabledBg, disabledContentColor = GsTheme.textHint,
        ),
        contentPadding = PaddingValues(8.dp),
    ) { Text(label, textAlign = TextAlign.Center) }
}