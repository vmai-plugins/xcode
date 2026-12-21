package digital.vmstudio.code.feature.editor

import android.graphics.Typeface
import android.os.Bundle
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.viewinterop.AndroidView
import digital.vmstudio.code.core.editor.ColorScheme
import digital.vmstudio.code.core.editor.EditorLanguage
import digital.vmstudio.code.core.editor.SyntaxHighlighter
import digital.vmstudio.code.core.editor.SyntaxHighlighters
import io.github.rosemoe.sora.event.ContentChangeEvent
import io.github.rosemoe.sora.event.SelectionChangeEvent
import io.github.rosemoe.sora.lang.EmptyLanguage
import io.github.rosemoe.sora.lang.analysis.AnalyzeManager
import io.github.rosemoe.sora.lang.analysis.SimpleAnalyzeManager
import io.github.rosemoe.sora.lang.styling.MappedSpans
import io.github.rosemoe.sora.lang.styling.Styles
import io.github.rosemoe.sora.lang.styling.TextStyle
import io.github.rosemoe.sora.text.ContentReference
import io.github.rosemoe.sora.widget.CodeEditor
import io.github.rosemoe.sora.widget.schemes.EditorColorScheme

@Composable
internal fun SoraCodeEditor(
    textFieldValue: TextFieldValue,
    language: EditorLanguage,
    fontSp: Float,
    wordWrap: Boolean,
    onValueChange: (TextFieldValue) -> Unit,
    onEditorReady: (CodeEditor?) -> Unit,
    modifier: Modifier = Modifier,
) {
    val latestOnValueChange by rememberUpdatedState(onValueChange)
    val latestOnEditorReady by rememberUpdatedState(onEditorReady)
    val colorScheme = editorColorScheme()

    val surfaceBg = MaterialTheme.colorScheme.surface.toArgb()
    val gutterBg = MaterialTheme.colorScheme.surfaceContainerLowest.toArgb()
    val gutterText = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f).toArgb()
    val currentLineBg = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.45f).toArgb()
    val primaryArgb = MaterialTheme.colorScheme.primary.toArgb()
    val selectionArgb = MaterialTheme.colorScheme.primary.copy(alpha = 0.25f).toArgb()

    val plainArgb = colorScheme.plain.toArgb()
    val keywordArgb = colorScheme.keyword.toArgb()
    val stringArgb = colorScheme.string.toArgb()
    val commentArgb = colorScheme.comment.toArgb()
    val numberArgb = colorScheme.number.toArgb()
    val functionArgb = colorScheme.function.toArgb()
    val typeArgb = colorScheme.type.toArgb()

    var editorRef by remember { mutableStateOf<CodeEditor?>(null) }
    var isSyncingFromCompose by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose {
            latestOnEditorReady(null)
            editorRef?.release()
            editorRef = null
        }
    }

    AndroidView(
        modifier = modifier,
        factory = { context ->
            CodeEditor(context).apply {
                typefaceText = Typeface.MONOSPACE
                typefaceLineNumber = Typeface.MONOSPACE
                isLineNumberEnabled = true
                isScalable = true
                isWordwrap = wordWrap
                setTextSize(fontSp)
                props.autoIndent = true
                props.symbolPairAutoCompletion = true

                subscribeEvent(ContentChangeEvent::class.java) { _, _ ->
                    if (!isSyncingFromCompose) {
                        val currentText = text.toString()
                        val cursorIndex = cursor.left.coerceIn(0, currentText.length)
                        latestOnValueChange(
                            TextFieldValue(
                                text = currentText,
                                selection = TextRange(cursorIndex),
                            ),
                        )
                    }
                }

                subscribeEvent(SelectionChangeEvent::class.java) { _, _ ->
                    if (!isSyncingFromCompose) {
                        val currentText = text.toString()
                        val start = cursor.left.coerceIn(0, currentText.length)
                        val end = cursor.right.coerceIn(0, currentText.length)
                        latestOnValueChange(
                            TextFieldValue(
                                text = currentText,
                                selection = TextRange(start, end),
                            ),
                        )
                    }
                }

                editorRef = this
                latestOnEditorReady(this)
            }
        },
        update = { editor ->
            editor.isWordwrap = wordWrap
            editor.setTextSize(fontSp)

            editor.colorScheme.apply {
                setColor(EditorColorScheme.WHOLE_BACKGROUND, surfaceBg)
                setColor(EditorColorScheme.LINE_NUMBER_BACKGROUND, gutterBg)
                setColor(EditorColorScheme.LINE_NUMBER, gutterText)
                setColor(EditorColorScheme.LINE_NUMBER_CURRENT, primaryArgb)
                setColor(EditorColorScheme.LINE_DIVIDER, gutterBg)
                setColor(EditorColorScheme.CURRENT_LINE, currentLineBg)
                setColor(EditorColorScheme.TEXT_NORMAL, plainArgb)
                setColor(EditorColorScheme.SELECTION_INSERT, primaryArgb)
                setColor(EditorColorScheme.SELECTION_HANDLE, primaryArgb)
                setColor(EditorColorScheme.SELECTED_TEXT_BACKGROUND, selectionArgb)
                setColor(EditorColorScheme.KEYWORD, keywordArgb)
                setColor(EditorColorScheme.LITERAL, stringArgb)
                setColor(EditorColorScheme.COMMENT, commentArgb)
                setColor(EditorColorScheme.OPERATOR, numberArgb)
                setColor(EditorColorScheme.FUNCTION_NAME, functionArgb)
                setColor(EditorColorScheme.IDENTIFIER_VAR, typeArgb)
            }

            if (editor.tag != language) {
                editor.tag = language
                val highlighter = SyntaxHighlighters.forLanguage(language)
                editor.setEditorLanguage(
                    if (language == EditorLanguage.PLAIN) {
                        EmptyLanguage()
                    } else {
                        RegexSoraLanguage(highlighter, colorScheme)
                    },
                )
            }

            val currentEditorText = editor.text.toString()
            if (currentEditorText != textFieldValue.text) {
                isSyncingFromCompose = true
                try {
                    editor.setText(textFieldValue.text)
                    val target = textFieldValue.selection.start.coerceIn(0, textFieldValue.text.length)
                    val pos = editor.text.indexer.getCharPosition(target)
                    editor.setSelection(pos.line, pos.column)
                } finally {
                    isSyncingFromCompose = false
                }
            }
        },
    )
}

private class RegexSoraLanguage(
    private val highlighter: SyntaxHighlighter,
    private val colorScheme: ColorScheme,
) : EmptyLanguage() {
    private val manager = RegexAnalyzeManager(highlighter, colorScheme)

    override fun getAnalyzeManager(): AnalyzeManager = manager
}

private class RegexAnalyzeManager(
    private val highlighter: SyntaxHighlighter,
    private val colorScheme: ColorScheme,
) : SimpleAnalyzeManager<Unit>() {
    override fun analyze(
        text: StringBuilder,
        delegate: Delegate<Unit>,
    ): Styles {
        val styles = Styles()
        val spans = MappedSpans.Builder()
        val source = text.toString()
        val lineStarts = computeLineStarts(source)

        val tokens = if (source.length <= 150_000) {
            highlighter.tokenize(source, colorScheme)
        } else {
            emptyList()
        }

        var lastPos = 0
        for (token in tokens) {
            if (token.start > lastPos) {
                addSpan(spans, lineStarts, lastPos, EditorColorScheme.TEXT_NORMAL)
            }
            val colorId = when (token.style.color) {
                colorScheme.keyword -> EditorColorScheme.KEYWORD
                colorScheme.string -> EditorColorScheme.LITERAL
                colorScheme.comment -> EditorColorScheme.COMMENT
                colorScheme.number -> EditorColorScheme.OPERATOR
                colorScheme.function -> EditorColorScheme.FUNCTION_NAME
                colorScheme.type -> EditorColorScheme.IDENTIFIER_VAR
                else -> EditorColorScheme.TEXT_NORMAL
            }
            addSpan(spans, lineStarts, token.start, colorId)
            lastPos = token.end
        }
        if (lastPos < source.length) {
            addSpan(spans, lineStarts, lastPos, EditorColorScheme.TEXT_NORMAL)
        }
        spans.determine(lineStarts.size)
        styles.spans = spans.build()
        return styles
    }

    override fun rerun() {
        // Triggered automatically by SoraEditor on content changes
    }

    override fun reset(content: ContentReference, extraArguments: Bundle) {
        super.reset(content, extraArguments)
    }

    private fun computeLineStarts(source: String): IntArray {
        val starts = ArrayList<Int>(256)
        starts.add(0)
        for (i in source.indices) {
            if (source[i] == '\n') {
                starts.add(i + 1)
            }
        }
        return starts.toIntArray()
    }

    private fun addSpan(
        spans: MappedSpans.Builder,
        lineStarts: IntArray,
        offset: Int,
        colorId: Int,
    ) {
        val idx = lineStarts.binarySearch(offset)
        val line = if (idx >= 0) idx else (-idx - 2).coerceAtLeast(0)
        val column = (offset - lineStarts[line]).coerceAtLeast(0)
        spans.addIfNeeded(line, column, TextStyle.makeStyle(colorId))
    }
}
