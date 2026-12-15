package com.livevoice.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val languages = linkedMapOf(
    "auto" to "Tự nhận diện",
    "vi" to "Tiếng Việt",
    "en" to "Tiếng Anh",
    "zh" to "Tiếng Trung",
    "ja" to "Tiếng Nhật",
    "ko" to "Tiếng Hàn",
    "de" to "Tiếng Đức",
)

internal fun langLabel(code: String) = languages[code] ?: code

/** Đổi chỗ hai mã trong cùng một lần chạm. Không dùng tự nhận diện làm đích. */
@Composable
internal fun LanguagePair(
    source: String,
    target: String,
    onSource: (String) -> Unit,
    onTarget: (String) -> Unit,
    enabled: Boolean = true,
    allowAuto: Boolean = true,
    sourceLabel: String = "Nguồn",
    targetLabel: String = "Đích",
) {
    val canSwap = enabled && source != "auto" && source != target
    val onSwap = {
        onSource(target)
        onTarget(source)
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val narrow = maxWidth.value / LocalDensity.current.fontScale < 292f
        val swap: @Composable () -> Unit = {
            IconButton(
                onClick = onSwap,
                enabled = canSwap,
                modifier = Modifier.size(48.dp)
                    .background(if (canSwap) GsTheme.accentSoft else GsTheme.disabledBg, CircleShape)
                    .semantics { contentDescription = "Đổi chỗ hai ngôn ngữ" },
            ) {
                IconTranslate(if (canSwap) GsTheme.accent else GsTheme.textHint, Modifier.size(24.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (narrow) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    LanguageField(sourceLabel, source, enabled, allowAuto, Modifier.fillMaxWidth(), onSource)
                    LanguageField(targetLabel, target, enabled, false, Modifier.fillMaxWidth(), onTarget)
                }
                swap()
            } else {
                LanguageField(sourceLabel, source, enabled, allowAuto, Modifier.weight(1f), onSource)
                swap()
                LanguageField(targetLabel, target, enabled, false, Modifier.weight(1f), onTarget)
            }
        }
    }
}

@Composable
private fun LanguageField(
    label: String,
    value: String,
    enabled: Boolean,
    allowAuto: Boolean,
    modifier: Modifier,
    onPick: (String) -> Unit,
) {
    var expanded by remember(enabled) { mutableStateOf(false) }
    Box(modifier) {
        Column(
            Modifier.fillMaxWidth().heightIn(min = 64.dp).clip(GsTheme.control)
                .background(GsTheme.raised).clickable(enabled = enabled, role = Role.Button) { expanded = true }
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(label, Modifier.weight(1f), color = GsTheme.textSecondary, fontSize = 13.sp, lineHeight = 18.sp)
                if (enabled) Chevron(expanded)
            }
            Text(langLabel(value), fontSize = 17.sp, lineHeight = 24.sp, fontWeight = FontWeight.SemiBold)
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            languages.forEach { (code, name) ->
                if (allowAuto || code != "auto") {
                    val active = value == code
                    DropdownMenuItem(
                        text = { Text(name, color = if (active) GsTheme.accent else GsTheme.textPrimary,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal) },
                        modifier = Modifier.heightIn(min = 48.dp).semantics { selected = active },
                        onClick = { expanded = false; onPick(code) },
                    )
                }
            }
        }
    }
}
