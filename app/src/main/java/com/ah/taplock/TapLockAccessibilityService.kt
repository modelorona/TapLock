package com.ah.taplock

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.annotation.SuppressLint
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.BitmapFactory
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.widget.ImageView
import androidx.annotation.StringRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlin.math.abs

@SuppressLint("AccessibilityPolicy")
class TapLockAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "TapLock"
        private const val SYSTEM_UI_PACKAGE = "com.android.systemui"
        private const val FLOATING_BUTTON_ATTACH_TIMEOUT_MS = 2_000L
        @Suppress("StaticFieldLeak") // Intentional: cleared in onUnbind/onDestroy
        var instance by mutableStateOf<TapLockAccessibilityService?>(null)
            private set

        fun requestLock(context: Context) {
            val service = instance
            if (service == null) {
                TapLockFeedback.showAccessibilityRequired(context)
            } else {
                service.lockScreen()
            }
        }
    }

    private var statusBarOverlay: View? = null
    private var leftEdgeOverlay: View? = null
    private var rightEdgeOverlay: View? = null
    private var topLeftCornerOverlay: View? = null
    private var topRightCornerOverlay: View? = null
    private var bottomLeftCornerOverlay: View? = null
    private var bottomRightCornerOverlay: View? = null
    private var floatingLockButton: View? = null
    private var floatingButtonAttachedOnce = false
    private var floatingButtonAddedAtUptimeMs = 0L
    private var floatingButtonPreviewSizeDp: Int? = null
    private var floatingButtonPreviewOpacityPercent: Int? = null
    private val doubleTapDetector = DoubleTapDetector()
    private val leftEdgeDoubleTapDetector = DoubleTapDetector()
    private val rightEdgeDoubleTapDetector = DoubleTapDetector()
    private val topLeftCornerDoubleTapDetector = DoubleTapDetector()
    private val topRightCornerDoubleTapDetector = DoubleTapDetector()
    private val bottomLeftCornerDoubleTapDetector = DoubleTapDetector()
    private val bottomRightCornerDoubleTapDetector = DoubleTapDetector()
    private var prefListener: SharedPreferences.OnSharedPreferenceChangeListener? = null
    private var statusBarGestureInProgress = false
    private var forwardingLockScreenSwipe = false
    private var isOnLockScreen = false
    private var currentForegroundPackage: String? = null
    private val overlayStateHandler = Handler(Looper.getMainLooper())
    private val refreshOverlayState = Runnable {
        updateOverlayForLockScreen()
        updateOverlayTouchability()
        if (floatingLockButton?.isAttachedToWindow == true) {
            updateFloatingLockButtonLayout()
        } else {
            updateFloatingLockButton()
        }
    }

    private data class StatusBarOverlayFrame(
        val widthPx: Int,
        val heightPx: Int,
        val xPx: Int,
        val yPx: Int
    )

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        currentForegroundPackage = TapLockAppRules.getForegroundPackage(this)
        serviceInfo?.let { info ->
            // SystemUI's scene containers are not always marked important for speech.
            info.flags = info.flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS or
                AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            info.eventTypes = info.eventTypes or
                AccessibilityEvent.TYPE_WINDOWS_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED or
                AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            serviceInfo = info
        }
        updateOverlay()
        updateFloatingLockButton()
        registerPrefListener()
    }

    override fun onUnbind(intent: Intent?): Boolean {
        if (instance === this) instance = null
        overlayStateHandler.removeCallbacks(refreshOverlayState)
        removeStatusBarOverlay()
        removeEdgeOverlays()
        removeCornerOverlays()
        removeFloatingLockButton()
        unregisterPrefListener()
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        overlayStateHandler.removeCallbacks(refreshOverlayState)
        removeStatusBarOverlay()
        removeEdgeOverlays()
        removeCornerOverlays()
        removeFloatingLockButton()
        unregisterPrefListener()
        super.onDestroy()
    }

    private fun lockScreen() {
        attemptLock(this, connected = instance === this) {
            performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN)
        }
    }

    fun isForegroundAppExcludedNow(): Boolean {
        refreshForegroundPackage()
        return isCurrentAppExcluded()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED) {
            if (event.packageName?.toString() == SYSTEM_UI_PACKAGE) {
                // Scene animations produce many events, often before the new tree is
                // ready. Inspect the settled tree without traversing every frame.
                overlayStateHandler.removeCallbacks(refreshOverlayState)
                overlayStateHandler.postDelayed(refreshOverlayState, 100)
            }
            return
        }

        if (refreshForegroundPackage(event.packageName?.toString())) {
            updateOverlayTouchability()
        }

        if (
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
        ) {
            refreshOverlayState.run()
            overlayStateHandler.removeCallbacks(refreshOverlayState)
            overlayStateHandler.postDelayed(refreshOverlayState, 100)
        }
    }

    override fun onInterrupt() {}

    private fun getPrefs(): SharedPreferences {
        return getSharedPreferences(getString(R.string.shared_pref_name), MODE_PRIVATE)
    }

    private fun isZonePreferenceKey(key: String?): Boolean {
        if (key == null) return false
        return key == getString(R.string.left_edge_mode) ||
            key == getString(R.string.right_edge_mode) ||
            key == getString(R.string.top_left_corner_mode) ||
            key == getString(R.string.top_right_corner_mode) ||
            key == getString(R.string.bottom_left_corner_mode) ||
            key == getString(R.string.bottom_right_corner_mode) ||
            key == getString(R.string.edge_zone_width_dp) ||
            key == getString(R.string.corner_zone_size_dp) ||
            key == getString(R.string.edge_zone_top_offset_percent) ||
            key == getString(R.string.edge_zone_bottom_offset_percent)
    }

    private fun registerPrefListener() {
        val prefs = getPrefs()
        prefListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            when {
                key == getString(R.string.status_bar_mode) ||
                    key == getString(R.string.lock_screen_mode) -> updateOverlay()

                key == getString(R.string.status_bar_camera_area_only) -> {
                    if (statusBarOverlay != null) updateOverlayForLockScreen()
                }

                isZonePreferenceKey(key) -> updateInteractiveZoneOverlays()

                key == getString(R.string.excluded_apps) -> updateOverlayTouchability()

                key == getString(R.string.floating_button_enabled) ||
                    key == getString(R.string.floating_button_size_dp) ||
                    key == getString(R.string.floating_button_opacity_percent) ->
                    updateFloatingLockButton()

                key == getString(R.string.lock_zone_percent) -> {
                    if (statusBarOverlay != null) updateOverlayForLockScreen()
                }

                key == getString(R.string.lock_zone_top_offset_percent) -> {
                    if (statusBarOverlay != null) updateOverlayForLockScreen()
                }
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(prefListener)
    }

    private fun getZoneMode(prefs: SharedPreferences, @StringRes key: Int): TapZoneMode =
        TapZoneMode.fromStored(prefs.getString(getString(key), null))

    private fun unregisterPrefListener() {
        prefListener?.let {
            getPrefs().unregisterOnSharedPreferenceChangeListener(it)
        }
        prefListener = null
    }

    private fun updateOverlay() {
        updateStatusBarOverlay()
        updateInteractiveZoneOverlays()
    }

    /** Updates the floating button after its backing icon file changes. */
    fun refreshFloatingLockButton() {
        floatingButtonPreviewSizeDp = null
        floatingButtonPreviewOpacityPercent = null
        updateFloatingLockButton()
    }

    /** Applies slider values to the visible button without persisting them. */
    fun previewFloatingLockButton(sizeDp: Int, opacityPercent: Int) {
        if (floatingLockButton == null) return
        floatingButtonPreviewSizeDp = TapLockFloatingButtonConfig.clampSizeDp(sizeDp)
        floatingButtonPreviewOpacityPercent =
            TapLockFloatingButtonConfig.clampOpacityPercent(opacityPercent)
        updateFloatingLockButtonLayout()
    }

    private fun updateFloatingLockButton() {
        val enabled = getPrefs().getBoolean(getString(R.string.floating_button_enabled), false)
        if (!enabled) {
            floatingButtonPreviewSizeDp = null
            floatingButtonPreviewOpacityPercent = null
            removeFloatingLockButton()
            return
        }

        val button = floatingLockButton
        // addView can return before attachment; avoid creating a second button during that gap.
        if (button != null && !button.isAttachedToWindow &&
            (floatingButtonAttachedOnce ||
                SystemClock.uptimeMillis() - floatingButtonAddedAtUptimeMs >=
                FLOATING_BUTTON_ATTACH_TIMEOUT_MS)
        ) {
            Log.w(TAG, "Floating button view detached; recreating")
            removeFloatingLockButton()
        }
        if (floatingLockButton == null) {
            addFloatingLockButton()
        } else if (floatingLockButton?.isAttachedToWindow == true) {
            updateFloatingLockButtonLayout()
        }
    }

    @Suppress("ClickableViewAccessibility")
    private fun addFloatingLockButton() {
        if (floatingLockButton != null) return

        val prefs = getPrefs()
        val size = dpToPx(
            TapLockFloatingButtonConfig.clampSizeDp(
                prefs.getInt(
                    getString(R.string.floating_button_size_dp),
                    TapLockFloatingButtonConfig.DEFAULT_SIZE_DP
                )
            )
        )
        val opacity = TapLockFloatingButtonConfig.clampOpacityPercent(
            prefs.getInt(
                getString(R.string.floating_button_opacity_percent),
                TapLockFloatingButtonConfig.DEFAULT_OPACITY_PERCENT
            )
        ) / 100f
        val customIconFile = java.io.File(filesDir, "custom_widget_icon.png")
        val iconPadding = (size * 0.16f).toInt()
        val button = ImageView(this).apply {
            setBackgroundResource(R.drawable.floating_button_bg)
            setPadding(iconPadding, iconPadding, iconPadding, iconPadding)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            if (customIconFile.exists()) {
                setImageBitmap(BitmapFactory.decodeFile(customIconFile.absolutePath))
            } else {
                setImageDrawable(packageManager.getApplicationIcon(packageName))
            }
            alpha = opacity
            elevation = dpToPx(4).toFloat()
        }

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        val savedX = prefs.getInt(getString(R.string.floating_button_position_x), -1)
        val savedY = prefs.getInt(getString(R.string.floating_button_position_y), -1)
        val params = WindowManager.LayoutParams(
            size,
            size,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = if (savedX >= 0) {
                savedX.coerceIn(0, (bounds.width() - size).coerceAtLeast(0))
            } else {
                0
            }
            y = if (savedY >= 0) {
                savedY.coerceIn(0, (bounds.height() - size).coerceAtLeast(0))
            } else {
                dpToPx(200).coerceIn(0, (bounds.height() - size).coerceAtLeast(0))
            }
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var isDragging = false
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop

        button.setOnTouchListener { view, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    isDragging = false
                    true
                }

                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - initialTouchX
                    val dy = event.rawY - initialTouchY
                    if (!isDragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        isDragging = true
                    }
                    if (isDragging) {
                        val currentBounds = wm.currentWindowMetrics.bounds
                        params.x = (initialX + dx.toInt()).coerceIn(
                            0,
                            (currentBounds.width() - params.width).coerceAtLeast(0)
                        )
                        params.y = (initialY + dy.toInt()).coerceIn(
                            0,
                            (currentBounds.height() - params.height).coerceAtLeast(0)
                        )
                        wm.updateViewLayout(button, params)
                    }
                    true
                }

                MotionEvent.ACTION_UP -> {
                    if (isDragging) {
                        val currentBounds = wm.currentWindowMetrics.bounds
                        params.x = if (params.x + (params.width / 2) < currentBounds.width() / 2) {
                            0
                        } else {
                            (currentBounds.width() - params.width).coerceAtLeast(0)
                        }
                        params.y = params.y.coerceIn(
                            0,
                            (currentBounds.height() - params.height).coerceAtLeast(0)
                        )
                        wm.updateViewLayout(button, params)
                        persistFloatingButtonPosition(params.x, params.y)
                    } else {
                        if (isForegroundAppExcludedNow()) {
                            TapLockFeedback.showAppExcluded(this)
                        } else {
                            val buttonPrefs = getPrefs()
                            if (buttonPrefs.getBoolean(getString(R.string.vibrate_on_lock), true)) {
                                VibrationHelper.vibrate(this, VibrationHelper.fromPrefs(this))
                            }
                            lockScreen()
                        }
                    }
                    view.performClick()
                    true
                }

                MotionEvent.ACTION_CANCEL -> {
                    isDragging = false
                    true
                }

                else -> false
            }
        }

        button.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                if (floatingLockButton === view) floatingButtonAttachedOnce = true
            }

            override fun onViewDetachedFromWindow(view: View) = Unit
        })
        wm.addView(button, params)
        floatingLockButton = button
        floatingButtonAttachedOnce = button.isAttachedToWindow
        floatingButtonAddedAtUptimeMs = SystemClock.uptimeMillis()
    }

    private fun updateFloatingLockButtonLayout() {
        val button = floatingLockButton ?: return
        val prefs = getPrefs()
        val size = dpToPx(
            TapLockFloatingButtonConfig.clampSizeDp(
                floatingButtonPreviewSizeDp ?: prefs.getInt(
                    getString(R.string.floating_button_size_dp),
                    TapLockFloatingButtonConfig.DEFAULT_SIZE_DP
                )
            )
        )
        val opacity = TapLockFloatingButtonConfig.clampOpacityPercent(
            floatingButtonPreviewOpacityPercent ?: prefs.getInt(
                getString(R.string.floating_button_opacity_percent),
                TapLockFloatingButtonConfig.DEFAULT_OPACITY_PERCENT
            )
        ) / 100f
        button.alpha = opacity
        val iconPadding = (size * 0.16f).toInt()
        button.setPadding(iconPadding, iconPadding, iconPadding, iconPadding)
        val params = button.layoutParams as WindowManager.LayoutParams
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val bounds = wm.currentWindowMetrics.bounds
        val x = params.x.coerceIn(0, (bounds.width() - size).coerceAtLeast(0))
        val y = params.y.coerceIn(0, (bounds.height() - size).coerceAtLeast(0))
        if (params.width != size || params.height != size || params.x != x || params.y != y) {
            params.width = size
            params.height = size
            params.x = x
            params.y = y
            wm.updateViewLayout(button, params)
            persistFloatingButtonPosition(x, y)
        }
        val iconFile = java.io.File(filesDir, "custom_widget_icon.png")
        if (iconFile.exists()) {
            (button as ImageView).setImageBitmap(BitmapFactory.decodeFile(iconFile.absolutePath))
        } else {
            (button as ImageView).setImageDrawable(packageManager.getApplicationIcon(packageName))
        }
    }

    private fun removeFloatingLockButton() {
        val button = floatingLockButton ?: return
        floatingLockButton = null
        floatingButtonAttachedOnce = false
        try {
            (getSystemService(WINDOW_SERVICE) as WindowManager).removeViewImmediate(button)
        } catch (_: IllegalArgumentException) {
            // The system may already have removed the accessibility window.
        }
    }

    private fun persistFloatingButtonPosition(x: Int, y: Int) {
        getPrefs().edit {
            putInt(getString(R.string.floating_button_position_x), x)
            putInt(getString(R.string.floating_button_position_y), y)
        }
    }

    private fun dpToPx(valueDp: Int): Int =
        (valueDp * resources.displayMetrics.density).toInt()

    private fun updateStatusBarOverlay() {
        val prefs = getPrefs()
        val statusBarMode = getZoneMode(prefs, R.string.status_bar_mode)
        val lockScreenMode = getZoneMode(prefs, R.string.lock_screen_mode)
        val needsOverlay = statusBarMode != TapZoneMode.OFF || lockScreenMode != TapZoneMode.OFF
        Log.d(TAG, "updateOverlay: statusBar=$statusBarMode, lockScreen=$lockScreenMode")

        if (needsOverlay && statusBarOverlay == null) {
            addStatusBarOverlay()
        } else if (!needsOverlay && statusBarOverlay != null) {
            removeStatusBarOverlay()
        }

        // Update size if overlay exists
        if (statusBarOverlay != null) {
            updateOverlayForLockScreen()
        }
    }

    private fun addStatusBarOverlay() {
        if (statusBarOverlay != null) {
            Log.d(TAG, "addStatusBarOverlay: already exists, skipping")
            return
        }

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager

        var downTimeMs = 0L
        var downX = 0f
        var downY = 0f
        var swiped = false
        var startedOnLockScreen = false
        val swipePath = Path()
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop

        val overlay = View(this).apply {
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        statusBarGestureInProgress = true
                        downTimeMs = System.currentTimeMillis()
                        downX = event.rawX
                        downY = event.rawY
                        swiped = false
                        startedOnLockScreen = isOnLockScreen
                        swipePath.reset()
                        swipePath.moveTo(downX, downY)
                    }
                    MotionEvent.ACTION_MOVE -> {
                        swipePath.lineTo(event.rawX, event.rawY)
                        if (!swiped) {
                            val dy = event.rawY - downY
                            if (startedOnLockScreen &&
                                (abs(dy) > touchSlop || abs(event.rawX - downX) > touchSlop)
                            ) {
                                swiped = true
                                doubleTapDetector.reset()
                            } else if (!startedOnLockScreen && dy > touchSlop) {
                                swiped = true
                                performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                            }
                        }
                    }
                    MotionEvent.ACTION_UP -> {
                        statusBarGestureInProgress = false
                        if (swiped && startedOnLockScreen) {
                            swipePath.lineTo(event.rawX, event.rawY)
                            forwardLockScreenSwipe(Path(swipePath), event.eventTime - event.downTime)
                        } else if (!swiped) {
                            if (isOnLockScreen) {
                                handleLockScreenTap(downTimeMs, downX, downY)
                            } else if (isStatusBarVisible()) {
                                handleStatusBarTap(downTimeMs)
                            } else {
                                doubleTapDetector.reset()
                            }
                        }
                        v.performClick()
                        updateStatusBarOverlayTouchability()
                    }
                    MotionEvent.ACTION_CANCEL -> {
                        statusBarGestureInProgress = false
                        doubleTapDetector.reset()
                        updateStatusBarOverlayTouchability()
                    }
                }
                true
            }
        }

        val statusBarHeight = getStatusBarHeight()

        val statusBarFrame = getUnlockedStatusBarOverlayFrame(statusBarHeight)
        val params = WindowManager.LayoutParams(
            statusBarFrame.widthPx,
            statusBarFrame.heightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = statusBarFrame.xPx
            y = statusBarFrame.yPx
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        wm.addView(overlay, params)
        statusBarOverlay = overlay
        Log.d(TAG, "addStatusBarOverlay: added, height=${statusBarHeight}px")
    }

    private fun updateInteractiveZoneOverlays() {
        updateEdgeOverlays()
        updateCornerOverlays()
    }

    private fun updateEdgeOverlays() {
        val prefs = getPrefs()
        val leftEnabled = getZoneMode(prefs, getEdgeModeKey(EdgeZoneSide.LEFT)) != TapZoneMode.OFF
        val rightEnabled = getZoneMode(prefs, getEdgeModeKey(EdgeZoneSide.RIGHT)) != TapZoneMode.OFF
        val canShowEdgeZones = shouldShowInteractiveZones()

        if (leftEnabled && canShowEdgeZones) {
            if (leftEdgeOverlay == null) addEdgeOverlay(EdgeZoneSide.LEFT)
            updateEdgeOverlayLayout(EdgeZoneSide.LEFT)
        } else {
            removeEdgeOverlay(EdgeZoneSide.LEFT)
        }

        if (rightEnabled && canShowEdgeZones) {
            if (rightEdgeOverlay == null) addEdgeOverlay(EdgeZoneSide.RIGHT)
            updateEdgeOverlayLayout(EdgeZoneSide.RIGHT)
        } else {
            removeEdgeOverlay(EdgeZoneSide.RIGHT)
        }

        updateEdgeOverlayTouchability()
    }

    private fun updateCornerOverlays() {
        val prefs = getPrefs()
        val canShowCornerZones = shouldShowInteractiveZones()

        CornerZonePosition.entries.forEach { position ->
            updateCornerOverlay(
                position = position,
                enabled = getZoneMode(prefs, getCornerModeKey(position)) != TapZoneMode.OFF,
                canShow = canShowCornerZones
            )
        }

        updateCornerOverlayTouchability()
    }

    private fun updateCornerOverlay(
        position: CornerZonePosition,
        enabled: Boolean,
        canShow: Boolean
    ) {
        if (enabled && canShow) {
            if (getCornerOverlay(position) == null) addCornerOverlay(position)
            updateCornerOverlayLayout(position)
        } else {
            removeCornerOverlay(position)
        }
    }

    private fun addEdgeOverlay(side: EdgeZoneSide) {
        if (getEdgeOverlay(side) != null) {
            return
        }

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        val detector = getEdgeDetector(side)

        var downTimeMs = 0L
        var downX = 0f
        var downY = 0f
        var gestureHandled = false

        val overlay = View(this).apply {
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downTimeMs = System.currentTimeMillis()
                        downX = event.rawX
                        downY = event.rawY
                        gestureHandled = false
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (!gestureHandled) {
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            if (shouldTriggerBackSwipe(side, dx, dy, touchSlop)) {
                                gestureHandled = true
                                detector.reset()
                                performGlobalAction(GLOBAL_ACTION_BACK)
                            } else if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                                gestureHandled = true
                                detector.reset()
                            }
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!gestureHandled) {
                            handleEdgeTap(side, downTimeMs)
                        }
                        v.performClick()
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        detector.reset()
                    }
                }
                true
            }
        }

        val frame = createEdgeFrame(side)
        val params = WindowManager.LayoutParams(
            frame.widthPx,
            frame.heightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            createOverlayBaseFlags(),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = frame.x
            y = frame.y
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        wm.addView(overlay, params)
        setEdgeOverlay(side, overlay)
        Log.d(TAG, "edgeOverlay: added side=$side, frame=$frame")
    }

    private fun addCornerOverlay(position: CornerZonePosition) {
        if (getCornerOverlay(position) != null) {
            return
        }

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        val detector = getCornerDetector(position)

        var downTimeMs = 0L
        var downX = 0f
        var downY = 0f
        var gestureHandled = false

        val overlay = View(this).apply {
            setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        downTimeMs = System.currentTimeMillis()
                        downX = event.rawX
                        downY = event.rawY
                        gestureHandled = false
                    }

                    MotionEvent.ACTION_MOVE -> {
                        if (!gestureHandled) {
                            val dx = event.rawX - downX
                            val dy = event.rawY - downY
                            if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                                gestureHandled = true
                                detector.reset()
                            }
                        }
                    }

                    MotionEvent.ACTION_UP -> {
                        if (!gestureHandled) {
                            handleCornerTap(position, downTimeMs)
                        }
                        v.performClick()
                    }

                    MotionEvent.ACTION_CANCEL -> {
                        detector.reset()
                    }
                }
                true
            }
        }

        val frame = createCornerFrame(position)
        val params = WindowManager.LayoutParams(
            frame.widthPx,
            frame.heightPx,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            createOverlayBaseFlags(),
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = frame.x
            y = frame.y
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
        }

        wm.addView(overlay, params)
        setCornerOverlay(position, overlay)
        Log.d(TAG, "cornerOverlay: added position=$position, frame=$frame")
    }

    private fun updateEdgeOverlayLayout(side: EdgeZoneSide) {
        val overlay = getEdgeOverlay(side) ?: return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = overlay.layoutParams as WindowManager.LayoutParams
        val frame = createEdgeFrame(side)

        if (
            params.width != frame.widthPx ||
            params.height != frame.heightPx ||
            params.x != frame.x ||
            params.y != frame.y
        ) {
            params.width = frame.widthPx
            params.height = frame.heightPx
            params.x = frame.x
            params.y = frame.y
            wm.updateViewLayout(overlay, params)
            getEdgeDetector(side).reset()
            Log.d(TAG, "edgeOverlay: updated side=$side, frame=$frame")
        }
    }

    private fun updateCornerOverlayLayout(position: CornerZonePosition) {
        val overlay = getCornerOverlay(position) ?: return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = overlay.layoutParams as WindowManager.LayoutParams
        val frame = createCornerFrame(position)

        if (
            params.width != frame.widthPx ||
            params.height != frame.heightPx ||
            params.x != frame.x ||
            params.y != frame.y
        ) {
            params.width = frame.widthPx
            params.height = frame.heightPx
            params.x = frame.x
            params.y = frame.y
            wm.updateViewLayout(overlay, params)
            getCornerDetector(position).reset()
            Log.d(TAG, "cornerOverlay: updated position=$position, frame=$frame")
        }
    }

    private fun updateEdgeOverlayTouchability() {
        val touchDisabled = isCurrentAppExcluded() || isTapLockForeground()
        updateEdgeOverlayTouchability(EdgeZoneSide.LEFT, touchDisabled)
        updateEdgeOverlayTouchability(EdgeZoneSide.RIGHT, touchDisabled)
    }

    private fun updateCornerOverlayTouchability() {
        val touchDisabled = isCurrentAppExcluded() || isTapLockForeground()
        updateCornerOverlayTouchability(CornerZonePosition.TOP_LEFT, touchDisabled)
        updateCornerOverlayTouchability(CornerZonePosition.TOP_RIGHT, touchDisabled)
        updateCornerOverlayTouchability(CornerZonePosition.BOTTOM_LEFT, touchDisabled)
        updateCornerOverlayTouchability(CornerZonePosition.BOTTOM_RIGHT, touchDisabled)
    }

    private fun updateEdgeOverlayTouchability(side: EdgeZoneSide, touchDisabled: Boolean) {
        val overlay = getEdgeOverlay(side) ?: return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = overlay.layoutParams as WindowManager.LayoutParams
        val newFlags = if (touchDisabled) {
            createOverlayBaseFlags() or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            createOverlayBaseFlags()
        }

        if (params.flags != newFlags) {
            params.flags = newFlags
            wm.updateViewLayout(overlay, params)
            if (touchDisabled) {
                getEdgeDetector(side).reset()
            }
            Log.d(TAG, "edgeOverlay: touchDisabled=$touchDisabled, side=$side")
        }
    }

    private fun updateCornerOverlayTouchability(
        position: CornerZonePosition,
        touchDisabled: Boolean
    ) {
        val overlay = getCornerOverlay(position) ?: return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = overlay.layoutParams as WindowManager.LayoutParams
        val newFlags = if (touchDisabled) {
            createOverlayBaseFlags() or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            createOverlayBaseFlags()
        }

        if (params.flags != newFlags) {
            params.flags = newFlags
            wm.updateViewLayout(overlay, params)
            if (touchDisabled) {
                getCornerDetector(position).reset()
            }
            Log.d(TAG, "cornerOverlay: touchDisabled=$touchDisabled, position=$position")
        }
    }

    private fun updateOverlayTouchability() {
        refreshForegroundPackage()
        updateStatusBarOverlayTouchability()
        updateEdgeOverlayTouchability()
        updateCornerOverlayTouchability()
    }

    private fun updateStatusBarOverlayTouchability() {
        // SystemUI can expose its shade tree before the initiating drag has ended.
        // Revoking our touch target then cancels the drag before it can open the shade.
        if (statusBarGestureInProgress) return
        val overlay = statusBarOverlay ?: return
        val prefs = getPrefs()
        val statusBarEnabled = getZoneMode(prefs, R.string.status_bar_mode) != TapZoneMode.OFF
        val lockScreenEnabled = getZoneMode(prefs, R.string.lock_screen_mode) != TapZoneMode.OFF
        val appExcluded = isCurrentAppExcluded()
        val systemUiPanelOpen = isSystemUiPanelOpen()

        // Disable touch when: in a fullscreen app (no status bar) and not on lock screen,
        // when the current app is excluded, or when only lock screen feature is enabled
        // and we're not on the lock screen. Also disable touch while the notification
        // shade or credential screen is open so SystemUI receives touches directly.
        val shouldDisableTouch = when {
            forwardingLockScreenSwipe -> true
            systemUiPanelOpen -> true
            isOnLockScreen && lockScreenEnabled -> false
            appExcluded -> true
            !isStatusBarVisible() -> true
            statusBarEnabled -> false
            else -> true // lock screen only, but not on lock screen
        }

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = overlay.layoutParams as WindowManager.LayoutParams
        val baseFlags = createOverlayBaseFlags()
        val newFlags = if (shouldDisableTouch) {
            baseFlags or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
        } else {
            baseFlags
        }
        if (params.flags != newFlags) {
            params.flags = newFlags
            wm.updateViewLayout(overlay, params)
            if (shouldDisableTouch) doubleTapDetector.reset()
            Log.d(
                TAG,
                "overlay: touchDisabled=$shouldDisableTouch, " +
                    "lockScreen=$isOnLockScreen, systemUiPanel=$systemUiPanelOpen"
            )
        }
    }

    private fun updateOverlayForLockScreen() {
        val km = getSystemService(KEYGUARD_SERVICE) as KeyguardManager
        val locked = km.isKeyguardLocked
        val wasOnLockScreen = isOnLockScreen
        isOnLockScreen = locked

        val overlay = statusBarOverlay
        if (overlay == null) {
            if (locked != wasOnLockScreen) {
                updateOverlayTouchability()
            }
            updateInteractiveZoneOverlays()
            return
        }

        val prefs = getPrefs()
        val lockScreenEnabled = getZoneMode(prefs, R.string.lock_screen_mode) != TapZoneMode.OFF
        val statusBarEnabled = getZoneMode(prefs, R.string.status_bar_mode) != TapZoneMode.OFF

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val params = overlay.layoutParams as WindowManager.LayoutParams
        val newFrame = if (locked && lockScreenEnabled) {
            val frame = getLockScreenOverlayFrame()
            StatusBarOverlayFrame(
                widthPx = WindowManager.LayoutParams.MATCH_PARENT,
                heightPx = frame.heightPx,
                xPx = 0,
                yPx = frame.yPx
            )
        } else if (statusBarEnabled) {
            getUnlockedStatusBarOverlayFrame()
        } else {
            // Only lock screen feature enabled, not on lock screen — keep minimal
            StatusBarOverlayFrame(
                widthPx = WindowManager.LayoutParams.MATCH_PARENT,
                heightPx = getStatusBarHeight(),
                xPx = 0,
                yPx = 0
            )
        }

        if (
            params.width != newFrame.widthPx ||
            params.height != newFrame.heightPx ||
            params.x != newFrame.xPx ||
            params.y != newFrame.yPx
        ) {
            params.width = newFrame.widthPx
            params.height = newFrame.heightPx
            params.x = newFrame.xPx
            params.y = newFrame.yPx
            wm.updateViewLayout(overlay, params)
            doubleTapDetector.reset()
            Log.d(
                TAG,
                "overlay: lockScreen=$locked, width=${newFrame.widthPx}px, " +
                    "height=${newFrame.heightPx}px, x=${newFrame.xPx}px, y=${newFrame.yPx}px"
            )
        }

        if (locked != wasOnLockScreen) {
            updateOverlayTouchability()
        }

        updateInteractiveZoneOverlays()
    }

    private fun getLockScreenOverlayFrame(): LockZoneFrame {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val screenHeight = wm.currentWindowMetrics.bounds.height()
        val prefs = getPrefs()
        return TapLockLockZone.buildFrame(
            screenHeightPx = screenHeight,
            zonePercent = prefs.getInt(
                getString(R.string.lock_zone_percent),
                TapLockLockZone.DEFAULT_PERCENT
            ),
            topOffsetPercent = prefs.getInt(
                getString(R.string.lock_zone_top_offset_percent),
                TapLockLockZone.DEFAULT_TOP_OFFSET_PERCENT
            )
        )
    }

    private fun getUnlockedStatusBarOverlayFrame(
        statusBarHeight: Int = getStatusBarHeight()
    ): StatusBarOverlayFrame {
        val prefs = getPrefs()
        val cameraAreaOnly = prefs.getBoolean(
            getString(R.string.status_bar_camera_area_only),
            false
        )
        if (!cameraAreaOnly) {
            return StatusBarOverlayFrame(
                widthPx = WindowManager.LayoutParams.MATCH_PARENT,
                heightPx = statusBarHeight,
                xPx = 0,
                yPx = 0
            )
        }

        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val metrics = wm.currentWindowMetrics
        // Query the cutout from the physical Display via DisplayManager rather than
        // WindowMetrics.windowInsets: an AccessibilityService has no attached window, so
        // window-scoped insets can report no cutout even on devices with a real notch/
        // punch-hole. Context.getDisplay() itself throws from a non-visual context like a
        // bare Service, so look the Display up by ID through DisplayManager instead.
        val displayManager = getSystemService(DisplayManager::class.java)
        val cutoutBounds = displayManager?.getDisplay(Display.DEFAULT_DISPLAY)?.cutout
            ?.boundingRects
            .orEmpty()
            .map { rect ->
                StatusBarCutoutBounds(
                    leftPx = rect.left,
                    topPx = rect.top,
                    rightPx = rect.right,
                    bottomPx = rect.bottom
                )
            }
        val frame = TapLockStatusBarZone.buildCameraAreaFrame(
            screenWidthPx = metrics.bounds.width(),
            statusBarHeightPx = statusBarHeight,
            cutoutBounds = cutoutBounds,
            density = resources.displayMetrics.density
        )

        return StatusBarOverlayFrame(
            widthPx = frame.widthPx,
            heightPx = statusBarHeight,
            xPx = frame.xPx,
            yPx = 0
        )
    }

    private fun handleLockScreenTap(tapTimeMs: Long, x: Float, y: Float) {
        val clickedNode = findClickableNodeAt(x.toInt(), y.toInt())
        if (clickedNode != null) {
            Log.d(TAG, "lock screen tap: forwarding click to interactive element")
            clickedNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            doubleTapDetector.reset()
            return
        }
        // Empty space — count toward double-tap
        handleStatusBarTap(tapTimeMs)
    }

    private fun findClickableNodeAt(x: Int, y: Int): AccessibilityNodeInfo? {
        val nodeRect = Rect()
        for (window in windows) {
            // Skip our own overlay
            if (window.type == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue
            val windowRect = Rect()
            window.getBoundsInScreen(windowRect)
            if (!windowRect.contains(x, y)) continue

            val root = window.root ?: continue
            val result = findDeepestClickableNode(root, x, y, nodeRect)
            if (result != null) {
                return result
            }
        }
        return null
    }

    private fun findDeepestClickableNode(
        node: AccessibilityNodeInfo,
        x: Int,
        y: Int,
        rect: Rect
    ): AccessibilityNodeInfo? {
        node.getBoundsInScreen(rect)
        if (!rect.contains(x, y)) return null

        // Check children first (deeper = more specific)
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val result = findDeepestClickableNode(child, x, y, rect)
            if (result != null) {
                return result
            }
        }

        // This node contains the point — is it clickable?
        // Structural nodes are included for SystemUI scene detection, but were
        // previously hidden from this click search. Do not turn them into controls.
        if (node.isClickable && node.isImportantForAccessibility) {
            return node
        }
        return null
    }

    private fun isStatusBarVisible(): Boolean {
        val allWindows = windows
        if (allWindows.isEmpty()) return true
        val rect = Rect()
        return allWindows.any { window ->
            window.type == AccessibilityWindowInfo.TYPE_SYSTEM &&
                rect.also { window.getBoundsInScreen(it) }.let {
                    it.top == 0 && it.height() > 0
                }
        }
    }

    private fun isSystemUiPanelOpen(): Boolean {
        val locked = isDeviceLocked()
        var hasLockScreenContent = false
        for (window in windows) {
            if (window.type != AccessibilityWindowInfo.TYPE_SYSTEM) continue
            val root = window.root ?: continue
            if (root.packageName?.toString() != SYSTEM_UI_PACKAGE) continue

            // SystemUI hosts keyguard, credentials and the shade in the same window.
            // The empty lockscreen scene can remain behind the PIN keypad, so require
            // visible lockscreen controls, not just the scene's container.
            val visibleIds = mutableSetOf<String>()
            collectVisibleSystemUiIds(root, visibleIds)
            hasLockScreenContent = hasLockScreenContent || TapLockSystemUi.hasLockScreenContent(visibleIds)
            if (TapLockSystemUi.isPanelOpen(
                    keyguardLocked = locked,
                    className = root.className?.toString().orEmpty(),
                    title = window.title?.toString().orEmpty(),
                    visibleIds = visibleIds
                )
            ) return true
        }
        // Accessibility trees can be temporarily unavailable during scene changes.
        // Do not intercept credential entry while waiting for a confirmed lockscreen.
        return locked && !hasLockScreenContent
    }

    private fun collectVisibleSystemUiIds(node: AccessibilityNodeInfo, ids: MutableSet<String>) {
        if (node.isVisibleToUser) node.viewIdResourceName?.let(ids::add)
        for (i in 0 until node.childCount) {
            node.getChild(i)?.let { collectVisibleSystemUiIds(it, ids) }
        }
    }

    private fun forwardLockScreenSwipe(path: Path, durationMs: Long) {
        val overlay = statusBarOverlay ?: return
        forwardingLockScreenSwipe = true
        updateStatusBarOverlayTouchability()
        // Let WindowManager remove our touch target before replaying this user gesture.
        overlay.postDelayed({
            fun restoreTouchability() {
                if (statusBarOverlay !== overlay) return
                forwardingLockScreenSwipe = false
                updateOverlayForLockScreen()
                updateStatusBarOverlayTouchability()
            }
            if (statusBarOverlay !== overlay || !isDeviceLocked()) {
                restoreTouchability()
                return@postDelayed
            }
            val gesture = GestureDescription.Builder()
                .addStroke(GestureDescription.StrokeDescription(path, 0, durationMs.coerceIn(1, 1000)))
                .build()
            val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription) = restoreTouchability()
                override fun onCancelled(gestureDescription: GestureDescription) = restoreTouchability()
            }, null)
            if (!dispatched) restoreTouchability()
        }, 50)
    }

    private fun removeStatusBarOverlay() {
        statusBarGestureInProgress = false
        forwardingLockScreenSwipe = false
        statusBarOverlay?.let {
            val wm = getSystemService(WINDOW_SERVICE) as WindowManager
            wm.removeView(it)
        }
        statusBarOverlay = null
        doubleTapDetector.reset()
    }

    private fun removeEdgeOverlays() {
        removeEdgeOverlay(EdgeZoneSide.LEFT)
        removeEdgeOverlay(EdgeZoneSide.RIGHT)
    }

    private fun removeCornerOverlays() {
        removeCornerOverlay(CornerZonePosition.TOP_LEFT)
        removeCornerOverlay(CornerZonePosition.TOP_RIGHT)
        removeCornerOverlay(CornerZonePosition.BOTTOM_LEFT)
        removeCornerOverlay(CornerZonePosition.BOTTOM_RIGHT)
    }

    private fun removeEdgeOverlay(side: EdgeZoneSide) {
        val overlay = getEdgeOverlay(side) ?: return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        wm.removeView(overlay)
        setEdgeOverlay(side, null)
        getEdgeDetector(side).reset()
    }

    private fun removeCornerOverlay(position: CornerZonePosition) {
        val overlay = getCornerOverlay(position) ?: return
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        wm.removeView(overlay)
        setCornerOverlay(position, null)
        getCornerDetector(position).reset()
    }

    private fun handleStatusBarTap(tapTimeMs: Long) {
        refreshForegroundPackage()
        if (isCurrentAppExcluded()) {
            doubleTapDetector.reset()
            Log.d(TAG, "touch: ignoring tap because current app is excluded")
            return
        }

        val modeKey = if (isOnLockScreen) R.string.lock_screen_mode else R.string.status_bar_mode
        val source = if (isOnLockScreen) "lockScreen" else "statusBar"
        val mode = getZoneMode(getPrefs(), modeKey)
        maybeTriggerLock(doubleTapDetector, tapTimeMs, source, mode)
    }

    private fun handleEdgeTap(side: EdgeZoneSide, tapTimeMs: Long) {
        refreshForegroundPackage()
        val detector = getEdgeDetector(side)
        if (isCurrentAppExcluded() || isTapLockForeground()) {
            detector.reset()
            Log.d(TAG, "edgeOverlay: ignoring tap because edge interaction is suppressed, side=$side")
            return
        }

        val mode = getZoneMode(getPrefs(), getEdgeModeKey(side))
        maybeTriggerLock(detector, tapTimeMs, "edge:$side", mode)
    }

    private fun handleCornerTap(position: CornerZonePosition, tapTimeMs: Long) {
        refreshForegroundPackage()
        val detector = getCornerDetector(position)
        if (isCurrentAppExcluded() || isTapLockForeground()) {
            detector.reset()
            Log.d(
                TAG,
                "cornerOverlay: ignoring tap because corner interaction is suppressed, position=$position"
            )
            return
        }

        val mode = getZoneMode(getPrefs(), getCornerModeKey(position))
        maybeTriggerLock(detector, tapTimeMs, "corner:$position", mode)
    }

    private fun getEdgeModeKey(side: EdgeZoneSide): Int = when (side) {
        EdgeZoneSide.LEFT -> R.string.left_edge_mode
        EdgeZoneSide.RIGHT -> R.string.right_edge_mode
    }

    private fun getCornerModeKey(position: CornerZonePosition): Int = when (position) {
        CornerZonePosition.TOP_LEFT -> R.string.top_left_corner_mode
        CornerZonePosition.TOP_RIGHT -> R.string.top_right_corner_mode
        CornerZonePosition.BOTTOM_LEFT -> R.string.bottom_left_corner_mode
        CornerZonePosition.BOTTOM_RIGHT -> R.string.bottom_right_corner_mode
    }

    private fun maybeTriggerLock(
        detector: DoubleTapDetector,
        tapTimeMs: Long,
        source: String,
        mode: TapZoneMode
    ) {
        val prefs = getPrefs()
        if (mode == TapZoneMode.SINGLE_TAP) {
            Log.d(TAG, "$source: SINGLE TAP, locking")
            performConfiguredLock(prefs)
            return
        }

        val timeout = prefs.getInt(getString(R.string.double_tap_timeout), 300)
        Log.d(TAG, "$source: tap registered, timeout=${timeout}ms")

        if (detector.onTap(timeout, tapTimeMs)) {
            Log.d(TAG, "$source: DOUBLE TAP detected, locking")
            performConfiguredLock(prefs)
        }
    }

    private fun performConfiguredLock(prefs: SharedPreferences) {
        val vibrateOnLock = prefs.getBoolean(getString(R.string.vibrate_on_lock), true)
        val lockDelay = prefs.getInt(getString(R.string.lock_delay_ms), 0).toLong()
        if (vibrateOnLock) {
            VibrationHelper.vibrate(this, VibrationHelper.fromPrefs(this))
            Handler(Looper.getMainLooper()).postDelayed({ lockScreen() }, 100 + lockDelay)
        } else if (lockDelay > 0) {
            Handler(Looper.getMainLooper()).postDelayed({ lockScreen() }, lockDelay)
        } else {
            lockScreen()
        }
    }

    private fun getStatusBarHeight(): Int {
        val wm = getSystemService(WINDOW_SERVICE) as WindowManager
        val insets = wm.currentWindowMetrics.windowInsets
            .getInsets(WindowInsets.Type.statusBars())
        if (insets.top > 0) {
            Log.d(TAG, "getStatusBarHeight: ${insets.top}px (from WindowInsets)")
            return insets.top
        }
        val fallback = (24 * resources.displayMetrics.density).toInt()
        Log.w(TAG, "getStatusBarHeight: insets.top was 0, using fallback ${fallback}px")
        return fallback
    }

    private fun createOverlayBaseFlags(): Int =
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN

    private fun createEdgeFrame(side: EdgeZoneSide): EdgeZoneFrame {
        val prefs = getPrefs()
        val widthDp = prefs.getInt(
            getString(R.string.edge_zone_width_dp),
            TapLockEdgeZones.DEFAULT_WIDTH_DP
        )
        val legacyCoveragePercent = prefs.getInt(
            getString(R.string.edge_zone_coverage_percent),
            TapLockEdgeZones.DEFAULT_COVERAGE_PERCENT
        )
        val (fallbackTopOffsetPercent, fallbackBottomOffsetPercent) =
            TapLockEdgeZones.deriveOffsetsFromCoverage(legacyCoveragePercent)
        val topOffsetPercent = prefs.getInt(
            getString(R.string.edge_zone_top_offset_percent),
            fallbackTopOffsetPercent
        )
        val bottomOffsetPercent = prefs.getInt(
            getString(R.string.edge_zone_bottom_offset_percent),
            fallbackBottomOffsetPercent
        )
        val bounds = (getSystemService(WINDOW_SERVICE) as WindowManager).currentWindowMetrics.bounds
        return TapLockEdgeZones.buildFrame(
            screenWidthPx = bounds.width(),
            screenHeightPx = bounds.height(),
            widthDp = widthDp,
            density = resources.displayMetrics.density,
            topOffsetPercent = topOffsetPercent,
            bottomOffsetPercent = bottomOffsetPercent,
            side = side
        )
    }

    private fun createCornerFrame(position: CornerZonePosition): EdgeZoneFrame {
        val prefs = getPrefs()
        val sizeDp = prefs.getInt(
            getString(R.string.corner_zone_size_dp),
            TapLockEdgeZones.DEFAULT_CORNER_SIZE_DP
        )
        val bounds = (getSystemService(WINDOW_SERVICE) as WindowManager).currentWindowMetrics.bounds
        return TapLockEdgeZones.buildCornerFrame(
            screenWidthPx = bounds.width(),
            screenHeightPx = bounds.height(),
            sizeDp = sizeDp,
            density = resources.displayMetrics.density,
            position = position
        )
    }

    private fun shouldShowInteractiveZones(): Boolean {
        return !isDeviceLocked()
    }

    private fun isDeviceLocked(): Boolean =
        (getSystemService(KEYGUARD_SERVICE) as KeyguardManager).isKeyguardLocked

    private fun getEdgeOverlay(side: EdgeZoneSide): View? = when (side) {
        EdgeZoneSide.LEFT -> leftEdgeOverlay
        EdgeZoneSide.RIGHT -> rightEdgeOverlay
    }

    private fun getCornerOverlay(position: CornerZonePosition): View? = when (position) {
        CornerZonePosition.TOP_LEFT -> topLeftCornerOverlay
        CornerZonePosition.TOP_RIGHT -> topRightCornerOverlay
        CornerZonePosition.BOTTOM_LEFT -> bottomLeftCornerOverlay
        CornerZonePosition.BOTTOM_RIGHT -> bottomRightCornerOverlay
    }

    private fun setEdgeOverlay(side: EdgeZoneSide, overlay: View?) {
        when (side) {
            EdgeZoneSide.LEFT -> leftEdgeOverlay = overlay
            EdgeZoneSide.RIGHT -> rightEdgeOverlay = overlay
        }
    }

    private fun setCornerOverlay(position: CornerZonePosition, overlay: View?) {
        when (position) {
            CornerZonePosition.TOP_LEFT -> topLeftCornerOverlay = overlay
            CornerZonePosition.TOP_RIGHT -> topRightCornerOverlay = overlay
            CornerZonePosition.BOTTOM_LEFT -> bottomLeftCornerOverlay = overlay
            CornerZonePosition.BOTTOM_RIGHT -> bottomRightCornerOverlay = overlay
        }
    }

    private fun getEdgeDetector(side: EdgeZoneSide): DoubleTapDetector = when (side) {
        EdgeZoneSide.LEFT -> leftEdgeDoubleTapDetector
        EdgeZoneSide.RIGHT -> rightEdgeDoubleTapDetector
    }

    private fun getCornerDetector(position: CornerZonePosition): DoubleTapDetector = when (position) {
        CornerZonePosition.TOP_LEFT -> topLeftCornerDoubleTapDetector
        CornerZonePosition.TOP_RIGHT -> topRightCornerDoubleTapDetector
        CornerZonePosition.BOTTOM_LEFT -> bottomLeftCornerDoubleTapDetector
        CornerZonePosition.BOTTOM_RIGHT -> bottomRightCornerDoubleTapDetector
    }

    private fun shouldTriggerBackSwipe(
        side: EdgeZoneSide,
        dx: Float,
        dy: Float,
        touchSlop: Int
    ): Boolean {
        val isHorizontalSwipe = abs(dx) > abs(dy)
        if (!isHorizontalSwipe) return false

        return when (side) {
            EdgeZoneSide.LEFT -> dx > touchSlop
            EdgeZoneSide.RIGHT -> dx < -touchSlop
        }
    }

    private fun isTapLockForeground(): Boolean {
        if (rootInActiveWindow?.packageName?.toString() == packageName) {
            return true
        }

        return windows
            .asSequence()
            .filter { window ->
                window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    (window.isActive || window.isFocused)
            }
            .mapNotNull { window -> window.root?.packageName?.toString() }
            .any { foregroundPackage -> foregroundPackage == packageName }
    }

    private fun isCurrentAppExcluded(): Boolean =
        !isOnLockScreen && TapLockAppRules.isPackageExcluded(this, currentForegroundPackage)

    private fun refreshForegroundPackage(eventPackage: String? = null): Boolean {
        val previousPackage = currentForegroundPackage
        val resolvedPackage = resolveForegroundPackage(eventPackage)

        if (resolvedPackage != null) {
            TapLockAppRules.updateForegroundPackage(this, resolvedPackage)
        }

        currentForegroundPackage = TapLockAppRules.getForegroundPackage(this)
        return currentForegroundPackage != previousPackage
    }

    private fun resolveForegroundPackage(eventPackage: String? = null): String? {
        val activeRootPackage = TapLockAppRules.sanitizeTrackedPackage(
            this,
            rootInActiveWindow?.packageName?.toString()
        )
        if (activeRootPackage != null) return activeRootPackage

        val windowPackage = windows
            .asSequence()
            .filter { window ->
                window.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    (window.isActive || window.isFocused)
            }
            .mapNotNull { window -> window.root?.packageName?.toString() }
            .firstNotNullOfOrNull { packageName -> TapLockAppRules.sanitizeTrackedPackage(this, packageName) }
        if (windowPackage != null) return windowPackage

        return TapLockAppRules.sanitizeTrackedPackage(this, eventPackage)
            ?: currentForegroundPackage
    }
}

internal fun attemptLock(context: Context, connected: Boolean, performLock: () -> Boolean) {
    if (!connected) {
        TapLockFeedback.showAccessibilityRequired(context)
        return
    }
    if (!performLock()) {
        TapLockFeedback.showLockFailed(context)
        return
    }
    val prefs = context.getSharedPreferences(context.getString(R.string.shared_pref_name), Context.MODE_PRIVATE)
    val key = context.getString(R.string.lock_count)
    prefs.edit { putInt(key, prefs.getInt(key, 0) + 1) }
}
