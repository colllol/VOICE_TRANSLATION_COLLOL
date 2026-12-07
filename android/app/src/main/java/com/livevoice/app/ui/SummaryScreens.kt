package com.livevoice.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.livevoice.app.data.LineRow
import com.livevoice.app.data.SessionRow
import com.livevoice.app.data.SessionStatus
import com.livevoice.app.data.TranscriptLog
import com.livevoice.app.summary.SummaryConfig
import com.livevoice.app.summary.SummaryController
import com.livevoice.app.summary.SummaryPrefs
import com.livevoice.app.summary.SummaryPresets
import com.livevoice.app.summary.Transcript
import com.livevoice.app.summary.TranscriptExport
import com.livevoice.app.summary.TranscriptLine
import android.content.ClipData
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Ba tab còn lại của khung Game Space: Lịch sử, Tóm tắt, Cài đặt.
 *
 * Tách khỏi MainActivity vì: màn hình chính đã dài; và các tab này chỉ *đọc* lõi summary,
 * không đụng vào logic dịch — gom ở một file để sau này đổi phong cách không phải lùng khắp.
 */

private fun fmtClock(atMs: Long): String {
    val mm = atMs / 60_000
    val ss = (atMs % 60_000) / 1000
    return "%02d:%02d".format(mm, ss)
}

// ------------------------------------------------------------- Lịch sử ----

/** Nguồn của danh sách đang xem ở tab Lịch sử. */
private enum class HistorySource { LIVE, SAVED }

/**
 * Nhật ký hội thoại, hai chế độ:
 * - **Đang chạy**: những gì `Transcript` giữ trong RAM của phiên hiện tại.
 * - **Đã lưu**: các phiên đã đóng, đọc từ SQLite (`TranscriptLog`).
 *
 * Vì sao tách hai chế độ thay vì chỉ hiện một danh sách gộp: RAM là dữ liệu đang sống, có thể
 * tăng từng câu và bị `Xoá nhật ký` quét sạch; SQLite là lịch sử đã chốt. Trộn hai thứ vào một
 * danh sách sẽ khiến "Xoá" mang hai nghĩa khác nhau trên cùng một nút.
 *
 * Dùng LazyColumn thay vì Column: phiên dài có thể tới 300 câu, scroll toàn bộ bằng Column là
 * vẽ tất cả một lần.
 */
@Composable
fun HistoryTab() {
    var source by rememberSaveable { mutableStateOf(HistorySource.LIVE) }
    val liveLines by Transcript.lines.collectAsStateWithLifecycle()
    // Nhãn hiển thị số phiên đã lưu; đọc lại khi tab được mở lại sau một phiên.
    var savedCount by remember { mutableStateOf(0) }
    val ctx = LocalContext.current

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Nhật ký hội thoại", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = GsTheme.textPrimary)
            Spacer(Modifier.weight(1f))
            Text(
                if (source == HistorySource.LIVE) "${liveLines.size} câu"
                else "$savedCount phiên",
                fontSize = 12.sp, color = GsTheme.textSecondary,
            )
        }

        // Hai chip chọn nguồn. Không dùng TabRow của Material3 vì app giữ bảng màu riêng và
        // TabRow mặc định kéo theo indicator + màu tím nhạt lệch tông.
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            GsActionButton(
                "Đang chạy",
                container = if (source == HistorySource.LIVE) GsTheme.accent.copy(alpha = 0.18f)
                else GsTheme.cardBorder.copy(alpha = 0.25f),
                content = if (source == HistorySource.LIVE) GsTheme.accent else GsTheme.textSecondary,
                modifier = Modifier.weight(1f),
            ) { source = HistorySource.LIVE }
            GsActionButton(
                "Đã lưu",
                container = if (source == HistorySource.SAVED) GsTheme.cyan.copy(alpha = 0.18f)
                else GsTheme.cardBorder.copy(alpha = 0.25f),
                content = if (source == HistorySource.SAVED) GsTheme.cyan else GsTheme.textSecondary,
                modifier = Modifier.weight(1f),
            ) { source = HistorySource.SAVED }
        }

        if (source == HistorySource.LIVE) {
            LiveTranscriptPane(liveLines, ctx)
        } else {
            SavedTranscriptPane(
                onCountChanged = { savedCount = it },
                onShare = { text ->
                    val send = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_TEXT, text)
                    }
                    ctx.startActivity(Intent.createChooser(send, "Chia sẻ nhật ký"))
                },
            )
        }
    }
}

/** Phiên đang chạy: bản trong RAM, có nút xoá/chép/chia sẻ như trước. */
@Composable
private fun ColumnScope.LiveTranscriptPane(lines: List<TranscriptLine>, ctx: android.content.Context) {
    val copyText = rememberClipboardWriter()
    val export = TranscriptExport.plainText(lines)

    if (lines.isEmpty()) {
        // Trạng thái rỗng phải nói rõ vì sao rỗng: người dùng tưởng app lỗi.
        GsCard(Modifier.weight(1f)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Chưa có câu nào", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
                Text(
                    "Bật phiên dịch ở tab \"Dịch\"; mỗi câu hoàn tất sẽ hiện tại đây và được lưu " +
                        "lại vào mục \"Đã lưu\" để xem sau.",
                    fontSize = 13.sp, color = GsTheme.textSecondary,
                )
            }
        }
    } else {
        GsCard(Modifier.weight(1f)) {
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(lines, key = { it.seq }) { line ->
                    TranscriptRow(line)
                }
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GsActionButton(
            "Xoá nhật ký",
            enabled = lines.isNotEmpty(),
            container = GsTheme.red.copy(alpha = 0.18f),
            content = GsTheme.red,
            modifier = Modifier.weight(1f),
        ) {
            // Chỉ xoá bản RAM của phiên đang chạy. Bảng `transcript_line` của phiên này vẫn
            // còn — phiên chưa kết thúc nên chưa có gì để "xoá lịch sử"; muốn xoá thì sang
            // tab "Đã lưu" sau khi phiên đóng.
            Transcript.clear()
        }
        GsActionButton(
            "Chép hết",
            enabled = lines.isNotEmpty(),
            container = GsTheme.cardBorder.copy(alpha = 0.35f),
            content = GsTheme.cyan,
            modifier = Modifier.weight(1f),
        ) {
            copyText(export)
        }
        GsActionButton(
            "Chia sẻ",
            enabled = lines.isNotEmpty(),
            container = GsTheme.accent.copy(alpha = 0.18f),
            content = GsTheme.accent,
            modifier = Modifier.weight(1f),
        ) {
            // ACTION_SEND là đường tiêu chuẩn để đẩy text ra Zalo/Email/Drive — không
            // cần cài SDK riêng, và dữ liệu rời máy là do người dùng chủ động chọn.
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_TEXT, export)
            }
            ctx.startActivity(Intent.createChooser(send, "Chia sẻ nhật ký"))
        }
    }
}

/**
 * Lịch sử đã lưu trong SQLite. Mỗi dòng là một phiên; bấm vào để mở các câu của phiên đó.
 *
 * Vì sao đọc bằng `LaunchedEffect` + `Dispatchers.IO` thay vì đọc ngay trong composition: truy vấn
 * đĩa trên main thread sẽ làm rơi frame khi danh sách dài, và Compose không cho phép side effect
 * trong thân composable.
 */
@Composable
private fun ColumnScope.SavedTranscriptPane(onCountChanged: (Int) -> Unit, onShare: (String) -> Unit) {
    val copyText = rememberClipboardWriter()
    var sessions by remember { mutableStateOf<List<SessionRow>>(emptyList()) }
    var expandedId by rememberSaveable { mutableStateOf<String?>(null) }
    var expandedLines by remember { mutableStateOf<List<LineRow>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    // Đổi sau mỗi lần xoá để LaunchedEffect chạy lại và đọc đúng trạng thái mới.
    var revision by remember { mutableStateOf(0) }

    LaunchedEffect(revision) {
        val list = withContext(Dispatchers.IO) { TranscriptLog.recentSessions(50) }
        sessions = list
        loaded = true
        onCountChanged(list.size)
        // Phiên đang mở mà bị xoá/không còn thì bỏ mở rộng, nếu không UI hiện câu của phiên ma.
        if (expandedId != null && list.none { it.id == expandedId }) {
            expandedId = null
            expandedLines = emptyList()
        }
    }

    LaunchedEffect(expandedId) {
        val id = expandedId ?: run {
            expandedLines = emptyList()
            return@LaunchedEffect
        }
        expandedLines = withContext(Dispatchers.IO) { TranscriptLog.linesOf(id) }
    }

    val fmt = remember {
        java.text.SimpleDateFormat("dd/MM/yyyy HH:mm", java.util.Locale.getDefault())
    }

    if (!loaded) {
        GsCard(Modifier.weight(1f)) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = GsTheme.accent)
            }
        }
    } else if (sessions.isEmpty()) {
        GsCard(Modifier.weight(1f)) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Chưa có phiên nào được lưu", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
                Text(
                    "Mỗi lần bấm Bắt đầu rồi Dừng, phiên đó được ghi xuống máy và hiện ở đây. " +
                        "Bản ghi nằm trong bộ nhớ riêng của app, không gửi đi đâu.",
                    fontSize = 13.sp, color = GsTheme.textSecondary,
                )
            }
        }
    } else {
        GsCard(Modifier.weight(1f)) {
            LazyColumn(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 6.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                items(sessions, key = { it.id }) { s ->
                    val open = s.id == expandedId
                    Column(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable { expandedId = if (open) null else s.id }
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    fmt.format(java.util.Date(s.startedAtMs)),
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = GsTheme.textPrimary,
                                )
                                Text(
                                    buildString {
                                        append(s.sourceLang.uppercase()).append(" → ").append(s.targetLang.uppercase())
                                        append(" · ")
                                        append(if (s.audioSource == "playback") "âm thanh cuộc gọi" else "micro")
                                        append(" · ")
                                        append(statusLabel(s.status))
                                    },
                                    fontSize = 12.sp,
                                    color = statusColor(s.status),
                                )
                            }
                            Text(
                                if (open) "▾" else "▸",
                                fontSize = 14.sp,
                                color = GsTheme.textHint,
                            )
                        }

                        if (open) {
                            if (expandedLines.isEmpty()) {
                                Text(
                                    "Phiên này không có câu nào được lưu.",
                                    fontSize = 13.sp,
                                    color = GsTheme.textHint,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                                )
                            } else {
                                Column(
                                    Modifier.padding(start = 10.dp, end = 10.dp, bottom = 8.dp),
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    // Mỗi câu trượt vào có trễ theo vị trí (stagger) — danh sách
                                    // "bung" tuần tự thay vì nhảy ra cùng lúc.
                                    expandedLines.forEachIndexed { idx, l ->
                                        TranscriptRow(
                                            TranscriptLine(
                                                seq = l.seq,
                                                atMs = l.elapsedMs,
                                                source = l.sourceText,
                                                translated = l.translatedText.orEmpty(),
                                            ),
                                            modifier = Modifier.staggerIn(idx.coerceAtMost(6)),
                                        )
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        GsActionButton(
                                            "Chép",
                                            container = GsTheme.cardBorder.copy(alpha = 0.35f),
                                            content = GsTheme.cyan,
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            copyText(savedExport(s, expandedLines))
                                        }
                                        GsActionButton(
                                            "Chia sẻ",
                                            container = GsTheme.accent.copy(alpha = 0.18f),
                                            content = GsTheme.accent,
                                            modifier = Modifier.weight(1f),
                                        ) { onShare(savedExport(s, expandedLines)) }
                                        GsActionButton(
                                            "Xoá phiên",
                                            container = GsTheme.red.copy(alpha = 0.18f),
                                            content = GsTheme.red,
                                            modifier = Modifier.weight(1f),
                                        ) {
                                            // Xoá trên IO thread rồi mới tăng revision: chạm
                                            // SQLite trên main thread sẽ rơi frame.
                                            revokeSession(s.id) {
                                                expandedId = null
                                                revision++
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        HorizontalDivider(color = GsTheme.cardBorder)
                    }
                }
            }
        }
    }

    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        GsActionButton(
            "Xoá toàn bộ lịch sử",
            enabled = sessions.isNotEmpty(),
            container = GsTheme.red.copy(alpha = 0.18f),
            content = GsTheme.red,
            modifier = Modifier.fillMaxWidth(),
        ) {
            revokeAll {
                expandedId = null
                revision++
            }
        }
    }
}

/** Xoá một phiên ngoài main thread, rồi báo lại UI. */
private fun revokeSession(id: String, done: () -> Unit) {
    kotlin.concurrent.thread {
        TranscriptLog.deleteSession(id)
        done()
    }
}

/** Xoá toàn bộ lịch sử ngoài main thread, rồi báo lại UI. */
private fun revokeAll(done: () -> Unit) {
    kotlin.concurrent.thread {
        TranscriptLog.deleteAll()
        done()
    }
}

private fun statusLabel(status: String): String = when (status) {
    SessionStatus.RUNNING -> "chưa đóng"
    SessionStatus.STOPPED -> "đã dừng"
    SessionStatus.INTERRUPTED -> "bị ngắt"
    else -> status
}

private fun statusColor(status: String): androidx.compose.ui.graphics.Color = when (status) {
    SessionStatus.RUNNING -> GsTheme.amber
    SessionStatus.STOPPED -> GsTheme.textSecondary
    SessionStatus.INTERRUPTED -> GsTheme.red
    else -> GsTheme.textHint
}

/** Văn bản xuất của một phiên đã lưu — cùng định dạng với bản RAM để không có hai kiểu. */
private fun savedExport(session: SessionRow, lines: List<LineRow>): String {
    val head = buildString {
        append("Phiên ").append(session.sourceLang.uppercase())
            .append(" → ").append(session.targetLang.uppercase())
        append(" · ").append(if (session.audioSource == "playback") "âm thanh cuộc gọi" else "micro")
        append(" · ").append(if (session.executionMode == "local") "trên máy" else "qua server")
    }
    val body = lines.joinToString("\n\n") { l ->
        "[${fmtClock(l.elapsedMs)}]\n${l.sourceText}\n${l.translatedText.orEmpty()}"
    }
    return "$head\n\n$body"
}

@Composable
private fun TranscriptRow(line: TranscriptLine, modifier: Modifier = Modifier) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(fmtClock(line.atMs), fontSize = 12.sp, color = GsTheme.cyan)
            Text(
                "  EN",
                fontSize = 11.sp,
                color = GsTheme.textHint,
            )
        }
        Text(line.source, fontSize = 14.sp, color = GsTheme.textSecondary)
        Text(
            line.translated,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            color = GsTheme.textPrimary,
        )
        HorizontalDivider(color = GsTheme.cardBorder)
    }
}

// ------------------------------------------------------------ Tóm tắt ----

/**
 * Tab tóm tắt: gọi SummaryController.summarize() khi người dùng bấm — KHÔNG tự gọi.
 *
 * Vì sao chặn ở UI dù lõi cũng kiểm readyToCall(): thông báo lỗi từ lõi là chuỗi thất bại,
 * còn ở UI người dùng cần biết *bấm gì tiếp theo* (mở Cài đặt) trước khi có chuyện gì xảy ra.
 */
@Composable
fun SummaryTab(onOpenSettings: () -> Unit) {
    val state by SummaryController.state.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    // Nạp lại cấu hình mỗi khi tab Cài đặt lưu (revision tăng), nếu không nút "Tóm tắt"
    // vẫn ở trạng thái vô hiệu dù người dùng vừa nhập key xong.
    val rev by SummaryPrefs.revision.collectAsStateWithLifecycle()
    val cfg = remember(rev) { SummaryPrefs.load(ctx) }
    val copyText = rememberClipboardWriter()
    // Theo dõi số câu đang giữ: chưa có câu nào thì bấm "Tóm tắt" chỉ nhận về lỗi
    // "hội thoại rỗng" — chặn trước và nói rõ cần làm gì.
    val lines by Transcript.lines.collectAsStateWithLifecycle()

    Column(
        Modifier
            .fillMaxSize()
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Tóm tắt cuộc trò chuyện", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = GsTheme.textPrimary)

        val configured = cfg.readyToCall()
        val canCall = configured && lines.isNotEmpty()

        when (val s = state) {
            is SummaryController.State.Idle -> {
                GsCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "Gửi toàn bộ hội thoại đang giữ trong RAM tới endpoint đã cấu hình " +
                                "để sinh bản tóm tắt.",
                            fontSize = 13.sp, color = GsTheme.textSecondary,
                        )
                        if (!configured) {
                            Text(
                                "Chưa bật hoặc chưa cấu hình. Mở tab \"Cài đặt\" để chọn preset, " +
                                    "nhập API key và bật công tắc \"Bật tóm tắt\".",
                                fontSize = 13.sp, color = GsTheme.amber,
                            )
                        } else if (lines.isEmpty()) {
                            Text(
                                "Chưa có câu nào trong nhật ký. Bắt đầu một phiên dịch ở tab " +
                                    "\"Dịch\" — nhật ký chỉ giữ trong RAM và mất khi tắt app.",
                                fontSize = 13.sp, color = GsTheme.amber,
                            )
                        }
                    }
                }
            }
            is SummaryController.State.Running -> {
                GsCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Đang tóm tắt…", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = GsTheme.accent)
                        // Progressbar vô hạn: không biết trước model trả lời bao lâu, hiện
                        // thanh chạy để người dùng hiểu là app không treo.
                        LinearProgressIndicator(
                            color = GsTheme.accent,
                            trackColor = GsTheme.cardBorder,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        TextButton(onClick = { SummaryController.cancel() }) {
                            Text("Huỷ", color = GsTheme.red)
                        }
                    }
                }
            }
            is SummaryController.State.Done -> {
                GsCard(Modifier.weight(1f)) {
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            "${s.model} · ${s.lineCount} câu · ${"%.1f".format(s.elapsedMs / 1000f)} giây",
                            fontSize = 12.sp, color = GsTheme.textSecondary,
                        )
                        SummaryBody(s.text)
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    GsActionButton("Chép", container = GsTheme.cyan.copy(alpha = 0.18f), content = GsTheme.cyan, modifier = Modifier.weight(1f)) {
                        copyText(s.text)
                    }
                    GsActionButton("Chia sẻ", container = GsTheme.accent.copy(alpha = 0.18f), content = GsTheme.accent, modifier = Modifier.weight(1f)) {
                        val send = Intent(Intent.ACTION_SEND).apply {
                            type = "text/plain"
                            putExtra(Intent.EXTRA_TEXT, s.text)
                        }
                        ctx.startActivity(Intent.createChooser(send, "Chia sẻ bản tóm tắt"))
                    }
                    GsActionButton("Làm lại", container = GsTheme.cardBorder.copy(alpha = 0.35f), content = GsTheme.textSecondary, modifier = Modifier.weight(1f)) {
                        SummaryController.reset()
                    }
                }
            }
            is SummaryController.State.Failed -> {
                GsCard {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("Không tóm tắt được", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = GsTheme.red)
                        Text(s.message, fontSize = 13.sp, color = GsTheme.textPrimary)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            GsActionButton("Thử lại", container = GsTheme.accent.copy(alpha = 0.18f), content = GsTheme.accent, modifier = Modifier.weight(1f)) {
                                SummaryController.summarize(ctx)
                            }
                            GsActionButton("Mở Cài đặt", container = GsTheme.cardBorder.copy(alpha = 0.35f), content = GsTheme.textSecondary, modifier = Modifier.weight(1f)) {
                                onOpenSettings()
                            }
                        }
                    }
                }
            }
        }

        Button(
            onClick = { SummaryController.summarize(ctx) },
            enabled = canCall,
            colors = ButtonDefaults.buttonColors(
                containerColor = GsTheme.accent,
                contentColor = Color(0xFF0B0B0F),
                disabledContainerColor = GsTheme.disabledBg,
                disabledContentColor = GsTheme.textSecondary,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp),
        ) {
            Text("Tóm tắt cuộc trò chuyện", fontWeight = FontWeight.Bold)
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
                    color = GsTheme.amber,
                    modifier = Modifier.padding(top = 6.dp),
                )
                // Ô việc cần làm: giữ dấu hiệu để người đọc biết đây là checklist chưa xong.
                line.startsWith("- [ ]") -> BulletLine("☐ " + line.removePrefix("- [ ]").trim())
                line.startsWith("- [x]") || line.startsWith("- [X]") ->
                    BulletLine("☑ " + line.substring(5).trim(), color = GsTheme.textSecondary)
                line.startsWith("- ") || line.startsWith("• ") -> BulletLine("• " + line.substring(2).trim())
                else -> Text(line, fontSize = 14.sp, color = GsTheme.textPrimary, lineHeight = 20.sp)
            }
        }
    }
}

@Composable
private fun BulletLine(text: String, color: Color = GsTheme.textPrimary) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(text, fontSize = 14.sp, color = color, lineHeight = 20.sp)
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
    var showKey by rememberSaveable { mutableStateOf(false) }
    var saved by rememberSaveable { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Cài đặt tóm tắt", fontSize = 18.sp, fontWeight = FontWeight.Bold, color = GsTheme.textPrimary)

        // ---- chọn preset ----
        GsCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Nhà cung cấp (preset)", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
                SummaryPresets.ALL.forEach { p ->
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                // Chọn preset điền sẵn baseUrl/model; người dùng vẫn sửa được tay.
                                cfg = cfg.copy(presetId = p.id, baseUrl = p.baseUrl, model = p.model)
                                saved = false
                            }
                            .padding(vertical = 6.dp),
                    ) {
                        Box(
                            Modifier
                                .size(16.dp)
                                .border(2.dp, if (cfg.presetId == p.id) GsTheme.accent else GsTheme.textHint, CircleShape)
                                .padding(3.dp)
                                .background(
                                    if (cfg.presetId == p.id) GsTheme.accent else androidx.compose.ui.graphics.Color.Transparent,
                                    CircleShape,
                                )
                        )
                        Column(Modifier.padding(start = 10.dp)) {
                            Text(p.label, fontSize = 14.sp, color = GsTheme.textPrimary)
                            Text(p.note, fontSize = 12.sp, color = GsTheme.textSecondary)
                        }
                    }
                }
            }
        }

        // ---- endpoint ----
        GsCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                GsField("Base URL", cfg.baseUrl, KeyboardType.Uri) {
                    cfg = cfg.copy(baseUrl = it); saved = false
                }
                GsField("Model", cfg.model, KeyboardType.Text) {
                    cfg = cfg.copy(model = it); saved = false
                }
                OutlinedTextField(
                    value = cfg.apiKey,
                    onValueChange = { cfg = cfg.copy(apiKey = it); saved = false },
                    label = { Text("API key") },
                    singleLine = true,
                    visualTransformation = if (showKey) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        TextButton(onClick = { showKey = !showKey }) {
                            Text(if (showKey) "Ẩn" else "Hiện", fontSize = 12.sp)
                        }
                    },
                    colors = gsFieldColors(),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }

        // ---- công tắc bật tóm tắt ----
        GsCard {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Bật tóm tắt", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = GsTheme.textPrimary)
                    Text(
                        "Chỉ là điều kiện gọi; app không tự tóm tắt bao giờ.",
                        fontSize = 12.sp, color = GsTheme.textSecondary,
                    )
                }
                GsSwitch(
                    checked = cfg.enabled,
                    onCheckedChange = { cfg = cfg.copy(enabled = it); saved = false },
                    description = "Bật tóm tắt",
                )
            }
        }

        // ---- cảnh báo riêng tư: phải nổi bật, không trộn chung với mô tả tính năng ----
        GsCard {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Riêng tư", fontSize = 14.sp, fontWeight = FontWeight.Bold, color = GsTheme.amber)
                Text(
                    "Khi bấm \"Tóm tắt\", nội dung hội thoại sẽ được gửi tới endpoint bạn cấu hình. " +
                        "LiveVoice không gửi gì nếu bạn không bấm.",
                    fontSize = 13.sp, color = GsTheme.textPrimary,
                )
                Text(
                    "API key được lưu dạng bản rõ trong bộ nhớ riêng của app (SharedPreferences, " +
                        "MODE_PRIVATE). Ai có quyền truy cập thiết bị có thể đọc được; không dùng " +
                        "máy đã root nếu bạn lo điều này.",
                    fontSize = 12.sp, color = GsTheme.textSecondary,
                )
            }
        }

        Button(
            onClick = {
                SummaryPrefs.save(ctx, cfg)
                saved = true
            },
            colors = ButtonDefaults.buttonColors(
                containerColor = GsTheme.accent,
                contentColor = androidx.compose.ui.graphics.Color(0xFF0B0B0F),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
        ) {
            Text(if (saved) "Đã lưu ✓" else "Lưu", fontWeight = FontWeight.Bold)
        }
        TextButton(onClick = {
            copyText(cfg.apiKey)
        }) {
            Text("Chép API key vào clipboard", fontSize = 12.sp, color = GsTheme.textSecondary)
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
        colors = gsFieldColors(),
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun gsFieldColors() = OutlinedTextFieldDefaults.colors(
    focusedTextColor = GsTheme.textPrimary,
    unfocusedTextColor = GsTheme.textPrimary,
    focusedBorderColor = GsTheme.accent,
    unfocusedBorderColor = GsTheme.cardBorder,
    cursorColor = GsTheme.accent,
    focusedLabelColor = GsTheme.accent,
    unfocusedLabelColor = GsTheme.textSecondary,
)

/** Nút hành động viền kiểu Game Space: nền alpha thấp + chữ màu accent. */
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
fun GsActionButton(
    label: String,
    container: androidx.compose.ui.graphics.Color,
    content: androidx.compose.ui.graphics.Color,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    OutlinedButton(
        onClick = onClick,
        enabled = enabled,
        interactionSource = interaction,
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.outlinedButtonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = GsTheme.cardBg,
            disabledContentColor = GsTheme.textHint,
        ),
        modifier = modifier
            .height(44.dp)
            .pressScale(interaction, pressedScale = 0.94f),
        // Ba nút chia đều một hàng: nhãn dài sẽ xuống dòng rồi bị chiều cao 44 dp cắt mất
        // chữ cuối. Ép một dòng + đệm ngang hẹp để nhãn luôn vừa.
        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
    ) {
        Text(label, fontSize = 13.sp, maxLines = 1, softWrap = false)
    }
}

/** Loading tròn nhỏ dùng chung, màu accent. */
@Composable
fun GsSpinner() {
    CircularProgressIndicator(color = GsTheme.accent, modifier = Modifier.size(20.dp))
}
