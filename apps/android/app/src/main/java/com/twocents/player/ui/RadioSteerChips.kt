package com.twocents.player.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.twocents.player.data.RadioSteer
import com.twocents.player.ui.theme.AccentMint
import com.twocents.player.ui.theme.MidnightBackground
import com.twocents.player.ui.theme.TextSecondary
import com.twocents.player.ui.theme.TextTertiary

/**
 * 电台诉求：「懂我」= 根据最近收听自动判断；预设或一句话 = 明确告诉电台想听什么。
 * 电台未开启时点选即开播；进行中点选会保留当前歌曲并立即重排后续。
 */
@Composable
internal fun RadioSteerChips(
    selectedLabel: String?,
    onSelect: (String?) -> Unit,
    onCustom: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    var isEditing by remember { mutableStateOf(false) }
    val presetLabels = remember { RadioSteer.PRESETS.map { it.label } }
    val customLabel = selectedLabel?.takeIf { it !in presetLabels }

    Column(modifier = modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(
            text = "此刻想听",
            style = MaterialTheme.typography.labelLarge,
            color = TextTertiary,
        )
        Row(
            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SteerChip(label = "懂我", isSelected = selectedLabel == null, onClick = { onSelect(null) })
            presetLabels.forEach { label ->
                SteerChip(label = label, isSelected = selectedLabel == label, onClick = { onSelect(label) })
            }
            SteerChip(
                label = customLabel?.let { "“$it”" } ?: "说一句…",
                isSelected = customLabel != null,
                onClick = { isEditing = true },
            )
        }
    }

    if (isEditing) {
        var text by remember { mutableStateOf(customLabel.orEmpty()) }
        val submit = {
            val trimmed = text.trim()
            isEditing = false
            if (trimmed.isNotEmpty()) onCustom(trimmed)
        }
        AlertDialog(
            onDismissRequest = { isEditing = false },
            title = { Text("想听点什么？") },
            text = {
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it.take(60) },
                    placeholder = { Text("比如：下雨天适合的爵士，或者 周杰伦早期那种") },
                    singleLine = false,
                    maxLines = 3,
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { submit() }),
                )
            },
            confirmButton = { TextButton(onClick = { submit() }) { Text("就听这个") } },
            dismissButton = { TextButton(onClick = { isEditing = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun SteerChip(label: String, isSelected: Boolean, onClick: () -> Unit) {
    Surface(
        modifier = Modifier
            .heightIn(min = 38.dp)
            .semantics { selected = isSelected },
        shape = RoundedCornerShape(19.dp),
        color = if (isSelected) AccentMint else Color.White.copy(alpha = 0.07f),
        border = BorderStroke(1.dp, if (isSelected) AccentMint else Color.White.copy(alpha = 0.10f)),
    ) {
        Text(
            text = label,
            modifier = Modifier
                .clickable(role = Role.Button, onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 9.dp),
            style = MaterialTheme.typography.labelLarge,
            color = if (isSelected) MidnightBackground else TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
