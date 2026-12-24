package dev.mirutime.app.features.settings.ui

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import dev.mirutime.app.R
import dev.mirutime.app.features.settings.data.AppSettings
import dev.mirutime.uikit.AppBottomSheet
import dev.mirutime.uikit.LocalMiruExtraColors
import dev.mirutime.uikit.MiruSpace
import dev.mirutime.uikit.MiruTextField
import dev.mirutime.uikit.SettingsSwitchRow
import dev.mirutime.uikit.SheetHeaderAction
import dev.mirutime.uikit.SheetSection

// The LLM system prompt: editor with the two placeholders, saved presets
// (tap loads, cross deletes), "save as preset" by name, and the locale switch
// for the language names put into the placeholders. Applies on Apply.
@Composable
fun PromptManagerSheet(
    onClose: () -> Unit,
    titleRes: Int = R.string.st_tr_system_prompt,
    descriptionRes: Int = R.string.st_tr_prompt_sheet_desc,
    initialText: String = AppSettings.activePrompt,
    onSaveText: (String) -> Unit = { AppSettings.activePrompt = it },
    rawMode: Boolean? = null,
    onRawModeChange: ((Boolean) -> Unit)? = null,
) {
    val s = AppSettings
    var text by remember(initialText) { mutableStateOf(initialText) }
    var englishNames by remember { mutableStateOf(s.promptEnglishLocale) }
    var draftRawMode by remember(rawMode) { mutableStateOf(rawMode ?: false) }
    var presetName by remember { mutableStateOf("") }
    val extra = LocalMiruExtraColors.current
    val clean = presetName.trim()

    AppBottomSheet(
        title = stringResource(titleRes),
        description = stringResource(descriptionRes),
        onClose = onClose,
        doneLabel = stringResource(R.string.st_apply),
        onDone = {
            onSaveText(text)
            s.promptEnglishLocale = englishNames
            if (rawMode != null && onRawModeChange != null) {
                onRawModeChange(draftRawMode)
            }
            onClose()
        },
        headerAction = {
            SheetHeaderAction(
                label = stringResource(R.string.st_tr_prompt_reset),
                enabled = text.isNotEmpty() || (rawMode != null && draftRawMode),
                onClick = {
                    text = ""
                    draftRawMode = false
                },
            )
        },
    ) {
        MiruTextField(
            value = text,
            onValueChange = { text = it },
            label = stringResource(R.string.st_tr_prompt_label),
            placeholder = stringResource(R.string.st_tr_prompt_placeholder),
            singleLine = false,
            minLines = 4,
            maxLines = 10,
            modifier = Modifier.fillMaxWidth(),
        )
        Text(
            text = stringResource(R.string.st_tr_prompt_placeholders),
            style = MaterialTheme.typography.bodySmall,
            color = extra.muted,
            modifier = Modifier.padding(top = MiruSpace.Xs),
        )
        SheetSection(title = stringResource(R.string.st_tr_presets)) {
            if (s.promptPresets.isEmpty()) {
                Text(
                    text = stringResource(R.string.st_tr_presets_empty),
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.muted,
                )
            }
            s.promptPresets.toList().forEach { (name, prompt) ->
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = { text = prompt }, modifier = Modifier.weight(1f)) {
                        Text(
                            text = name,
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.fillMaxWidth(),
                            maxLines = 1,
                        )
                    }
                    IconButton(onClick = { s.promptPresets.removeAll { it.first == name } }) {
                        Icon(
                            imageVector = Icons.Filled.Close,
                            contentDescription = stringResource(R.string.st_delete),
                            tint = extra.muted,
                            modifier = Modifier.padding(0.dp),
                        )
                    }
                }
            }
            MiruTextField(
                value = presetName,
                onValueChange = { presetName = it.take(32) },
                label = stringResource(R.string.st_tr_preset_name),
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = MiruSpace.S),
            )
            TextButton(
                onClick = {
                    s.promptPresets.removeAll { it.first.equals(clean, ignoreCase = true) }
                    s.promptPresets.add(0, clean to text)
                    presetName = ""
                },
                enabled = clean.isNotEmpty() && text.isNotBlank(),
            ) {
                Text(
                    text = stringResource(R.string.st_tr_preset_save),
                    style = MaterialTheme.typography.labelLarge,
                )
            }
        }
        SettingsSwitchRow(
            title = stringResource(R.string.st_tr_english_names),
            subtitle = stringResource(R.string.st_tr_english_names_desc),
            checked = englishNames,
            onChange = { englishNames = it },
            horizontalPadding = 0.dp,
        )
        if (rawMode != null && onRawModeChange != null) {
            SettingsSwitchRow(
                title = stringResource(R.string.st_tr_prompt_raw_mode),
                subtitle = stringResource(R.string.st_tr_prompt_raw_mode_desc),
                checked = draftRawMode,
                onChange = { draftRawMode = it },
                horizontalPadding = 0.dp,
            )
            if (draftRawMode) {
                Text(
                    text = stringResource(R.string.st_tr_prompt_raw_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = extra.muted,
                    modifier = Modifier.padding(top = MiruSpace.Xs),
                )
            }
        }
    }
}
