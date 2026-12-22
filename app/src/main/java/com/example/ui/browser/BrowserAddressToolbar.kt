package com.example.ui.browser

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.platform.TextToolbarStatus
import androidx.compose.ui.text.AnnotatedString

/**
 * Displays the native Android Copy/Cut/Paste/Select All floating toolbar anchored to the
 * browser URL bar when Compose's internal selection toolbar is not already showing.
 */
internal fun showAddressTextToolbar(
    textToolbar: TextToolbar,
    clipboardManager: ClipboardManager,
    anchorBounds: Rect,
    currentTextProvider: () -> String,
    onPaste: (String) -> Unit,
    onCutClear: () -> Unit,
    onSelectAll: () -> Unit
) {
    if (anchorBounds.isEmpty) return
    if (textToolbar.status == TextToolbarStatus.Shown) return

    val fullText = currentTextProvider()
    val canCopyOrCut = fullText.isNotEmpty()
    val canPaste = clipboardManager.hasText()
    if (!canCopyOrCut && !canPaste) return

    textToolbar.showMenu(
        rect = anchorBounds,
        onCopyRequested = if (canCopyOrCut) {
            {
                clipboardManager.setText(AnnotatedString(currentTextProvider()))
                textToolbar.hide()
            }
        } else null,
        onPasteRequested = if (canPaste) {
            {
                val pasted = clipboardManager.getText()?.text
                if (pasted != null) {
                    onPaste(pasted)
                }
                textToolbar.hide()
            }
        } else null,
        onCutRequested = if (canCopyOrCut) {
            {
                clipboardManager.setText(AnnotatedString(currentTextProvider()))
                onCutClear()
                textToolbar.hide()
            }
        } else null,
        onSelectAllRequested = if (canCopyOrCut) {
            {
                onSelectAll()
            }
        } else null
    )
}
