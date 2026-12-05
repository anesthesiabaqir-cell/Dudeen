package com.example.ui.components

import androidx.compose.foundation.text.BasicTextField
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ui.i18n.AppStrings
import com.example.ui.i18n.LocalAppLanguage
import com.example.ui.theme.GeoOnSurface
import com.example.ui.theme.GeoOnSurfaceVariant
import com.example.ui.theme.GeoPrimary
import com.example.util.formatManualTranslations
import com.example.util.parseManualTranslations

@Composable
fun ManualTranslationInputRow(
    currentManualTranslation: String,
    onSave: (String) -> Unit,
    modifier: Modifier = Modifier,
    isDark: Boolean = false,
    displayTag: String? = null,
    appLanguage: String = LocalAppLanguage.current
) {
    val strings = remember(appLanguage) { AppStrings.get(appLanguage) }
    val translations = remember(currentManualTranslation) {
        parseManualTranslations(currentManualTranslation)
    }
    var textValue by remember { mutableStateOf("") }
    var editingIndex by remember { mutableStateOf<Int?>(null) }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ManualTranslationDisplay(currentManualTranslation, isDark = isDark, testTag = displayTag,
            onEdit = { index -> editingIndex = index; textValue = translations[index] },
            onRemove = { index ->
                editingIndex = null
                textValue = ""
                onSave(formatManualTranslations(translations.filterIndexed { i, _ -> i != index }))
            })
        // Input row to add new translations or edit selected one
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            BasicTextField(value = textValue, onValueChange = { textValue = it },
                modifier = Modifier.weight(1f).entryFrame().testTag("manual_translation_input"),
                maxLines = 4, cursorBrush = SolidColor(GeoPrimary),
                textStyle = MaterialTheme.typography.bodyMedium.copy(fontSize = 13.sp, lineHeight = 18.sp,
                    color = GeoOnSurface, textDirection = TextDirection.Content),
                decorationBox = { inner ->
                    Box(contentAlignment = Alignment.CenterStart) {
                        if (textValue.isEmpty()) Text(if (editingIndex != null) strings.editTranslationPlaceholder
                            else if (translations.isEmpty()) strings.customTranslationPlaceholder else strings.addMoreTranslationPlaceholder,
                            fontSize = 12.sp, lineHeight = 15.sp, color = GeoOnSurfaceVariant)
                        inner()
                    }
                })
            EntryAction(if (editingIndex == null) strings.colorPickerAddButton else strings.confirm, "save_manual_translation_button") {
                    val trimmed = textValue.trim()
                    if (trimmed.isNotBlank()) {
                        val newItems = trimmed.split("\n", "\r\n")
                            .map { it.trim() }
                            .filter { it.isNotBlank() }

                        val currentIdx = editingIndex
                        val updated = if (currentIdx != null && currentIdx in translations.indices) {
                            translations.toMutableList().apply {
                                removeAt(currentIdx)
                                add(currentIdx, newItems.first())
                                if (newItems.size > 1) {
                                    addAll(currentIdx + 1, newItems.drop(1))
                                }
                            }
                        } else {
                            (translations + newItems).distinct()
                        }
                        onSave(formatManualTranslations(updated))
                        textValue = ""
                        editingIndex = null
                    } else if (translations.isEmpty()) {
                        onSave("")
                    }
            }
        }
    }
}
