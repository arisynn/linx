package dev.linx.app.terminal

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodManager

/**
 * Termux-style zero-drop native Android IME receiver.
 * Uses InputType.TYPE_NULL + direct BaseInputConnection callbacks so fast typing,
 * multi-character bursts, Gboard/Xiaomi IME, and hardware keyboards stream straight
 * to the PTY with zero Compose TextField state-reset collisions or dropped characters.
 */
class TerminalInputView(context: Context) : View(context) {

    var onTextInput: (String) -> Unit = {}
    var onRawBytes: (ByteArray) -> Unit = {}
    var isAppCursorKeys: () -> Boolean = { false }
    var isCtrlActive: () -> Boolean = { false }
    var isAltActive: () -> Boolean = { false }
    var isShiftActive: () -> Boolean = { false }
    var onConsumeOneShotModifiers: () -> Unit = {}

    private var activeComposing: String = ""

    init {
        isFocusable = true
        isFocusableInTouchMode = true
    }

    override fun onCheckIsTextEditor(): Boolean = true

    fun showKeyboard() {
        requestFocus()
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.showSoftInput(this, 0)
    }

    fun hideKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
        imm?.hideSoftInputFromWindow(windowToken, 0)
    }

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = InputType.TYPE_NULL
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_ACTION_NONE
        activeComposing = ""

        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val str = text?.toString().orEmpty()
                if (activeComposing.isNotEmpty()) {
                    // Replace previously echoed composing chars with final committed text
                    emitDelta(activeComposing, str)
                    activeComposing = ""
                } else if (str.isNotEmpty()) {
                    dispatchCommittedText(str)
                }
                return true
            }

            override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean {
                val next = text?.toString().orEmpty()
                emitDelta(activeComposing, next)
                activeComposing = next
                return true
            }

            override fun finishComposingText(): Boolean {
                activeComposing = ""
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                if (beforeLength > 0) {
                    if (activeComposing.isNotEmpty()) {
                        val drop = minOf(beforeLength, activeComposing.length)
                        activeComposing = activeComposing.dropLast(drop)
                    }
                    onRawBytes(ByteArray(beforeLength) { 0x7F })
                } else if (beforeLength == 0 && afterLength == 0) {
                    // Some Android IMEs signal Backspace on empty buffer with (0, 0)
                    onRawBytes(byteArrayOf(0x7F))
                }
                return true
            }

            override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean {
                return deleteSurroundingText(beforeLength, afterLength)
            }

            @Suppress("DEPRECATION")
            override fun sendKeyEvent(event: KeyEvent): Boolean {
                return when (event.action) {
                    KeyEvent.ACTION_DOWN -> handleKeyDown(event.keyCode, event)
                    KeyEvent.ACTION_MULTIPLE -> {
                        val chars = event.characters
                        if (!chars.isNullOrEmpty()) {
                            dispatchCommittedText(chars)
                            true
                        } else {
                            super.sendKeyEvent(event)
                        }
                    }
                    else -> true
                }
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (handleKeyDown(keyCode, event)) return true
        return super.onKeyDown(keyCode, event)
    }

    private fun emitDelta(prev: String, next: String) {
        var common = 0
        val minLen = minOf(prev.length, next.length)
        while (common < minLen && prev[common] == next[common]) {
            common++
        }
        val toDelete = prev.length - common
        if (toDelete > 0) {
            onRawBytes(ByteArray(toDelete) { 0x7F })
        }
        if (common < next.length) {
            dispatchCommittedText(next.substring(common))
        }
    }

    private fun dispatchCommittedText(text: String) {
        val ctrl = isCtrlActive()
        val alt = isAltActive()
        val shift = isShiftActive()

        if (!ctrl && !alt && !shift) {
            val normalized = text.replace('\n', '\r')
            onTextInput(normalized)
            return
        }

        for (rawCh in text) {
            if (rawCh == '\n') {
                onTextInput("\r")
                continue
            }
            val ch = if (shift) applyShift(rawCh) else rawCh
            if (ctrl) {
                val ctrlByte = mapCtrlByte(ch)
                if (ctrlByte != null) {
                    if (alt) onRawBytes(byteArrayOf(0x1B, ctrlByte))
                    else onRawBytes(byteArrayOf(ctrlByte))
                    onConsumeOneShotModifiers()
                    continue
                }
            }
            if (alt) {
                onTextInput("\u001B$ch")
            } else {
                onTextInput(ch.toString())
            }
            onConsumeOneShotModifiers()
        }
    }

    private fun handleKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK ||
            keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
            keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
        ) {
            return false
        }

        val ctrl = event.isCtrlPressed || isCtrlActive()
        val alt = event.isAltPressed || isAltActive()
        val shift = event.isShiftPressed || isShiftActive()
        val appCursor = isAppCursorKeys()

        val seq: String? = when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                activeComposing = ""
                if (alt) "\u001B\r" else "\r"
            }
            KeyEvent.KEYCODE_DEL -> {
                if (activeComposing.isNotEmpty()) activeComposing = activeComposing.dropLast(1)
                if (alt) "\u001B\u007F" else "\u007F"
            }
            KeyEvent.KEYCODE_FORWARD_DEL -> "\u001B[3~"
            KeyEvent.KEYCODE_TAB -> if (shift) "\u001B[Z" else "\t"
            KeyEvent.KEYCODE_ESCAPE -> "\u001B"
            KeyEvent.KEYCODE_DPAD_UP -> arrowSeq('A', appCursor, shift, alt, ctrl)
            KeyEvent.KEYCODE_DPAD_DOWN -> arrowSeq('B', appCursor, shift, alt, ctrl)
            KeyEvent.KEYCODE_DPAD_RIGHT -> arrowSeq('C', appCursor, shift, alt, ctrl)
            KeyEvent.KEYCODE_DPAD_LEFT -> arrowSeq('D', appCursor, shift, alt, ctrl)
            KeyEvent.KEYCODE_MOVE_HOME -> if (appCursor) "\u001BOH" else "\u001B[H"
            KeyEvent.KEYCODE_MOVE_END -> if (appCursor) "\u001BOF" else "\u001B[F"
            KeyEvent.KEYCODE_PAGE_UP -> "\u001B[5~"
            KeyEvent.KEYCODE_PAGE_DOWN -> "\u001B[6~"
            else -> null
        }

        if (seq != null) {
            onTextInput(seq)
            if (isCtrlActive() || isAltActive() || isShiftActive()) {
                onConsumeOneShotModifiers()
            }
            return true
        }

        val uni = event.getUnicodeChar(event.metaState and KeyEvent.META_CTRL_MASK.inv() and KeyEvent.META_ALT_MASK.inv())
        if (uni != 0 && !Character.isISOControl(uni)) {
            val ch = uni.toChar()
            dispatchCommittedText(ch.toString())
            return true
        }
        return false
    }

    private fun arrowSeq(dir: Char, appCursor: Boolean, shift: Boolean, alt: Boolean, ctrl: Boolean): String {
        val mod = 1 + (if (shift) 1 else 0) + (if (alt) 2 else 0) + (if (ctrl) 4 else 0)
        if (mod > 1) {
            return "\u001B[1;${mod}$dir"
        }
        return if (appCursor) "\u001BO$dir" else "\u001B[$dir"
    }

    companion object {
        fun applyShift(ch: Char): Char = when (ch) {
            in 'a'..'z' -> ch.uppercaseChar()
            '1' -> '!'
            '2' -> '@'
            '3' -> '#'
            '4' -> '$'
            '5' -> '%'
            '6' -> '^'
            '7' -> '&'
            '8' -> '*'
            '9' -> '('
            '0' -> ')'
            '-' -> '_'
            '=' -> '+'
            '[' -> '{'
            ']' -> '}'
            '\\' -> '|'
            ';' -> ':'
            '\'' -> '"'
            ',' -> '<'
            '.' -> '>'
            '/' -> '?'
            '`' -> '~'
            else -> ch
        }

        fun mapCtrlByte(ch: Char): Byte? {
            val upper = ch.uppercaseChar()
            return when {
                upper in 'A'..'Z' -> (upper.code - 'A'.code + 1).toByte()
                ch == ' ' || ch == '@' || ch == '2' -> 0x00.toByte()
                ch == '[' || ch == '3' -> 0x1B.toByte()
                ch == '\\' || ch == '4' -> 0x1C.toByte()
                ch == ']' || ch == '5' -> 0x1D.toByte()
                ch == '^' || ch == '6' -> 0x1E.toByte()
                ch == '_' || ch == '/' || ch == '7' -> 0x1F.toByte()
                else -> null
            }
        }
    }
}
