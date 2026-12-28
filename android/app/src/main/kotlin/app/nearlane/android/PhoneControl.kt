package app.nearlane.android

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.accessibilityservice.GestureDescription.StrokeDescription
import android.accessibilityservice.InputMethod
import android.content.Context
import android.content.Intent
import android.graphics.Path
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.icu.text.BreakIterator
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.InputType
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi
import app.nearlane.core.VideoKey
import app.nearlane.core.VideoTouch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Taps, swipes and types for the Mac. An accessibility service is the only way Android lets an app do that, and someone
 * has to turn it on in Android's settings. [PhoneVideo] passes things on only while the Mac is showing this screen.
 *
 * From Android 13 it sees only the text around the cursor of the field in use, never the rest of the screen: see
 * res/xml-v33/control.xml.
 */
class PhoneControl : AccessibilityService() {
    private class Finger(val phase: String, val x: Float, val y: Float)

    private val main = Handler(Looper.getMainLooper())
    // The finger. Main thread only.
    private val waiting = ArrayDeque<Finger>()
    /** The last piece of a touch that is still down. */
    private var stroke: StrokeDescription? = null
    private var x = 0f
    private var y = 0f
    private var busy = false

    override fun onServiceConnected() { _running.value = this }
    override fun onUnbind(intent: Intent?): Boolean { gone(); return false }
    override fun onDestroy() { gone(); super.onDestroy() }
    private fun gone() { if (_running.value === this) _running.value = null }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit
    override fun onInterrupt() = Unit

    // MARK: Touch

    fun touch(touch: VideoTouch) { main.post { add(touch) } }

    /** Lifts the finger if the Mac left it down. */
    fun letGo() { main.post { waiting.clear(); if (stroke != null) { waiting.add(Finger(VideoTouch.UP, x, y)); next() } } }

    private fun add(touch: VideoTouch) {
        val size = Point()
        @Suppress("DEPRECATION") getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY).getRealSize(size)
        val finger = Finger(touch.phase, (touch.x.coerceIn(0.0, 1.0) * (size.x - 1)).toFloat(), (touch.y.coerceIn(0.0, 1.0) * (size.y - 1)).toFloat())
        // Android takes one piece at a time. Only the latest place matters, so the finger never lags behind.
        if (finger.phase == VideoTouch.MOVE && waiting.lastOrNull()?.phase == VideoTouch.MOVE) waiting.removeLast()
        waiting.add(finger)
        next()
    }

    private fun next() {
        while (!busy) {
            val finger = waiting.removeFirstOrNull() ?: return
            val before = stroke
            when (finger.phase) {
                VideoTouch.DOWN -> {
                    // One finger only, so the last touch ends first.
                    if (before != null) { waiting.addFirst(finger); send(before.continueStroke(line(x, y), 0, 1, false), false) }
                    else { x = finger.x; y = finger.y; send(StrokeDescription(line(x, y), 0, 1, true), true) }
                }
                // Without a touch to go on from, Android ended it because someone touched the phone itself.
                VideoTouch.MOVE -> if (before != null && (finger.x != x || finger.y != y)) send(before.continueStroke(line(finger.x, finger.y), 0, MOVE_MS, true), true)
                VideoTouch.UP -> if (before != null) send(before.continueStroke(line(finger.x, finger.y), 0, 1, false), false)
            }
        }
    }

    /** From where the finger is. A path without length stays in place. */
    private fun line(toX: Float, toY: Float) = Path().apply {
        moveTo(x, y)
        if (toX != x || toY != y) lineTo(toX, toY)
        x = toX; y = toY
    }

    private fun send(piece: StrokeDescription, stays: Boolean) {
        busy = true
        stroke = if (stays) piece else null
        val taken = dispatchGesture(GestureDescription.Builder().addStroke(piece).build(), object : GestureResultCallback() {
            override fun onCompleted(gesture: GestureDescription?) { busy = false; next() }
            override fun onCancelled(gesture: GestureDescription?) { busy = false; stroke = null; next() }
        }, main)
        if (!taken) { busy = false; stroke = null }
    }

    // MARK: Buttons and typing

    fun press(key: String) { main.post { doPress(key) } }
    fun type(text: String) { main.post { if (Build.VERSION.SDK_INT >= 33) connection()?.commitText(text, 1, null) else edit { it.replace(text) } } }

    private fun doPress(key: String) {
        when (key) {
            VideoKey.BACK -> performGlobalAction(GLOBAL_ACTION_BACK)
            VideoKey.HOME -> performGlobalAction(GLOBAL_ACTION_HOME)
            VideoKey.RECENTS -> performGlobalAction(GLOBAL_ACTION_RECENTS)
            else -> if (Build.VERSION.SDK_INT >= 33) pressInField(key) else pressInNode(key)
        }
    }

    @RequiresApi(33) private fun connection() = inputMethod?.currentInputConnection

    @RequiresApi(33) private fun pressInField(key: String) {
        val field = connection() ?: return
        if (key == VideoKey.SELECT_ALL) { field.performContextMenuAction(android.R.id.selectAll); return }
        if (key == VideoKey.ENTER) {
            // Search, Send or Next, when that is what the phone's own keyboard would show.
            val options = inputMethod?.currentInputEditorInfo?.imeOptions ?: 0
            val action = options and EditorInfo.IME_MASK_ACTION
            if (options and EditorInfo.IME_FLAG_NO_ENTER_ACTION == 0 && action != EditorInfo.IME_ACTION_NONE && action != EditorInfo.IME_ACTION_UNSPECIFIED) {
                field.performEditorAction(action)
                return
            }
        }
        if (key in EDITS && editInField(field, key)) return
        val code = CODES[key] ?: return
        field.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
        field.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    }

    /**
     * Deletes and moves the way typing does. A key press takes another route through Android, and can arrive after
     * letters typed later. Returns false for the few places that only know keys, such as terminals.
     */
    @RequiresApi(33) private fun editInField(field: InputMethod.AccessibilityInputConnection, key: String): Boolean {
        if (inputMethod?.currentInputEditorInfo?.inputType == InputType.TYPE_NULL) return false
        val near = field.getSurroundingText(NEAR, NEAR, 0) ?: return false
        val text = near.text.toString()
        val from = minOf(near.selectionStart, near.selectionEnd); val to = maxOf(near.selectionStart, near.selectionEnd)
        if (from < 0 || to > text.length || near.offset < 0) return false
        // Whole characters as people see them, so an emoji goes in one go.
        val characters = BreakIterator.getCharacterInstance().apply { setText(text) }
        val before = if (from == 0) 0 else characters.preceding(from); val after = if (to == text.length) to else characters.following(to)
        when (key) {
            VideoKey.DELETE, VideoKey.FORWARD_DELETE ->
                if (from != to) field.commitText("", 1, null)
                else if (key == VideoKey.DELETE) field.deleteSurroundingText(from - before, 0) else field.deleteSurroundingText(0, after - to)
            VideoKey.LEFT, VideoKey.RIGHT -> {
                val place = near.offset + if (key == VideoKey.LEFT) (if (from != to) from else before) else (if (from != to) to else after)
                field.setSelection(place, place)
            }
        }
        return true
    }

    // Before Android 13 there is no way to type, only to replace a field's whole text.

    private class Field(val node: AccessibilityNodeInfo, var text: String, var from: Int, var to: Int) {
        fun replace(new: String) { text = text.replaceRange(from, to, new); from += new.length; to = from }
    }

    private fun edit(change: (Field) -> Unit) {
        val node = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return
        // A password reads as dots, so replacing it would break it.
        if (!node.isEditable || node.isPassword) return
        val text = if (node.isShowingHintText) "" else node.text?.toString() ?: ""
        val start = node.textSelectionStart.takeIf { it in 0..text.length } ?: text.length
        val end = node.textSelectionEnd.takeIf { it in 0..text.length } ?: text.length
        val field = Field(node, text, minOf(start, end), maxOf(start, end))
        change(field)
        if (field.text != text) {
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, field.text)
            })
        }
        node.performAction(AccessibilityNodeInfo.ACTION_SET_SELECTION, Bundle().apply {
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, field.from)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, field.to)
        })
    }

    private fun pressInNode(key: String) = edit { field ->
        val picked = field.from != field.to
        when (key) {
            VideoKey.DELETE -> { if (!picked && field.from > 0) field.from = field.text.offsetByCodePoints(field.from, -1); field.replace("") }
            VideoKey.FORWARD_DELETE -> { if (!picked && field.to < field.text.length) field.to = field.text.offsetByCodePoints(field.to, 1); field.replace("") }
            VideoKey.LEFT -> { if (!picked && field.from > 0) field.from = field.text.offsetByCodePoints(field.from, -1); field.to = field.from }
            VideoKey.RIGHT -> { if (!picked && field.to < field.text.length) field.to = field.text.offsetByCodePoints(field.to, 1); field.from = field.to }
            VideoKey.SELECT_ALL -> { field.from = 0; field.to = field.text.length }
            VideoKey.ENTER -> if (field.node.isMultiLine) field.replace("\n")
                else if (Build.VERSION.SDK_INT >= 30) field.node.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.id)
        }
    }

    companion object {
        /** Long enough for Android to see a movement, short enough to follow the Mac. */
        private const val MOVE_MS = 16L
        private val CODES = mapOf(
            VideoKey.ENTER to KeyEvent.KEYCODE_ENTER, VideoKey.TAB to KeyEvent.KEYCODE_TAB, VideoKey.DELETE to KeyEvent.KEYCODE_DEL,
            VideoKey.FORWARD_DELETE to KeyEvent.KEYCODE_FORWARD_DEL, VideoKey.LEFT to KeyEvent.KEYCODE_DPAD_LEFT, VideoKey.RIGHT to KeyEvent.KEYCODE_DPAD_RIGHT,
            VideoKey.UP to KeyEvent.KEYCODE_DPAD_UP, VideoKey.DOWN to KeyEvent.KEYCODE_DPAD_DOWN,
        )
        private val EDITS = setOf(VideoKey.DELETE, VideoKey.FORWARD_DELETE, VideoKey.LEFT, VideoKey.RIGHT)
        /** Enough for the longest emoji. */
        private const val NEAR = 32
        private val _running = MutableStateFlow<PhoneControl?>(null)
        /** Null until someone turns it on. */
        val running: StateFlow<PhoneControl?> = _running.asStateFlow()

        fun openSettings(context: Context) = context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }
}
