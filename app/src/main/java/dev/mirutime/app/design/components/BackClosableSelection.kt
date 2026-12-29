package dev.mirutime.app.design.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.text.selection.rememberSelectionState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

// Back dismisses the text selection toolbar before the screen/sheet.
@Composable
fun BackClosableSelection(
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    val state = rememberSelectionState()
    BackHandler(enabled = state.selectedTexts.isNotEmpty()) { state.clear() }
    SelectionContainer(state = state, modifier = modifier) { content() }
}
