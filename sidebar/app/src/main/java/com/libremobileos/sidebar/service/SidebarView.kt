package com.libremobileos.sidebar.service

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.view.SurfaceControl
import android.graphics.Rect
import android.graphics.RectF
import com.android.wm.shell.shared.animation.Interpolators
import com.android.wm.shell.shared.draganddrop.DragAndDropConstants.EXTRA_DISALLOW_HIT_REGION
import com.android.wm.shell.shared.draganddrop.DragAndDropConstants.EXTRA_SIDEBAR_APP_DRAG
import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.os.Handler
import android.os.Looper
import android.os.PersistableBundle
import android.os.UserHandle
import android.view.DragEvent
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowInsets
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import android.widget.FrameLayout
import android.widget.Toast
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.AbstractComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.android.internal.graphics.ColorUtils
import com.android.internal.graphics.drawable.BackgroundBlurDrawable
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.app.SidebarAppLauncher
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.ui.theme.SidebarTheme
import com.libremobileos.sidebar.utils.Logger
import com.libremobileos.sidebar.utils.canLaunchInFloatingWindow
import java.util.function.Consumer
import kotlin.math.roundToInt

/** An app, shortcut or task being dragged is not content to put into another app. */
internal fun isAppDrag(description: ClipDescription?): Boolean =
    description != null && (description.hasMimeType(ClipDescription.MIMETYPE_APPLICATION_ACTIVITY) ||
        description.hasMimeType(ClipDescription.MIMETYPE_APPLICATION_SHORTCUT) ||
        description.hasMimeType(ClipDescription.MIMETYPE_APPLICATION_TASK))

/** Times how long a drag rests on one target. */
internal class DragHover<T : Any>(
    private val schedule: (Runnable) -> Unit,
    private val unschedule: (Runnable) -> Unit,
    private val onDwell: (T) -> Unit,
) {
    private var target: T? = null
    private val dwell = Runnable { target?.let(onDwell) }

    /** Only a change of target starts the wait again. */
    fun moveTo(next: T?) {
        if (next == target) return
        cancel()
        target = next ?: return
        schedule(dwell)
    }

    fun cancel() {
        unschedule(dwell)
        target = null
    }

    fun isOn(item: T) = target == item
}

/** Columns of the panel without and with the clipboard sheet, and the width left for the sheet. */
internal data class PanelFit(val columns: Int, val sheetColumns: Int, val sheetWidth: Int)

/** Gives up columns, never below one, before the panel or its sheet passes [available]. */
internal fun fitPanel(
    columns: Int,
    available: Int,
    sheetWidth: Int,
    minSheetWidth: Int,
    columnsWidth: (Int) -> Int,
): PanelFit {
    fun fitting(space: Int) = (columns downTo 1).firstOrNull { columnsWidth(it) <= space } ?: 1
    val sheetColumns = fitting(available - minSheetWidth)
    return PanelFit(fitting(available), sheetColumns,
        (available - columnsWidth(sheetColumns)).coerceIn(0, sheetWidth))
}

/**
 * @author KindBrave
 * @since 2023/9/26
 */
class SidebarView(
    private val context: Context,
    private val viewModel: ServiceViewModel,
    private val callback: Callback
) : SavedStateRegistryOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle get() = lifecycleRegistry

    private val savedStateRegistryController = SavedStateRegistryController.create(this)
    override val savedStateRegistry get() = savedStateRegistryController.savedStateRegistry

    private val composeView: View
    private val windowView: FrameLayout
    private var sidebarPositionX = 0
    private var sidebarPositionY = 0
    private var isShowing = false
    private var isRemoved = false
    private var appDragInProgress = false
    private var removeAfterAppDrag = false
    private var appDragBounds = Rect()
    private val clipboardExpanded = mutableStateOf(false)
    // The window widens once when the sheet opens and narrows after it has folded away
    private var clipboardWindowExpanded = false
    private var collapsedWindowWidth = 0
    private var expandedWindowWidth = 0
    private val panelFit = mutableStateOf(PanelFit(1, 1, 0))
    private var baseWindowX = 0
    // Width between side navigation bars, where the window manager places this window
    private var frameWidth = 0
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val layoutParams = LayoutParams()
    private val logger = Logger(TAG)
    private val handler = Handler(Looper.getMainLooper())
    // Icon bounds of the listed apps, in the panel's coordinates.
    private val appBounds = mutableMapOf<AppInfo, Rect>()
    private val dragHover = DragHover<AppInfo>(
        schedule = { handler.postDelayed(it, HOVER_OPEN_DELAY_MS) },
        unschedule = { handler.removeCallbacks(it) },
        onDwell = { openHoveredApp(it) },
    )
    private var hiddenForHover = false

    private val sharedPrefs by lazy {
        context.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
    }

    private val cornerRadius: Float
        get() = sharedPrefs.getFloat(
            SidebarService.SIDEBAR_CORNER_RADIUS, SidebarService.DEFAULT_CORNER_RADIUS,
        ) * context.resources.displayMetrics.density

    companion object {
        private const val OFFSET_X = 90
        private const val HOVER_OPEN_DELAY_MS = 500L
        // Match the system volume controls' backdrop blur.
        private const val DRAWER_BLUR_DP = 34
        private const val SHADOW_RADIUS_DP = 8
        private const val SHADOW_ALPHA = 61
        private const val SHADOW_PADDING_DP = 12
        private const val TAG = "SidebarView"
    }

    init {
        savedStateRegistryController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        composeView = object : AbstractComposeView(context) {
            private val tintLayer = GradientDrawable()
            private var blurLayer: BackgroundBlurDrawable? = null
            private val blurListener = Consumer<Boolean> { updatePanelTint(it) }

            private val backCallback = OnBackInvokedCallback {
                logger.d("onBackInvoked")
                onBack()
            }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                val blur = viewRootImpl?.createBackgroundBlurDrawable()
                blurLayer = blur
                background = if (blur == null) tintLayer else LayerDrawable(arrayOf(blur, tintLayer))
                updatePanelShape()
                updatePanelTint(windowManager.isCrossWindowBlurEnabled)
                windowManager.addCrossWindowBlurEnabledListener(context.mainExecutor, blurListener)

                isFocusable = true
                isFocusableInTouchMode = true
                requestFocus()
                val dispatcher = findOnBackInvokedDispatcher()
                if (dispatcher == null) {
                    logger.e("no OnBackInvokedDispatcher after attach")
                    return
                }
                dispatcher.registerOnBackInvokedCallback(
                    OnBackInvokedDispatcher.PRIORITY_OVERLAY,
                    backCallback
                )
            }

            override fun onDetachedFromWindow() {
                windowManager.removeCrossWindowBlurEnabledListener(blurListener)
                blurLayer?.setVisible(false, false)
                blurLayer = null
                findOnBackInvokedDispatcher()?.unregisterOnBackInvokedCallback(backCallback)
                super.onDetachedFromWindow()
            }

            override fun onConfigurationChanged(newConfig: Configuration) {
                super.onConfigurationChanged(newConfig)
                dragHover.cancel()
                updatePanelShape()
                updatePanelTint(windowManager.isCrossWindowBlurEnabled)
            }

            private fun updatePanelShape() {
                val radius = cornerRadius
                tintLayer.cornerRadius = radius
                blurLayer?.apply {
                    setCornerRadius(radius)
                    setBlurRadius((DRAWER_BLUR_DP * resources.displayMetrics.density).roundToInt())
                }
                invalidateOutline()
                // The parent draws the shadow around this outline.
                (parent as? View)?.invalidate()
            }

            private fun updatePanelTint(blurEnabled: Boolean) {
                val useBlur = blurLayer != null && blurEnabled && ActivityManager.isHighEndGfx()
                blurLayer?.setVisible(useBlur, false)
                val color = if (useBlur) {
                    val panel = ColorUtils.compositeColors(
                        context.getColor(com.android.internal.R.color.shade_panel_fg),
                        context.getColor(com.android.internal.R.color.shade_panel_bg),
                    )
                    ColorUtils.compositeColors(
                        context.getColor(com.android.internal.R.color.customColorSurfaceEffect0),
                        panel,
                    )
                } else {
                    context.getColor(com.android.internal.R.color.shade_panel_fallback)
                }
                val opacity = sharedPrefs.getFloat(
                    SidebarService.SIDEBAR_BACKGROUND_TRANSPARENCY, SidebarService.DEFAULT_DRAWER_OPACITY,
                ).coerceIn(0f, 1f)
                tintLayer.setColor(
                    ColorUtils.setAlphaComponent(color, (Color.alpha(color) * opacity).roundToInt())
                )
            }

            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK) {
                    if (event.action == KeyEvent.ACTION_UP) {
                        logger.d("KEYCODE_BACK")
                        onBack()
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }

            @Composable
            override fun Content() {
                SidebarTheme {
                    SidebarComposeView(
                        viewModel = viewModel,
                        launchApp = { launchAppInFloatingWindow(it) },
                        dragApp = { app, size, bounds -> startAppDrag(app, size, bounds) },
                        setAppBounds = { app, bounds -> setAppBounds(app, bounds) },
                        closeSidebar = { removeView() },
                        clipboardExpanded = clipboardExpanded.value,
                        setClipboardExpanded = { setClipboardExpanded(it) },
                        onClipboardCollapsed = { onClipboardCollapsed() },
                        panelOnRight = sidebarPositionX > 0,
                        fit = panelFit.value,
                        modifier = Modifier.fillMaxHeight(),
                    )
                }
            }
        }.apply {
            // The root is focusable to receive back and outside touches. Without this, the default
            // focus highlight paints a translucent rectangle over the whole window when it has focus
            defaultFocusHighlightEnabled = false
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        }
        val showShadow = sharedPrefs.getBoolean(SidebarService.SIDEBAR_SHOW_SHADOW, true)
        val density = context.resources.displayMetrics.density
        val shadowPadding = if (showShadow) (SHADOW_PADDING_DP * density).roundToInt() else 0
        composeView.apply {
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, cornerRadius)
                }
            }
            clipToOutline = true
        }
        // An elevation shadow assumes an opaque panel and shows through the translucent one, so draw
        // it outside the outline only.
        val shadowColor = Color.argb(SHADOW_ALPHA, 0, 0, 0)
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = shadowColor
            setShadowLayer(SHADOW_RADIUS_DP * density, 0f, 0f, shadowColor)
        }
        val panelPath = Path()
        windowView = object : FrameLayout(context) {
            private val screenOffReceiver = object : BroadcastReceiver() {
                override fun onReceive(receiverContext: Context, intent: Intent) = dragHover.cancel()
            }

            override fun onAttachedToWindow() {
                super.onAttachedToWindow()
                context.registerReceiver(screenOffReceiver, IntentFilter(Intent.ACTION_SCREEN_OFF))
            }

            override fun onDetachedFromWindow() {
                context.unregisterReceiver(screenOffReceiver)
                super.onDetachedFromWindow()
            }

            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                invalidate()
            }

            override fun drawChild(canvas: Canvas, child: View, drawingTime: Long): Boolean {
                if (showShadow) {
                    panelPath.rewind()
                    panelPath.addRoundRect(
                        child.left.toFloat(), child.top.toFloat(),
                        child.right.toFloat(), child.bottom.toFloat(),
                        cornerRadius, cornerRadius, Path.Direction.CW,
                    )
                    canvas.save()
                    canvas.clipOutPath(panelPath)
                    canvas.drawPath(panelPath, shadowPaint)
                    canvas.restore()
                }
                return super.drawChild(canvas, child, drawingTime)
            }

            override fun dispatchDragEvent(event: DragEvent): Boolean {
                val handled = super.dispatchDragEvent(event)
                if (event.action != DragEvent.ACTION_DRAG_ENDED) return handled
                dragHover.cancel()
                if (hiddenForHover) {
                    removeView()
                } else if (appDragInProgress) {
                    setPanelOnlyDragTarget(false)
                    val surface = event.dragSurface
                    if (!event.result && surface != null && surface.isValid) {
                        animateReturnedDrag(event, surface)
                    } else {
                        appDragInProgress = false
                        removeView()
                    }
                }
                return handled
            }
        }.apply {
            setViewTreeLifecycleOwner(this@SidebarView)
            setViewTreeSavedStateRegistryOwner(this@SidebarView)
            // Leave room for the rounded panel's shadow inside the overlay surface.
            clipChildren = false
            clipToPadding = false
            setPadding(shadowPadding, shadowPadding, shadowPadding, shadowPadding)
            addView(
                composeView,
                FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.MATCH_PARENT),
            )
        }
    }

    private fun onBack() {
        if (clipboardExpanded.value) setClipboardExpanded(false) else removeView()
    }

    private fun setClipboardExpanded(expanded: Boolean) {
        if (isRemoved || clipboardExpanded.value == expanded) return
        if (expanded && !clipboardWindowExpanded && windowView.isAttachedToWindow) {
            clipboardWindowExpanded = true
            applyWindowWidth()
            updateWindowLayout()
        }
        clipboardExpanded.value = expanded
    }

    private fun onClipboardCollapsed() {
        if (clipboardExpanded.value || !clipboardWindowExpanded || isRemoved) return
        clipboardWindowExpanded = false
        applyWindowWidth()
        updateWindowLayout()
    }

    /**
     * The collapsed window is centered, offset by x and kept on screen. The widened one is anchored
     * at that window's outer edge, with the panel on that side, so the icon column stays put and the
     * sheet grows inward.
     */
    private fun applyWindowWidth() {
        composeView.layoutParams = (composeView.layoutParams as FrameLayout.LayoutParams).apply {
            gravity = if (sidebarPositionX > 0) Gravity.RIGHT else Gravity.LEFT
        }
        if (!clipboardWindowExpanded) {
            layoutParams.gravity = Gravity.NO_GRAVITY
            layoutParams.width = LayoutParams.WRAP_CONTENT
            layoutParams.x = baseWindowX
            return
        }
        val collapsed = collapsedWindowWidth
        val left = ((frameWidth - collapsed) / 2 + baseWindowX)
            .coerceIn(0, maxOf(0, frameWidth - collapsed))
        layoutParams.width = expandedWindowWidth
        if (sidebarPositionX > 0) {
            layoutParams.gravity = Gravity.RIGHT or Gravity.CENTER_VERTICAL
            layoutParams.x = frameWidth - (left + collapsed)
        } else {
            layoutParams.gravity = Gravity.LEFT or Gravity.CENTER_VERTICAL
            layoutParams.x = left
        }
    }

    private fun updateWindowLayout() {
        runCatching { windowManager.updateViewLayout(windowView, layoutParams) }
            .onFailure { logger.e("failed to update the window width", it) }
    }

    private fun launchAppInFloatingWindow(appInfo: AppInfo) {
        SidebarAppLauncher.open(context, appInfo, composeView.display?.displayId ?: context.displayId,
            isAbandoned = { isRemoved }) { handled -> if (handled) removeView() }
    }

    private fun setAppBounds(app: AppInfo, bounds: Rect?) {
        if (bounds == null) appBounds.remove(app) else appBounds[app] = bounds
    }

    private fun appAt(x: Float, y: Float): AppInfo? =
        appBounds.entries.firstOrNull { it.value.contains(x.toInt(), y.toInt()) }?.key

    /** Hides the panel but keeps its window, which the running drag may have started from. */
    private fun openHoveredApp(app: AppInfo) {
        SidebarAppLauncher.openForDrag(context, app, composeView.display?.displayId ?: context.displayId,
            isAbandoned = { isRemoved || !dragHover.isOn(app) }) { handled ->
            if (handled) {
                dragHover.cancel()
                hiddenForHover = true
                hideForAppDrag()
            }
        }
    }

    private fun startAppDrag(appInfo: AppInfo, iconSize: Int, sourceBounds: Rect) {
        if (appDragInProgress || isRemoved) return
        val componentName = ComponentName(appInfo.packageName, appInfo.activityName)
        if (!context.canLaunchInFloatingWindow(componentName, appInfo.userId)) {
            Toast.makeText(context, R.string.floating_window_unavailable, Toast.LENGTH_SHORT).show()
            return
        }
        val user = UserHandle.of(appInfo.userId)
        val launchIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_LAUNCHER)
            component = componentName
            flags = Intent.FLAG_ACTIVITY_NEW_TASK
        }
        val pendingIntent = PendingIntent.getActivityAsUser(
            context, 0, launchIntent, PendingIntent.FLAG_IMMUTABLE, null, user
        )
        val description = ClipDescription(
            appInfo.label, arrayOf(ClipDescription.MIMETYPE_APPLICATION_ACTIVITY)
        ).apply {
            extras = PersistableBundle().apply { putBoolean(EXTRA_SIDEBAR_APP_DRAG, true) }
        }
        // The sidebar stays visible during the drag; dropping back onto it cancels, like the taskbar
        val location = IntArray(2).also { composeView.getLocationOnScreen(it) }
        val sidebarRegion = RectF(location[0].toFloat(), location[1].toFloat(),
            (location[0] + composeView.width).toFloat(), (location[1] + composeView.height).toFloat())
        val data = ClipData(description, ClipData.Item(Intent().apply {
            putExtra(ClipDescription.EXTRA_PENDING_INTENT, pendingIntent)
            putExtra(Intent.EXTRA_USER, user)
            putExtra(EXTRA_DISALLOW_HIT_REGION, sidebarRegion)
        }))
        val icon = appInfo.icon.constantState?.newDrawable()?.mutate() ?: appInfo.icon
        val shadow = object : View.DragShadowBuilder() {
            override fun onProvideShadowMetrics(size: Point, touch: Point) {
                size.set(iconSize, iconSize)
                touch.set(iconSize / 2, iconSize)
            }
            override fun onDrawShadow(canvas: Canvas) {
                val oldBounds = android.graphics.Rect(icon.bounds)
                icon.setBounds(0, 0, iconSize, iconSize)
                icon.draw(canvas)
                icon.bounds = oldBounds
            }
        }
        appDragBounds.set(sourceBounds)
        appDragInProgress = true
        removeAfterAppDrag = false
        setPanelOnlyDragTarget(true)
        val started = runCatching {
            composeView.startDragAndDrop(data, shadow, this, View.DRAG_FLAG_GLOBAL or
                View.DRAG_FLAG_OPAQUE or View.DRAG_FLAG_REQUEST_SURFACE_FOR_RETURN_ANIMATION)
        }.onFailure { logger.e("startApp drag failed", it) }.getOrDefault(false)
        if (!started) {
            appDragInProgress = false
            setPanelOnlyDragTarget(false)
        }
    }

    /**
     * A touch-modal window receives drag events over the whole screen, which would keep them from
     * the Shell drop targets. While our app drag runs, only the panel itself takes them.
     */
    private fun setPanelOnlyDragTarget(panelOnly: Boolean) {
        val flags = if (panelOnly) layoutParams.flags or LayoutParams.FLAG_NOT_TOUCH_MODAL
            else layoutParams.flags and LayoutParams.FLAG_NOT_TOUCH_MODAL.inv()
        if (flags == layoutParams.flags || !windowView.isAttachedToWindow) return
        layoutParams.flags = flags
        runCatching { windowManager.updateViewLayout(windowView, layoutParams) }
            .onFailure { logger.e("failed to update drag target flags", it) }
    }

    private fun animateReturnedDrag(event: DragEvent, surface: SurfaceControl) {
        val fromX = event.x - event.offsetX
        val fromY = event.y - event.offsetY
        val transaction = SurfaceControl.Transaction()
        var finished = false
        fun finish() {
            if (finished) return
            finished = true
            try {
                if (surface.isValid) transaction.remove(surface).apply()
            } finally {
                transaction.close()
                surface.release()
                // A refused drop is a cancel: the icon returns and the sidebar stays open,
                // unless a removal was requested while the drag ran
                appDragInProgress = false
                if (removeAfterAppDrag) removeView()
            }
        }
        ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 300
            interpolator = Interpolators.FAST_OUT_SLOW_IN
            addUpdateListener {
                val t = it.animatedFraction
                if (surface.isValid) transaction
                    .setPosition(surface, fromX + (appDragBounds.left - fromX) * t,
                        fromY + (appDragBounds.top - fromY) * t)
                    .setAlpha(surface, 1f - t * t * t * t).apply()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) = finish()
                override fun onAnimationCancel(animation: Animator) = finish()
            })
            start()
        }
    }

    private fun hideForAppDrag() {
        // Keep the source window attached until it receives DRAG_ENDED.
        windowView.animate().cancel()
        windowView.alpha = 0f
        layoutParams.flags = layoutParams.flags or LayoutParams.FLAG_NOT_TOUCHABLE or
                LayoutParams.FLAG_NOT_FOCUSABLE
        windowManager.updateViewLayout(windowView, layoutParams)
    }

    @SuppressLint("ClickableViewAccessibility")
    fun showView() {
        if (isShowing || isRemoved) return

        layoutParams.apply {
            type = LayoutParams.TYPE_APPLICATION_OVERLAY
            flags = LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    LayoutParams.FLAG_HARDWARE_ACCELERATED
            // Widening for the clipboard sheet moves the frame's left edge; the window manager's
            // move animation would slide the whole panel in again from the old position
            privateFlags = LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY or
                    LayoutParams.PRIVATE_FLAG_NO_MOVE_ANIMATION
            format = PixelFormat.RGBA_8888
            windowAnimations = android.R.style.Animation_Dialog
            layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_NEVER
        }

        updateSidebarPosition()
        isShowing = true

        windowView.translationX = sidebarPositionX * 1.0f * 200
        val dismissOnTap = View.OnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_UP) {
                removeView()
                true
            } else {
                event.action == MotionEvent.ACTION_DOWN
            }
        }
        composeView.setOnTouchListener(dismissOnTap)
        windowView.setOnTouchListener(dismissOnTap)
        composeView.setOnDragListener { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    viewModel.supportsSmartClipboardContent(event.clipDescription)
                }
                DragEvent.ACTION_DROP -> {
                    dragHover.cancel()
                    if (!viewModel.supportsSmartClipboardContent(event.clipDescription)) {
                        return@setOnDragListener false
                    }
                    if (!viewModel.importClipboardDrop(event)) return@setOnDragListener false
                    true
                }
                DragEvent.ACTION_DRAG_LOCATION -> {
                    if (!hiddenForHover && !isAppDrag(event.clipDescription)) {
                        dragHover.moveTo(appAt(event.x, event.y))
                    }
                    true
                }
                DragEvent.ACTION_DRAG_EXITED,
                DragEvent.ACTION_DRAG_ENDED -> {
                    dragHover.cancel()
                    true
                }
                DragEvent.ACTION_DRAG_ENTERED -> true
                else -> false
            }
        }

        handler.post {
            if (isRemoved) return@post
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME) // this also emits ON_START
            runCatching {
                windowManager.addView(windowView, layoutParams)
                windowView.animate().translationX(0f).setDuration(300).start()
            }.onFailure {
                logger.e("wm.addView failed, bail out", it)
                removeView()
            }
        }
    }

    fun removeView() {
        if (isRemoved) return
        dragHover.cancel()
        if (appDragInProgress) {
            removeAfterAppDrag = true
            hideForAppDrag()
            return
        }

        logger.d("removeView")
        isRemoved = true
        isShowing = false
        handler.post {
            runCatching {
                if (windowView.parent != null) windowManager.removeViewImmediate(windowView)
            }.onFailure {
                logger.e("wm.removeViewImmediate failed", it)
            }
            lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
            callback.onRemove()
        }
    }

    fun updateSidebarPosition() {
        val screenWidth = context.resources.displayMetrics.widthPixels
        val screenHeight = context.resources.displayMetrics.heightPixels
        val sidebarHeight = if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
            screenHeight / 3
        } else {
            (screenHeight * 0.8f).roundToInt()
        }

        sidebarPositionX = sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_X, 1)
        sidebarPositionY = if (context.resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT) {
            sharedPrefs.getInt(SidebarService.SIDELINE_POSITION_Y_PORTRAIT, -screenHeight / 6)
        } else {
            0
        }

        baseWindowX = sidebarPositionX * (screenWidth / 2 - OFFSET_X)
        val metrics = windowManager.currentWindowMetrics
        val navigation = metrics.windowInsets
            .getInsetsIgnoringVisibility(WindowInsets.Type.navigationBars())
        val safe = metrics.windowInsets.getInsetsIgnoringVisibility(
            WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
        frameWidth = metrics.bounds.width() - navigation.left - navigation.right
        updatePanelFit(metrics.bounds.width() - safe.left - safe.right)
        layoutParams.apply {
            height = sidebarHeight + windowView.paddingTop + windowView.paddingBottom
            y = sidebarPositionY
            if (context.resources.configuration.smallestScreenWidthDp < COMPACT_WIDTH_DP) {
                val span = fitSideline(height, y,
                    metrics.bounds.height() - navigation.top - navigation.bottom,
                    maxOf(0, safe.top - navigation.top), maxOf(0, safe.bottom - navigation.bottom))
                height = span.length
                y = span.y
            }
        }
        applyWindowWidth()

        logger.d("updateSidebarPosition: posX=$sidebarPositionX posY=$sidebarPositionY" +
                " lp.x=${layoutParams.x} lp.y=${layoutParams.y} height=${layoutParams.height}")

        if (isShowing) {
            handler.post {
                runCatching {
                    windowManager.updateViewLayout(windowView, layoutParams)
                }.onFailure { e ->
                    logger.e("failed to updateViewLayout: ${e.message}")
                }
            }
        }
    }

    private fun updatePanelFit(safeWidth: Int) {
        val density = context.resources.displayMetrics.density
        val iconSize = sharedPrefs.getInt(
            SidebarService.SIDEBAR_ICON_SIZE, SidebarService.DEFAULT_ICON_SIZE)
        val iconPadding = sharedPrefs.getInt(
            SidebarService.SIDEBAR_ICON_PADDING, SidebarService.DEFAULT_ICON_PADDING)
        val spacing = sharedPrefs.getInt(SidebarService.SIDEBAR_COLUMN_SPACING, 4)
        val columnsWidth = { columns: Int ->
            (iconColumnsWidth(columns, iconSize, iconPadding, spacing) * density).roundToInt()
        }
        val shadow = windowView.paddingLeft + windowView.paddingRight
        val fit = fitPanel(
            columns = sharedPrefs.getInt(SidebarService.SIDEBAR_COLUMNS, 1),
            available = safeWidth - shadow,
            sheetWidth = (CLIPBOARD_SHEET_WIDTH.value * density).roundToInt(),
            minSheetWidth = (MIN_CLIPBOARD_SHEET_WIDTH.value * density).roundToInt(),
            columnsWidth = columnsWidth,
        )
        panelFit.value = fit
        collapsedWindowWidth = shadow + columnsWidth(fit.columns)
        expandedWindowWidth = shadow + columnsWidth(fit.sheetColumns) + fit.sheetWidth
    }

    interface Callback {
        fun onRemove()
    }
}
