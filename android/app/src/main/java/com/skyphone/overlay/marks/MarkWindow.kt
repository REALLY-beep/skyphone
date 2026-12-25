package com.skyphone.overlay.marks

import android.content.Context
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.input.InputManager
import android.os.Build
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import com.skyphone.overlay.capture.Geometry
import com.skyphone.overlay.ui.SessionOverlay
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.function.Consumer

/** One window for annotations and optional phone session controls. Main thread only. */
internal class MarkWindow private constructor(private val app: Context, stop: (() -> Unit)?) : AutoCloseable {
    companion object {
        const val REPLY_TRANSPARENCY = BoardMetrics.REPLY_TRANSPARENCY
        const val MAX_TRANSPARENCY = BoardMetrics.MAX_TRANSPARENCY
        private var active: WeakReference<MarkWindow>? = null
        val current: MarkWindow? get() = active?.get()
        fun open(context: Context, stop: (() -> Unit)? = null): MarkWindow? {
            if (current != null || !Settings.canDrawOverlays(context)) return null
            return runCatching { MarkWindow(context.applicationContext, stop) }.getOrNull()?.also { active = WeakReference(it) }
        }
    }
    private val prefs = app.getSharedPreferences("skyphone_prefs", Context.MODE_PRIVATE)
    private val display = app.getSystemService(DisplayManager::class.java).getDisplay(Display.DEFAULT_DISPLAY)
    private val ctx = app.createDisplayContext(display).createWindowContext(LayoutParams.TYPE_APPLICATION_OVERLAY, null)
    private val wm = ctx.getSystemService(WindowManager::class.java)
    // Per-region touchable surfaces require API 33. Before that the full-screen board stays pass-through
    // and the controls get their own wrap-content touchable window so the rest of the screen works.
    private val legacyControls = stop != null && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
    val controls = stop?.let { SessionOverlay(ctx, it, ::activateControls, legacyControls, ::moveLegacyControls) }
    val annotationsEnabled get() = prefs.getBoolean("marks_text", true) || prefs.getBoolean("marks_shapes", true)
    private val board = Board(ctx)
    private val stream = MarkStream()
    private val windows = mutableListOf<View>()
    private lateinit var params: LayoutParams
    private var controlsActivated = false
    private var lastControlsX = Int.MIN_VALUE
    private var lastControlsY = Int.MIN_VALUE

    init {
        if (controls != null) {
            board.captions = Consumer(controls::setCaption)
            if (!legacyControls) controls.addView(board, 0)
            redraw()
        }
        val maxObscuringOpacity = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ctx.getSystemService(InputManager::class.java).maximumObscuringOpacityForTouch
        } else {
            // Android 11 does not restrict touches through pass-through overlays by alpha.
            1f
        }
        if (legacyControls && controls != null) {
            val boardParams = fullscreenParams().apply {
                alpha = BoardMetrics.windowAlpha(false, false, maxObscuringOpacity)
                title = "Skyphone Marks"
            }
            wm.addView(board, boardParams)
            windows += board
            params = LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT,
                LayoutParams.TYPE_APPLICATION_OVERLAY,
                LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT).apply {
                setFitInsetsTypes(0)
                layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                gravity = Gravity.TOP or Gravity.LEFT
                alpha = 1f
                title = "Skyphone"
            }
            wm.addView(controls, params)
            windows += controls
            controlsActivated = true
        } else {
            val target: View = controls ?: board
            val windowParams = fullscreenParams().apply {
                // Android 12+ blocks touches passing through FLAG_NOT_TOUCHABLE overlays whose window
                // alpha exceeds maximumObscuringOpacityForTouch. Pure annotation windows stay pass-through
                // and keep that cap; the session window starts transparent + NOT_TOUCHABLE, then becomes
                // fully opaque once its touchable region is restricted to the control panel.
                alpha = BoardMetrics.windowAlpha(controls != null, false, maxObscuringOpacity)
                title = if (controls == null) "Skyphone Marks" else "Skyphone"
            }
            params = windowParams
            wm.addView(target, windowParams)
            windows += target
        }
    }

    private fun fullscreenParams(): LayoutParams =
        LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT,
            LayoutParams.TYPE_APPLICATION_OVERLAY,
            LayoutParams.FLAG_NOT_FOCUSABLE or LayoutParams.FLAG_NOT_TOUCHABLE or
            LayoutParams.FLAG_LAYOUT_IN_SCREEN or LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT).apply {
            setFitInsetsTypes(0)
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            gravity = Gravity.TOP or Gravity.START
        }

    private fun activateControls() {
        val controls = controls ?: return
        if (legacyControls || controlsActivated || !controls.isAttachedToWindow) return
        params.flags = params.flags and LayoutParams.FLAG_NOT_TOUCHABLE.inv()
        params.alpha = BoardMetrics.windowAlpha(true, true, 1f)
        runCatching { wm.updateViewLayout(controls, params) }.onSuccess { controlsActivated = true }
    }

    private fun moveLegacyControls(left: Int, top: Int) {
        val controls = controls ?: return
        if (!legacyControls || (left == lastControlsX && top == lastControlsY)) return
        params.x = left
        params.y = top
        if (runCatching { wm.updateViewLayout(controls, params); true }.getOrDefault(false)) {
            lastControlsX = left
            lastControlsY = top
        }
    }

    val attached get() = windows.isNotEmpty() && windows.all { it.isAttachedToWindow }
    fun redraw() {
        val alpha = BoardMetrics.labelAlpha(1f, prefs.getInt(REPLY_TRANSPARENCY, 0))
        controls?.setCaptionStyle(prefs.getInt("marks_size", 16), alpha)
        board.invalidate()
    }
    fun size() = "${board.width} ${board.height}"
    fun accept(msg: JSONObject): Boolean {
        if (current !== this || !attached) return false
        val kind = msg.optJSONObject("cmd")?.optString("type").orEmpty()
        if (kind.isNotBlank() && !MarkProtocol.supports(kind)) return false
        if (kind.isNotBlank() && !kind.endsWith(".clear")) {
            val setting = if (kind == "computer.label") "marks_text" else "marks_shapes"
            if (!prefs.getBoolean(setting, true)) return true
        }
        return runCatching { board.accept(msg); true }.getOrDefault(false)
    }
    private fun local(packet: JSONObject): Boolean {
        val geo = Geometry.current(app)
        return accept(packet.put("w", geo.videoW).put("h", geo.videoH))
    }
    fun preview(item: JSONObject) { stream.preview(item)?.let { local(it) } }
    fun ready(id: String, command: JSONObject) = stream.ready(id, command)?.let(::local) == true
    fun clear() {
        stream.reset()
        board.clearMarks()
    }
    override fun close() {
        if (current !== this) return
        active = null
        clear()
        for (view in windows.asReversed()) {
            if (view.parent != null) runCatching { wm.removeViewImmediate(view) }
        }
        windows.clear()
    }
}
