package com.gamelingo.mobile.overlay

import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.gamelingo.mobile.R
import com.gamelingo.mobile.core.region.NormalizedRegion
import com.gamelingo.mobile.core.region.RegionEditor
import com.gamelingo.mobile.core.region.RegionPreviewBus
import com.gamelingo.mobile.core.session.SessionState
import com.gamelingo.mobile.core.session.TranslationSessionBus
import com.gamelingo.mobile.data.settings.AppSettings
import com.gamelingo.mobile.data.settings.SettingsRepository
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

/**
 * Shows the translation-area selector over whatever is on screen (the game).
 * Confirm saves the rectangle for the current orientation and turns the
 * feature on; Cancel closes without saving; "use full screen" clears the
 * saved rectangle of this orientation. Nothing is translated while it is open.
 */
@AndroidEntryPoint
class RegionSelectorService : Service() {

    @Inject lateinit var settingsRepository: SettingsRepository

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var windowManager: WindowManager? = null
    private var root: FrameLayout? = null
    private var selector: RegionSelectorView? = null
    private var hint: TextView? = null
    private var settings = AppSettings()
    private var snapshotMode = false

    /**
     * Set synchronously in onStartCommand, before the show coroutine runs:
     * a second start while the first show is still awaiting settings or a
     * snapshot must not launch a second overlay. Cleared on destroy/failure.
     */
    @Volatile private var showing = false

    /** Snapshot bitmap handed over by FrameSnapshotBus; owned here, recycled on destroy. */
    private var snapshotBitmap: android.graphics.Bitmap? = null

    private suspend fun awaitSnapshot(): android.graphics.Bitmap? {
        com.gamelingo.mobile.capture.FrameSnapshotBus.wanted = true
        repeat(30) {
            com.gamelingo.mobile.capture.FrameSnapshotBus.take()?.let {
                // Ownership transferred by take(): this service recycles it.
                snapshotBitmap = it
                return it
            }
            kotlinx.coroutines.delay(100)
        }
        com.gamelingo.mobile.capture.FrameSnapshotBus.wanted = false
        return null
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CLOSE) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (!Settings.canDrawOverlays(this)) {
            Toast.makeText(this, R.string.region_need_overlay_permission, Toast.LENGTH_LONG).show()
            stopSelf()
            return START_NOT_STICKY
        }
        if (!showing) {
            showing = true
            scope.launch {
                try {
                    show()
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    // Partial cleanup: whatever was already added comes down,
                    // so a failed show never leaves half an overlay behind.
                    android.util.Log.w("RegionSelector", "show failed", error)
                    removeRoot()
                    showing = false
                    stopSelf()
                }
            }
        }
        return START_NOT_STICKY
    }

    /** The selector's display space is the same full-display size the capture frame mirrors. */
    private fun screenSize(): Pair<Int, Int> = ScreenGeometryProvider.realDisplaySize(this)

    private suspend fun show() {
        settings = settingsRepository.settings.first()
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        windowManager = wm
        val (sw, sh) = screenSize()
        // The same resolver the capture pipeline uses: what the selector shows
        // is exactly what OCR will scan (linked region, or this orientation's
        // override in independent mode).
        val appWindowMode = com.gamelingo.mobile.capture.CaptureMode.appWindowActive(this)
        // App-window mode starts from this session's pick or the default band, never the display-space region.
        val initial = if (appWindowMode) {
            com.gamelingo.mobile.core.capture.AppWindowRegionStore
                .validFor(com.gamelingo.mobile.core.capture.AppWindowCalibrationStore.contentSize)
                ?: RegionEditor.DEFAULT_START
        } else settings.resolveCustomRegion(sw, sh).region

        val density = resources.displayMetrics.density
        val view = RegionSelectorView(this).apply {
            region = initial
            showBorder = settings.showRegionBorder
        }
        selector = view
        val container = FrameLayout(this).apply {
            layoutDirection = View.LAYOUT_DIRECTION_RTL
        }
        // App-window mode: the rectangle is drawn on a snapshot of the captured
        // window and saved as fractions of that frame. Without a snapshot we do
        // not guess from the display: we ask the user to start the session.
        val appWindow = com.gamelingo.mobile.capture.CaptureMode.appWindowActive(this)
        if (appWindow) {
            val frame = awaitSnapshot()
            if (frame == null) {
                Toast.makeText(this, R.string.region_need_frame, Toast.LENGTH_LONG).show()
                showing = false
                stopSelf()
                return
            }
            val stage = FrameLayout(this)
            stage.addView(
                android.widget.ImageView(this).apply {
                    setImageBitmap(frame)
                    scaleType = android.widget.ImageView.ScaleType.FIT_XY
                },
                ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT),
            )
            stage.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            val fit = minOf(sw.toFloat() / frame.width, sh.toFloat() / frame.height)
            container.addView(
                stage,
                FrameLayout.LayoutParams((frame.width * fit).toInt(), (frame.height * fit).toInt(), Gravity.CENTER),
            )
            snapshotMode = true
        } else {
            container.addView(view, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }

        val hintView = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            gravity = Gravity.CENTER
            background = pill(Color.argb(190, 20, 16, 32), 12f * density)
            val pad = (8 * density).toInt()
            setPadding(pad * 2, pad, pad * 2, pad)
            text = getString(R.string.region_selector_hint) + "\n" + getString(
                when {
                    !settings.independentRegions -> R.string.region_hint_linked
                    sw > sh -> R.string.region_hint_landscape
                    else -> R.string.region_hint_portrait
                },
            )
        }
        hint = hintView

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            val pad = (6 * density).toInt()
            setPadding(pad, pad, pad, pad)
            addView(button(R.string.region_save, "#7C4DFF") { confirm() })
            addView(button(R.string.region_cancel, "#3A3350") { stopSelf() })
            if (!appWindowMode) addView(button(R.string.region_use_full_screen, "#3A3350") { useFullScreen() })
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            addView(bar)
            addView(hintView)
        }
        container.addView(
            column,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = (36 * density).toInt() },
        )

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT,
        ).apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        try {
            wm.addView(container, params)
            // Reference the view the moment it is added, before any further
            // step can fail, so cleanup can always reach it.
            root = container
        } catch (e: Exception) {
            showing = false
            stopSelf()
            return
        }

        if (settings.regionPreview) startPreview(view, sw, sh)
    }

    /** Live preview: publish the rectangle, draw the verdicts the capture service sends back. */
    private fun startPreview(view: RegionSelectorView, sw: Int, sh: Int) {
        fun publish(r: NormalizedRegion) =
            RegionPreviewBus.setCandidate(RegionPreviewBus.Candidate(r, settings.regionSensitivity))
        publish(view.region)
        view.onRegionChanged = { publish(it) }
        if (TranslationSessionBus.state.value != SessionState.RUNNING) {
            hint?.text = getString(R.string.region_preview_needs_session)
        }
        scope.launch {
            RegionPreviewBus.result.collect { result ->
                view.previewBoxes = result?.boxes.orEmpty()
            }
        }
    }

    private fun confirm() {
        val view = selector ?: return
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val (sw, sh) = screenSize()
        val geometry = ScreenGeometryProvider.snapshot(this, sw, sh)
        val r = view.region
        val w = view.width.toFloat()
        val h = view.height.toFloat()
        // Measured, not assumed: the overlay window is requested edge to edge
        // but its true origin and size are read after layout and the origin
        // is added exactly once below. Any gap to the display is logged.
        val winSize = ScreenGeometryProvider.currentWindowSize(this)
        logSelector(
            "selector: viewOnScreen=(${loc[0]},${loc[1]}) viewSize=${view.width}x${view.height} " +
                "display=${sw}x$sh currentWindow=${winSize?.first}x${winSize?.second} " +
                "insets=[${geometry.insetLeft},${geometry.insetTop},${geometry.insetRight},${geometry.insetBottom}] " +
                "rotation=${geometry.rotation} " +
                "coversDisplay=${loc[0] <= 1 && loc[1] <= 1 && view.width >= sw - 1 && view.height >= sh - 1}",
        )
        // Window pixels -> display fractions, the window origin added once.
        val saved = if (snapshotMode) {
            // Already fractions of the captured frame; no display mapping applies.
            r.takeIf { it.right > it.left && it.bottom > it.top }
        } else geometry.selectorToNormalized(
            r.left * w, r.top * h, r.right * w, r.bottom * h,
            loc[0].toFloat(), loc[1].toFloat(),
        )
        logSelector("selector: saved normalized=${saved?.encode()} linked=${!settings.independentRegions}")
        if (saved == null) {
            Toast.makeText(this, R.string.region_invalid, Toast.LENGTH_SHORT).show()
            return
        }
        if (snapshotMode) {
            val size = com.gamelingo.mobile.core.capture.AppWindowCalibrationStore.contentSize
            if (size == null) {
                Toast.makeText(this, R.string.region_need_frame, Toast.LENGTH_SHORT).show()
                return
            }
            com.gamelingo.mobile.core.capture.AppWindowRegionStore.entry =
                com.gamelingo.mobile.core.capture.AppWindowRegionStore.Entry(saved, size.first, size.second)
            // Saved settings are untouched: this pick lives for the session only.
            Toast.makeText(this, R.string.region_saved, Toast.LENGTH_SHORT).show()
            stopSelf()
            return
        }
        scope.launch {
            if (settings.independentRegions) {
                // Independent mode: only this orientation's rectangle changes.
                settingsRepository.setCustomRegion(landscape = geometry.isLandscape, region = saved)
            } else {
                // Default: one linked region for every orientation. The older
                // per-orientation values are left untouched.
                settingsRepository.setLinkedRegion(saved)
            }
            settingsRepository.setCustomRegionEnabled(true)
            Toast.makeText(this@RegionSelectorService, R.string.region_saved, Toast.LENGTH_SHORT).show()
            stopSelf()
        }
    }

    /** Explicit reset: turns the custom area off and forgets its rectangles. */
    private fun useFullScreen() {
        scope.launch {
            settingsRepository.setCustomRegionEnabled(false)
            settingsRepository.clearCustomRegions()
            Toast.makeText(this@RegionSelectorService, R.string.region_reset_done, Toast.LENGTH_SHORT).show()
            stopSelf()
        }
    }

    private fun logSelector(message: String) {
        android.util.Log.i("RegionSelector", message)
        com.gamelingo.mobile.core.diagnostics.GeometryDiagnostics.record(message)
    }

    private fun pill(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius
    }

    private fun button(textRes: Int, colorHex: String, onClick: () -> Unit): Button {
        val density = resources.displayMetrics.density
        return Button(this).apply {
            setText(textRes)
            setTextColor(Color.WHITE)
            textSize = 13f
            isAllCaps = false
            background = pill(Color.parseColor(colorHex), 14f * density)
            val pad = (12 * density).toInt()
            setPadding(pad, 0, pad, 0)
            minHeight = (40 * density).toInt()
            minimumHeight = (40 * density).toInt()
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = (4 * density).toInt(); marginEnd = (4 * density).toInt() }
            setOnClickListener { onClick() }
        }
    }

    /** Removes the overlay window if it was added; safe to call more than once. */
    private fun removeRoot() {
        val view = root
        root = null
        if (view != null) runCatching { windowManager?.removeView(view) }
    }

    override fun onDestroy() {
        showing = false
        // Drops only an untaken snapshot; the one this selector holds is
        // ours and is recycled below, after its view is off screen.
        com.gamelingo.mobile.capture.FrameSnapshotBus.clear()
        RegionPreviewBus.setCandidate(null)
        removeRoot()
        selector = null
        hint = null
        snapshotBitmap?.let { if (!it.isRecycled) it.recycle() }
        snapshotBitmap = null
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val ACTION_CLOSE = "com.gamelingo.mobile.action.CLOSE_REGION_SELECTOR"

        fun startIntent(context: Context): Intent = Intent(context, RegionSelectorService::class.java)
    }
}
