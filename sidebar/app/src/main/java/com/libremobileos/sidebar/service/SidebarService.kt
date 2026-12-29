package com.libremobileos.sidebar.service

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.IActivityManager
import android.app.Service
import android.app.UserSwitchObserver
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.res.Configuration
import android.database.ContentObserver
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Binder
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.ServiceManager
import android.os.UserHandle
import android.provider.Settings
import android.view.DragEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.WindowManager.LayoutParams
import android.os.Looper
import androidx.appcompat.content.res.AppCompatResources
import com.android.internal.policy.SystemBarUtils
import com.android.wm.shell.shared.sidebar.SidebarLaunchPolicy
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.utils.Logger

internal data class SidelineSpan(val length: Int, val y: Int)

/** Fits the bar between the insets; [y] is the offset of its centre from the screen's centre. */
internal fun fitSideline(
    length: Int,
    y: Int,
    screenHeight: Int,
    topInset: Int,
    bottomInset: Int,
): SidelineSpan {
    val fitted = length.coerceAtMost(screenHeight - topInset - bottomInset).coerceAtLeast(0)
    val min = topInset + fitted / 2 - screenHeight / 2
    val max = screenHeight / 2 - bottomInset - fitted / 2
    // Rounding, or insets taller than the screen, can leave the range empty.
    return SidelineSpan(fitted, if (min > max) (min + max) / 2 else y.coerceIn(min, max))
}

internal data class RevealStrip(val left: Int, val right: Int)

/**
 * The outermost [strip] px of a bar that starts at [left] on the screen, in the bar's coordinates.
 * In portrait the bar's window reaches past the screen edge.
 */
internal fun revealStrip(left: Int, width: Int, screenWidth: Int, strip: Int, onRight: Boolean): RevealStrip {
    val visibleLeft = (-left).coerceIn(0, width)
    val visibleRight = (screenWidth - left).coerceIn(visibleLeft, width)
    return if (onRight) RevealStrip(maxOf(visibleLeft, visibleRight - strip), visibleRight)
        else RevealStrip(visibleLeft, minOf(visibleRight, visibleLeft + strip))
}

class SidebarService : Service(), SharedPreferences.OnSharedPreferenceChangeListener,
    GestureListener.Callback {
    private val logger = Logger(TAG)
    private lateinit var viewModel: ServiceViewModel
    private lateinit var windowManager: WindowManager
    private lateinit var iActivityManager: IActivityManager
    private lateinit var sharedPrefs: SharedPreferences
    private var userId = 0
    private var serviceStarted = false
    private var showSideline = false
    private var isShowingSidebar = false
    private var isShowingSideline = false
    private var isSidelineAutoHidden = false
    private var sidelinePositionX = 0
    private var sidelinePositionY = 0
    private var screenWidth = 0
    private var screenHeight = 0
    private val layoutParams = LayoutParams()
    private val handler = Handler(Looper.getMainLooper())
    private val hideSidelineRunnable = Runnable { hideSidelineForInactivity() }
    private val sideLineView by lazy {
        val gestureManager = MGestureManager(this@SidebarService, GestureListener(this@SidebarService))
        View(this).apply {
            background = AppCompatResources.getDrawable(this@SidebarService, R.drawable.ic_line)
            setOnTouchListener { _, event ->
                noteSidelineInteraction()
                gestureManager.onTouchEvent(event)
                true
            }
        }
    }

    private var sidebarView: SidebarView? = null
    private var panelOpenedByDrag = false

    // Shell keeps its own edge handles clear of the sideline, and drops the area if we die.
    private val sidelineOwner = Binder()
    private var reportedSidelineBounds: Rect? = null
    private var isMovingSideline = false
    private val sidelineBoundsListener = ViewTreeObserver.OnPreDrawListener {
        // Report resting positions only, not the frames of a drag or of the slide animation.
        if (!isMovingSideline && !isShowingSidebar && sideLineView.translationX == 0f) {
            val location = IntArray(2).also { sideLineView.getLocationOnScreen(it) }
            reportSidelineBounds(Rect(location[0], location[1],
                location[0] + sideLineView.width, location[1] + sideLineView.height))
        }
        true
    }

    private val sidelineTouchArea = Rect()
    // Runs after every layout of the bar, so the exclusion follows its touch area.
    private val sidelineInsetsListener = ViewTreeObserver.OnComputeInternalInsetsListener { info ->
        val area = Rect(0, 0, sideLineView.width, sideLineView.height)
        if (isSidelineAutoHidden) {
            val location = IntArray(2).also { sideLineView.getLocationOnScreen(it) }
            val strip = revealStrip(location[0] - sideLineView.translationX.toInt(),
                sideLineView.width, screenWidth,
                (REVEAL_STRIP_DP * resources.displayMetrics.density).toInt(), sidelinePositionX > 0)
            area.left = strip.left
            area.right = strip.right
            info.setTouchableInsets(ViewTreeObserver.InternalInsetsInfo.TOUCHABLE_INSETS_REGION)
            info.touchableRegion.set(area)
        }
        if (area != sidelineTouchArea) {
            sidelineTouchArea.set(area)
            sideLineView.setSystemGestureExclusionRects(listOf(area))
        }
    }

    private val sidelineRequestReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            sendSidelineBounds()
        }
    }

    private val userSwitchObserver = object : UserSwitchObserver() {
        override fun onUserSwitchComplete(newUserId: Int) {
            logger.d("onUserSwitchComplete($newUserId)")
            // This comes in on a binder thread.
            handler.post { updateSidebarVisibility() }
        }
    }

    private var sidebarHiddenByGameSpace = false

    // Game Space owns the effective sidebar visibility setting.
    private val sidebarHiddenObserver = object : ContentObserver(handler) {
        override fun onChange(selfChange: Boolean) {
            updateGameSpaceSidebarHidden()
        }
    }

    private val isPortrait: Boolean
        get() = resources.configuration.orientation == Configuration.ORIENTATION_PORTRAIT

    private val offset: Int
        get() = if (isPortrait) OFFSET_PORTRAIT else OFFSET_LANDSCAPE

    companion object {
        private const val TAG = "SidebarService"
        const val DEFAULT_SIDELINE_WIDTH = 100
        //侧边条移动时的宽度
        private const val SIDELINE_MOVE_WIDTH = 200
        private const val DEFAULT_SIDELINE_HEIGHT = 200
        private const val OFFSET_PORTRAIT = 20
        private const val OFFSET_LANDSCAPE = 0
        private const val SIDELINE_AUTO_HIDE_DELAY_MS = 5_000L
        private const val REVEAL_STRIP_DP = 8

        const val DEFAULT_HANDLE_OPACITY = 0.8f
        const val DEFAULT_ICON_SIZE = 40
        const val DEFAULT_ICON_PADDING = 7
        const val DEFAULT_CORNER_RADIUS = 24f
        const val DEFAULT_DRAWER_OPACITY = 0.8f

        const val SLIDER_TRANSPARENCY = "slider_transparency"
        const val SLIDER_LENGTH = "slider_length"
        const val SLIDER_WIDTH = "slider_width"
        const val SIDEBAR_COLUMNS = "sidebar_columns"
        const val SIDEBAR_ICON_SIZE = "sidebar_icon_size"
        const val SIDEBAR_ICON_PADDING = "sidebar_icon_padding"
        const val SIDEBAR_COLUMN_SPACING = "sidebar_column_spacing"
        const val SIDEBAR_CORNER_RADIUS = "sidebar_corner_radius"
        const val SIDEBAR_BACKGROUND_TRANSPARENCY = "sidebar_background_transparency"
        const val SIDEBAR_SHOW_SHADOW = "sidebar_show_shadow"
        const val SIDEBAR_TAP_TO_OPEN = "sidebar_tap_to_open"
        const val SIDEBAR_SWIPE_TO_OPEN = "sidebar_swipe_to_open"
        const val SIDEBAR_AUTO_HIDE_HANDLE = "sidebar_auto_hide_handle"
        private const val GAMESPACE_SIDEBAR_HIDDEN = "gamespace_sidebar_hidden"

        //是否展示侧边条
        const val SIDELINE = "sideline"
        const val SIDELINE_POSITION_X = "sideline_position_x"
        const val SIDELINE_POSITION_Y_PORTRAIT = "sideline_position_y_portrait"
        const val SIDELINE_POSITION_Y_LANDSCAPE = "sideline_position_y_landscape"
        const val ACTION_IMPORT_TO_SMART_CLIPBOARD =
            "com.libremobileos.sidebar.action.IMPORT_TO_SMART_CLIPBOARD"
    }

    override fun onBind(intent: Intent): IBinder? {
        return null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        userId = UserHandle.myUserId()
        if (userId != 0) {
            logger.d("not starting for non-system user $userId")
            stopSelf()
            return START_STICKY // this is just to skip the rest of the code
        }

        if (serviceStarted) {
            handleAction(intent)
            return START_STICKY
        }

        logger.d("starting service for user $userId")
        viewModel = ServiceViewModel(application)
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        iActivityManager = IActivityManager.Stub.asInterface(ServiceManager.getService(Context.ACTIVITY_SERVICE))
        screenWidth = resources.displayMetrics.widthPixels
        screenHeight = resources.displayMetrics.heightPixels
        sharedPrefs = application.applicationContext.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
        sharedPrefs.registerOnSharedPreferenceChangeListener(this)
        iActivityManager.registerUserSwitchObserver(userSwitchObserver, TAG)
        registerReceiver(sidelineRequestReceiver, IntentFilter(SidebarLaunchPolicy.ACTION_REQUEST_EDGE),
            android.Manifest.permission.INTERNAL_SYSTEM_WINDOW, null, Context.RECEIVER_EXPORTED)

        configureSidelineDragListener()
        viewModel.registerClipboardCallbacks()
        serviceStarted = true

        isShowingSidebar = false
        showSideline = sharedPrefs.getBoolean(SIDELINE, false)
        logger.d("screenWidth=$screenWidth screenHeight=$screenHeight showSideline=$showSideline")
        contentResolver.registerContentObserver(
            Settings.Secure.getUriFor(GAMESPACE_SIDEBAR_HIDDEN), false, sidebarHiddenObserver,
            userId)
        sidebarHiddenByGameSpace = readGameSpaceSidebarHidden()
        handleAction(intent)
        updateSidebarVisibility()
        return START_STICKY
    }

    private fun handleAction(intent: Intent?) {
        when (intent?.action) {
            ACTION_IMPORT_TO_SMART_CLIPBOARD -> {
                viewModel.addClipDataToSmartClipboard(
                    clipData = intent.clipData,
                    enableIfNeeded = true,
                    showToast = true
                )
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        val newWidth = resources.displayMetrics.widthPixels
        val newHeight = resources.displayMetrics.heightPixels
        if (newWidth == screenWidth && newHeight == screenHeight) {
            return
        }
        screenWidth = newWidth
        screenHeight = newHeight
        logger.d("onConfigChanged: screenWidth=$screenWidth height=$screenHeight" +
                " isShowingSideline=$isShowingSideline isShowingSidebar=$isShowingSidebar")

        if (showSideline) {
            updateSidelinePosition()
        }
        if (isShowingSidebar) {
            sidebarView?.updateSidebarPosition()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (!serviceStarted) return
        handler.removeCallbacksAndMessages(null)
        contentResolver.unregisterContentObserver(sidebarHiddenObserver)
        sharedPrefs.unregisterOnSharedPreferenceChangeListener(this)
        iActivityManager.unregisterUserSwitchObserver(userSwitchObserver)
        serviceStarted = false
        unregisterReceiver(sidelineRequestReceiver)
        removeView()
        viewModel.unregisterCallbacks()
        viewModel.destroy()
    }

    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences, key: String?) {
        when (key) {
            SIDELINE -> {
                showSideline = sharedPrefs.getBoolean(SIDELINE, false)
                updateSidebarVisibility()
            }
            SLIDER_TRANSPARENCY -> {
                if (isShowingSideline) {
                    val transparency = sharedPrefs.getFloat(SLIDER_TRANSPARENCY, DEFAULT_HANDLE_OPACITY)
                    sideLineView.alpha = if (isSidelineAutoHidden) 0f else transparency
                }
            }
            SLIDER_LENGTH, SLIDER_WIDTH, SIDELINE_POSITION_X -> {
                if (isShowingSideline) {
                    layoutParams.width = getSliderWidth()
                    updateSidelinePosition()
                    updateViewLayout()
                }
            }
            SIDEBAR_COLUMNS, SIDEBAR_ICON_SIZE, SIDEBAR_ICON_PADDING, SIDEBAR_COLUMN_SPACING, SIDEBAR_CORNER_RADIUS, SIDEBAR_BACKGROUND_TRANSPARENCY, SIDEBAR_SHOW_SHADOW -> {
                logger.d("Sidebar appearance setting changed: $key")
            }
            SIDEBAR_AUTO_HIDE_HANDLE -> showSidelineForInteraction()
        }
    }

    override fun showSidebar() {
        logger.d("showSidebar")
        if (isShowingSidebar) return
        handler.removeCallbacks(hideSidelineRunnable)
        viewModel.requestClipboardSweep()
        sidebarView = createView().apply { showView() }
        isShowingSidebar = true
        animateHideSideline()
    }

    override fun onSwipeToOpen() {
        if (sharedPrefs.getBoolean(SIDEBAR_SWIPE_TO_OPEN, true)) {
            logger.d("onSwipeToOpen: showing sidebar")
            showSidebar()
        }
    }

    override fun beginMoveSideline() {
        logger.d("beginMoveSideline")
        isMovingSideline = true
        layoutParams.apply {
            width = SIDELINE_MOVE_WIDTH
        }
        updateViewLayout()
    }

    /**
     * @param xChanged x轴变化
     * @param yChanged y轴变化
     * @param positionX 触摸的x轴绝对位置。用来判断是否需要变化侧边条展示位置
     * @param positionY 触摸的y轴绝对位置
     */
    override fun moveSideline(xChanged: Int, yChanged: Int, positionX: Int, positionY: Int) {
        logger.d("moveSideline xChanged=$xChanged yChanged=$yChanged x=$positionX y=$positionY")
        sidelinePositionX = if (positionX > screenWidth / 2) 1 else -1
        layoutParams.x = sidelinePositionX * (screenWidth / 2 - offset)
        fitSidelineToScreen(layoutParams.y + yChanged)
        updateViewLayout()
    }

    override fun endMoveSideline() {
        logger.d("endMoveSideline")
        isMovingSideline = false
        layoutParams.width = getSliderWidth()
        fitSidelineToScreen(layoutParams.y)
        updateViewLayout()
        if (isPortrait) {
            setIntSp(SIDELINE_POSITION_Y_PORTRAIT, layoutParams.y)
        } else {
            setIntSp(SIDELINE_POSITION_Y_LANDSCAPE, layoutParams.y)
        }
        // A change of the side reads the height back, so it comes last.
        setIntSp(SIDELINE_POSITION_X, sidelinePositionX)
    }

    override fun onSingleTapUp() {
        if (sharedPrefs.getBoolean(SIDEBAR_TAP_TO_OPEN, false)) {
            logger.d("onSingleTapUp: showing sidebar")
            showSidebar()
        }
    }

    private fun fitSidelineToScreen(y: Int) {
        // Avoid moving sideline into statusbar or navbar region
        val sbHeight = SystemBarUtils.getStatusBarHeight(this)
        val navbarHeight = if (isPortrait) {
            resources.getDimensionPixelSize(com.android.internal.R.dimen.navigation_bar_height)
        } else 0

        val span = fitSideline(getSliderLength(), y, screenHeight, sbHeight, navbarHeight)
        logger.d("fitSidelineToScreen: y $y -> ${span.y} length=${span.length}")
        layoutParams.height = span.length
        layoutParams.y = span.y
    }

    private fun getSliderLength(): Int {
        return sharedPrefs.getInt(SLIDER_LENGTH, DEFAULT_SIDELINE_HEIGHT)
    }

    private fun getSliderWidth(): Int {
        return sharedPrefs.getInt(SLIDER_WIDTH, DEFAULT_SIDELINE_WIDTH)
    }

    private fun createView() =
        SidebarView(this@SidebarService, viewModel, object : SidebarView.Callback {
            override fun onRemove() {
                logger.d("sidebar view removed")
                sidebarView = null
                isShowingSidebar = false
                panelOpenedByDrag = false
                if (showSideline && !sidebarHiddenByGameSpace) {
                    showSidelineForInteraction()
                }
            }
        })

    /**
     * 启动侧边条
     */
    @SuppressLint("ClickableViewAccessibility")
    private fun showView() {
        if (isShowingSideline) return
        if (sidebarHiddenByGameSpace) {
            logger.d("showView: Game Space requests sidebar hidden, skipping")
            return
        }

        logger.d("showView")

        layoutParams.apply {
            type = LayoutParams.TYPE_APPLICATION_OVERLAY
            width = getSliderWidth()
            flags = LayoutParams.FLAG_NOT_FOCUSABLE or
                    LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    LayoutParams.FLAG_HARDWARE_ACCELERATED
            privateFlags = LayoutParams.SYSTEM_FLAG_SHOW_FOR_ALL_USERS or
                    LayoutParams.PRIVATE_FLAG_TRUSTED_OVERLAY or
                    LayoutParams.PRIVATE_FLAG_SYSTEM_APPLICATION_OVERLAY
            format = PixelFormat.RGBA_8888
            windowAnimations = android.R.style.Animation_Dialog
        }

        val transparency = sharedPrefs.getFloat(SLIDER_TRANSPARENCY, DEFAULT_HANDLE_OPACITY)
        sideLineView.alpha = transparency

        updateSidelinePosition()

        isShowingSideline = true
        handler.post {
            runCatching {
                windowManager.addView(sideLineView, layoutParams)
                viewModel.registerSidebarCallbacks()
                showSidelineForInteraction()
            }.onFailure { e ->
                logger.e("failed to add sideline view: ", e)
                isShowingSideline = false
            }
        }
    }

    private fun updateSidelinePosition() {
        sidelinePositionX = sharedPrefs.getInt(SIDELINE_POSITION_X, 1)
        sidelinePositionY =
            if (isPortrait)
                sharedPrefs.getInt(SIDELINE_POSITION_Y_PORTRAIT, -screenHeight / 6)
            else
                sharedPrefs.getInt(SIDELINE_POSITION_Y_LANDSCAPE, -screenHeight / 6)

        layoutParams.apply {
            x = sidelinePositionX * (screenWidth / 2 - offset)
            fitSidelineToScreen(sidelinePositionY)
            logger.d("updateSidelinePosition: ($x,$y)")

            if (isPortrait) {
                layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                flags = (flags and LayoutParams.FLAG_LAYOUT_IN_SCREEN.inv()) or
                    LayoutParams.FLAG_LAYOUT_NO_LIMITS
            } else {
                // avoid going into navbar in landscape
                layoutInDisplayCutoutMode = LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                flags = (flags and LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv()) or
                    LayoutParams.FLAG_LAYOUT_IN_SCREEN
            }
        }

        if (isShowingSideline) {
            updateViewLayout()
        }
    }

    private fun updateViewLayout() {
        handler.post {
            runCatching {
                windowManager.updateViewLayout(sideLineView, layoutParams)
            }.onFailure { e ->
                logger.e("failed to updateViewLayout: ", e)
            }
        }
    }

    private fun configureSidelineDragListener() {
        val listener = View.OnDragListener setOnDragListener@ { _, event ->
            when (event.action) {
                DragEvent.ACTION_DRAG_STARTED -> {
                    viewModel.supportsSmartClipboardContent(event.clipDescription)
                }
                DragEvent.ACTION_DROP -> {
                    if (!viewModel.supportsSmartClipboardContent(event.clipDescription)) {
                        return@setOnDragListener false
                    }
                    if (!viewModel.importClipboardDrop(event)) return@setOnDragListener false
                    if (!isShowingSidebar) {
                        showSidebar()
                    }
                    true
                }
                DragEvent.ACTION_DRAG_ENTERED -> {
                    if (!isShowingSidebar && viewModel.supportsSmartClipboardContent(event.clipDescription)) {
                        showSidebar()
                        panelOpenedByDrag = true
                    }
                    true
                }
                DragEvent.ACTION_DRAG_ENDED -> {
                    // Nothing took the drop, so the panel this drag opened has no reason to stay.
                    if (panelOpenedByDrag && !event.result) sidebarView?.removeView()
                    panelOpenedByDrag = false
                    true
                }
                DragEvent.ACTION_DRAG_LOCATION,
                DragEvent.ACTION_DRAG_EXITED -> true
                else -> false
            }
        }
        sideLineView.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
            override fun onViewAttachedToWindow(view: View) {
                view.setOnDragListener(listener)
                isMovingSideline = false
                view.viewTreeObserver.addOnPreDrawListener(sidelineBoundsListener)
                sidelineTouchArea.setEmpty()
                view.viewTreeObserver.addOnComputeInternalInsetsListener(sidelineInsetsListener)
            }

            override fun onViewDetachedFromWindow(view: View) {
                view.setOnDragListener(null)
                view.viewTreeObserver.removeOnPreDrawListener(sidelineBoundsListener)
                view.viewTreeObserver.removeOnComputeInternalInsetsListener(sidelineInsetsListener)
                reportSidelineBounds(null)
            }
        })
    }

    private fun reportSidelineBounds(bounds: Rect?) {
        if (bounds == reportedSidelineBounds) return
        reportedSidelineBounds = bounds
        sendSidelineBounds()
    }

    private fun sendSidelineBounds() {
        val extras = Bundle().apply {
            putBinder(SidebarLaunchPolicy.EXTRA_EDGE_OWNER, sidelineOwner)
            putParcelable(SidebarLaunchPolicy.EXTRA_EDGE_BOUNDS, reportedSidelineBounds)
        }
        sendBroadcastAsUser(
            Intent(SidebarLaunchPolicy.ACTION_EDGE_CHANGED)
                .setPackage("com.android.systemui")
                .putExtras(extras),
            UserHandle.SYSTEM, android.Manifest.permission.INTERNAL_SYSTEM_WINDOW)
    }

    private fun removeView() {
        logger.d("removeView")
        handler.removeCallbacks(hideSidelineRunnable)
        viewModel.unregisterSidebarCallbacks()

        if (isShowingSideline) {
            isShowingSideline = false
            handler.post {
                runCatching {
                    windowManager.removeViewImmediate(sideLineView)
                }.onFailure { e ->
                    logger.e("failed to remove sideline view: ${e.message}")
                }
            }
        }

        sidebarView?.removeView() ?: logger.d("sidebarView is null")
        isSidelineAutoHidden = false
    }

    private fun readGameSpaceSidebarHidden() =
        Settings.Secure.getIntForUser(
            contentResolver, GAMESPACE_SIDEBAR_HIDDEN, 0, userId) == 1

    private fun updateGameSpaceSidebarHidden() {
        val hidden = readGameSpaceSidebarHidden()
        if (hidden == sidebarHiddenByGameSpace) return
        logger.d("updateGameSpaceSidebarHidden: $hidden")
        sidebarHiddenByGameSpace = hidden
        updateSidebarVisibility()
    }

    private fun shouldShowSideline(): Boolean =
        serviceStarted && showSideline && !sidebarHiddenByGameSpace &&
            ActivityManager.getCurrentUser() == userId

    private fun updateSidebarVisibility() {
        val shouldShow = shouldShowSideline()
        logger.d("updateSidebarVisibility: showSideline=$showSideline shouldShow=$shouldShow")
        if (shouldShow) {
            showView()
        } else {
            removeView()
        }
    }

    private fun animateHideSideline() {
        logger.d("animateHideSideline")
        reportSidelineBounds(null)
        sideLineView.animate().cancel()
        sideLineView.animate().translationX(sidelinePositionX * 1.0f * getSliderWidth()).setDuration(300).start()
    }

    private fun noteSidelineInteraction() {
        if (!isShowingSideline || isShowingSidebar) return
        showSidelineForInteraction()
    }

    private fun showSidelineForInteraction() {
        if (!isShowingSideline || isShowingSidebar) return

        handler.removeCallbacks(hideSidelineRunnable)
        val transparency = sharedPrefs.getFloat(SLIDER_TRANSPARENCY, DEFAULT_HANDLE_OPACITY)
        sideLineView.animate().cancel()
        sideLineView.animate()
            .translationX(0f)
            .alpha(transparency)
            .setDuration(if (isSidelineAutoHidden) 150 else 300)
            .start()
        isSidelineAutoHidden = false
        // A bar that never left its place moves no frame, yet still has to report again.
        sideLineView.invalidate()
        if (sharedPrefs.getBoolean(SIDEBAR_AUTO_HIDE_HANDLE, false)) {
            handler.postDelayed(hideSidelineRunnable, SIDELINE_AUTO_HIDE_DELAY_MS)
        }
    }

    private fun hideSidelineForInactivity() {
        if (!showSideline || !isShowingSideline || isShowingSidebar ||
            !sharedPrefs.getBoolean(SIDEBAR_AUTO_HIDE_HANDLE, false)
        ) return

        logger.d("hideSidelineForInactivity")
        isSidelineAutoHidden = true
        sideLineView.animate().cancel()
        sideLineView.animate().alpha(0f).setDuration(300).start()
        sideLineView.requestLayout()
    }

    private fun setIntSp(name: String, value: Int) {
        sharedPrefs.edit().apply {
            putInt(name, value)
            apply()
        }
    }
}
