package com.libremobileos.sidebar.service

import com.android.wm.shell.shared.draganddrop.DragAndDropConstants.EXTRA_SIDEBAR_APP_DRAG
import android.app.Application
import android.app.prediction.AppPredictionContext
import android.app.prediction.AppPredictionManager
import android.app.prediction.AppPredictor
import android.app.prediction.AppTarget
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.Intent.ACTION_PROFILE_AVAILABLE
import android.content.Intent.ACTION_PROFILE_UNAVAILABLE
import android.content.IntentFilter
import android.content.SharedPreferences
import android.content.SharedPreferences.OnSharedPreferenceChangeListener
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Handler
import android.os.HandlerExecutor
import android.os.Looper
import android.os.UserHandle
import android.os.UserManager
import android.util.LruCache
import android.view.DragAndDropPermissions
import android.view.DragEvent
import android.view.View
import android.webkit.MimeTypeMap
import android.widget.Toast
import androidx.appcompat.content.res.AppCompatResources
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.libremobileos.sidebar.R
import com.libremobileos.sidebar.app.SidebarApplication
import com.libremobileos.sidebar.bean.AppInfo
import com.libremobileos.sidebar.room.DatabaseRepository
import com.libremobileos.sidebar.room.SmartClipboardEntity
import com.libremobileos.sidebar.room.SidebarAppsEntity
import com.libremobileos.sidebar.ui.sidebar.SidebarSettingsActivity
import com.libremobileos.sidebar.utils.Logger
import com.libremobileos.sidebar.utils.contains
import com.libremobileos.sidebar.utils.getBadgedIcon
import com.libremobileos.sidebar.utils.getInfo
import com.libremobileos.sidebar.utils.isResizeableActivity
import com.libremobileos.sidebar.utils.isSidebarUserAllowed
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

/**
 * @author KindBrave
 * @since 2023/8/25
 */
class ServiceViewModel(private val application: Application): AndroidViewModel(application) {
    private val logger = Logger("ServiceViewModel")

    private val repository = DatabaseRepository(application)
    private val appContext = application.applicationContext
    private val sharedPrefs = appContext.getSharedPreferences(SidebarApplication.CONFIG, Context.MODE_PRIVATE)
    private val smartClipboardDir by lazy {
        File(appContext.filesDir, SMART_CLIPBOARD_DIRECTORY).apply { mkdirs() }
    }
    private val janitor by lazy {
        SmartClipboardJanitor(appContext, repository, sharedPrefs, smartClipboardDir)
    }
    private val clipboardRepository by lazy { SmartClipboardRepository(repository, smartClipboardDir) }
    private val appsRepository by lazy { SidebarAppsRepository(repository) }

    val sidebarAppListFlow: StateFlow<List<AppInfo>>
        get() = _sidebarAppList.asStateFlow()
    private val _sidebarAppList = MutableStateFlow<List<AppInfo>>(emptyList())
    val smartClipboardItemsFlow: StateFlow<List<SmartClipboardEntity>>
        get() = _smartClipboardItems.asStateFlow()
    private val _smartClipboardItems = MutableStateFlow<List<SmartClipboardEntity>>(emptyList())
    val smartClipboardEnabledFlow: StateFlow<Boolean>
        get() = _smartClipboardEnabled.asStateFlow()
    private val _smartClipboardEnabled = MutableStateFlow(false)

    private val predictedAppList = MutableStateFlow<List<AppInfo>>(emptyList())

    private val launcherApps = application.getSystemService(Context.LAUNCHER_APPS_SERVICE)!! as LauncherApps
    private val appPredictionManager = application.getSystemService(AppPredictionManager::class.java)
    private val clipboardManager = application.getSystemService(ClipboardManager::class.java)!!
    private val userManager = application.getSystemService(UserManager::class.java)!!
    private val clipboardScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bitmapCache = LruCache<String, ImageBitmap>(20)

    private var appPredictor: AppPredictor? = null
    private val handlerExecutor = HandlerExecutor(Handler(Looper.getMainLooper()))
    private var sidebarCallbacksRegistered = false
    private var clipboardCallbacksRegistered = false
    private var prefsListenerRegistered = false
    private var userProfileRegistered = false
    private var primaryClipListenerRegistered = false
    private var ignoreNextPrimaryClipChange = false

    private var lastClipboardEventTime = 0L
    private val CLIPBOARD_DEBOUNCE_MS = 400L
    private val MAX_CLIPBOARD_FILE_SIZE = 100L * 1024 * 1024

    private var showPredictedApps = sharedPrefs.getBoolean(KEY_SHOW_PREDICTED_APPS, true)
        set(value) {
            if (field == value) return
            field = value
            if (!sidebarCallbacksRegistered) {
                if (!value) predictedAppList.value = emptyList()
                return
            }
            if (value) {
                registerAppPredictionCallback()
            } else {
                unregisterAppPredictionCallback()
                predictedAppList.value = emptyList()
            }
        }
    private var smartClipboardEnabled = sharedPrefs.getBoolean(KEY_SMART_CLIPBOARD, false)
        set(value) {
            if (field == value) return
            field = value
            _smartClipboardEnabled.value = value
            clipboardScope.launch {
                runCatching {
                    application.contentResolver.let { cr ->
                        android.provider.Settings.System.putInt(
                            cr,
                            "sidebar_smart_clipboard",
                            if (value) 1 else 0
                        )
                    }
                }
            }
            if (!clipboardCallbacksRegistered) return
            if (value) {
                registerPrimaryClipChangedListener(captureCurrent = true)
            } else {
                unregisterPrimaryClipChangedListener()
            }
        }

    val allAppActivity = AppInfo(
        "",
        AppCompatResources.getDrawable(appContext, R.drawable.ic_all)!!,
        ALL_APP_PACKAGE,
        ALL_APP_ACTIVITY,
        0
    )

    private val launcherAppsCallback = object : LauncherApps.Callback() {
        override fun onPackageRemoved(packageName: String, user: UserHandle) {
            logger.d("onPackageRemoved: $packageName")
            viewModelScope.launch(Dispatchers.IO) {
                _sidebarAppList.value.getInfo(packageName, user)?.let {
                    repository.deleteSidebarApp(it.packageName, it.activityName, it.userId)
                }
            }
        }

        override fun onPackageAdded(packageName: String, user: UserHandle) {

        }

        override fun onPackageChanged(packageName: String, user: UserHandle) {
            logger.d("onPackageChanged: $packageName")
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val appInfo = application.packageManager.getApplicationInfo(packageName, 0)
                    if (!appInfo.enabled) {
                        _sidebarAppList.value.getInfo(packageName, user)?.let {
                            repository.deleteSidebarApp(it.packageName, it.activityName, it.userId)
                        }
                    }
                } catch (e: PackageManager.NameNotFoundException) {
                    _sidebarAppList.value.getInfo(packageName, user)?.let {
                        repository.deleteSidebarApp(it.packageName, it.activityName, it.userId)
                    }
                } catch (e: Exception) {
                    logger.e("Error checking package status", e)
                }
            }
        }

        override fun onPackagesAvailable(
            packageNames: Array<out String>?,
            user: UserHandle?,
            replacing: Boolean
        ) {
            logger.d("onPackagesAvailable: ${packageNames.contentToString()}, $user")
        }

        override fun onPackagesUnavailable(
            packageNames: Array<out String>?,
            user: UserHandle?,
            replacing: Boolean
        ) {
            logger.d("onPackagesUnavailable: ${packageNames.contentToString()}, $user")
        }
    }

    private val appPredictionCallback = object : AppPredictor.Callback {
        override fun onTargetsAvailable(targets: List<AppTarget>) {
            if (!showPredictedApps) return
            logger.d("appPredictionCallback targets: ${targets.size}")
            predictedAppList.value = targets
                .take(MAX_PREDICTED_APPS)
                .mapNotNull { target ->
                    runCatching {
                        val info = application.packageManager.getApplicationInfo(target.packageName, PackageManager.GET_ACTIVITIES)
                        val launchIntent = application.packageManager.getLaunchIntentForPackage(target.packageName)
                        val component = launchIntent!!.component!!
                        val userId = target.user.identifier
                        if (!application.isResizeableActivity(component)) {
                            logger.d("appPredictionCallback: activity is not resizeable, skipped $target")
                            null
                        } else {
                            AppInfo(
                                info.loadLabel(application.packageManager).toString(),
                                application.getBadgedIcon(info, target.user),
                                info.packageName,
                                component.className,
                                userId,
                                isPinned = false
                            )
                        }
                    }.onFailure { e ->
                        logger.e("failed to add $target: ", e)
                    }.getOrNull()
                }
        }
    }

    private val userProfileReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val user: UserHandle = intent.getParcelableExtra(Intent.EXTRA_USER) ?: return
            val userId = user.identifier
            logger.d("userProfileReceiver received ${intent.action} $user")
            viewModelScope.launch(Dispatchers.IO) {
                when (intent.action) {
                    ACTION_PROFILE_AVAILABLE -> {
                        val sidebarApps = repository.getAllSidebarWithoutLiveData() ?: return@launch
                        val newApps = sidebarApps
                            .filter { it.userId == userId }
                            .mapNotNull { entity ->
                                runCatching { entity.toAppInfo() }
                                    .onFailure { e ->
                                        logger.e("failed to add entity $entity: $e" )
                                    }
                                    .getOrNull()
                            }
                        logger.d("userProfileReceiver added apps: $newApps")
                        _sidebarAppList.value = newApps + _sidebarAppList.value
                    }
                    ACTION_PROFILE_UNAVAILABLE -> {
                        _sidebarAppList.value = _sidebarAppList.value
                            .filter { it.userId != userId }
                    }
                }
            }
        }
    }

    private val primaryClipChangedListener = ClipboardManager.OnPrimaryClipChangedListener {
        if (!smartClipboardEnabled) return@OnPrimaryClipChangedListener
        val now = System.currentTimeMillis()
        if (ignoreNextPrimaryClipChange) {
            ignoreNextPrimaryClipChange = false
            lastClipboardEventTime = now
            return@OnPrimaryClipChangedListener
        }
        if (now - lastClipboardEventTime < CLIPBOARD_DEBOUNCE_MS) return@OnPrimaryClipChangedListener
        lastClipboardEventTime = now
        val primaryClip = clipboardManager.primaryClip ?: return@OnPrimaryClipChangedListener
        clipboardScope.launch {
            try {
                storePrimaryClip(primaryClip)
            } catch (e: IllegalArgumentException) {
                if (e.message == "FILE_TOO_LARGE") {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, R.string.smart_clipboard_file_too_large, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private val sharedPrefsListener = object : OnSharedPreferenceChangeListener {
        override fun onSharedPreferenceChanged(prefs: SharedPreferences, key: String?) {
            when (key) {
                KEY_SHOW_PREDICTED_APPS -> {
                    showPredictedApps = sharedPrefs.getBoolean(KEY_SHOW_PREDICTED_APPS, true)
                }
                KEY_SMART_CLIPBOARD -> {
                    val enabled = sharedPrefs.getBoolean(KEY_SMART_CLIPBOARD, false)
                    if (enabled && !clipboardCallbacksRegistered) {
                        registerClipboardCallbacks()
                    }
                    smartClipboardEnabled = enabled
                }
                KEY_CLIPBOARD_EXPIRATION_HOURS -> {
                    clipboardScope.launch {
                        runCatching {
                            janitor.sweep()
                        }
                        janitor.schedule()
                    }
                }
            }
        }
    }

    companion object {
        private const val ALL_APP_PACKAGE = "com.libremobileos.sidebar"
        private const val ALL_APP_ACTIVITY = "com.libremobileos.sidebar.ui.all_app.AllAppActivity"
        const val MAX_PREDICTED_APPS = 6
        const val PREDICTION_UI_SURFACE = "hotseat"
        const val MAX_SMART_CLIPBOARD_ITEMS = 20
        private const val SMART_CLIPBOARD_DIRECTORY = "smart_clipboard"
        private const val FILE_PROVIDER_SUFFIX = ".fileprovider"
        const val KEY_SHOW_PREDICTED_APPS = "sidebar_show_predicted_apps"
        const val KEY_SMART_CLIPBOARD = "sidebar_smart_clipboard"
        const val KEY_CLIPBOARD_EXPIRATION_HOURS = "sidebar_clipboard_expiration_hours"
    }

    init {
        _smartClipboardEnabled.value = smartClipboardEnabled
        clipboardScope.launch {
            runCatching {
                android.provider.Settings.System.putInt(
                    application.contentResolver,
                    "sidebar_smart_clipboard",
                    if (smartClipboardEnabled) 1 else 0
                )
            }
        }
        ensurePrefsListener()
        if (smartClipboardEnabled) {
            registerClipboardCallbacks()
        }
        logger.d("init")
    }

    private fun ensurePrefsListener() {
        if (prefsListenerRegistered) return
        sharedPrefs.registerOnSharedPreferenceChangeListener(sharedPrefsListener)
        prefsListenerRegistered = true
    }

    fun registerCallbacks() {
        registerSidebarCallbacks()
        registerClipboardCallbacks()
    }

    fun registerSidebarCallbacks() {
        if (sidebarCallbacksRegistered) return
        logger.d("registerSidebarCallbacks")
        initSidebarAppList()
        launcherApps.registerCallback(launcherAppsCallback)
        if (showPredictedApps) registerAppPredictionCallback()
        ensurePrefsListener()
        registerUserProfileReceiver()
        sidebarCallbacksRegistered = true
    }

    fun registerClipboardCallbacks() {
        if (clipboardCallbacksRegistered) return
        logger.d("registerClipboardCallbacks")
        ensurePrefsListener()
        initSmartClipboardHistory()
        if (smartClipboardEnabled) registerPrimaryClipChangedListener(captureCurrent = false)
        clipboardScope.launch { janitor.schedule() }
        clipboardCallbacksRegistered = true
    }

    fun unregisterCallbacks() {
        unregisterSidebarCallbacks()
        unregisterClipboardCallbacks()
    }

    fun unregisterSidebarCallbacks() {
        if (!sidebarCallbacksRegistered) return
        logger.d("unregisterSidebarCallbacks")
        runCatching { launcherApps.unregisterCallback(launcherAppsCallback) }
        if (showPredictedApps) unregisterAppPredictionCallback()
        if (userProfileRegistered) {
            runCatching { appContext.unregisterReceiver(userProfileReceiver) }
            userProfileRegistered = false
        }
        viewModelScope.coroutineContext.cancelChildren()
        sidebarCallbacksRegistered = false
    }

    fun unregisterClipboardCallbacks() {
        if (!clipboardCallbacksRegistered) return
        logger.d("unregisterClipboardCallbacks")
        unregisterPrimaryClipChangedListener()
        clipboardCallbacksRegistered = false
    }

    fun destroy() {
        logger.d("destroy")
        runCatching { viewModelScope.cancel() }
        runCatching { clipboardScope.cancel() }
        if (prefsListenerRegistered) {
            runCatching { sharedPrefs.unregisterOnSharedPreferenceChangeListener(sharedPrefsListener) }
            prefsListenerRegistered = false
        }
    }

    fun requestClipboardSweep() {
        clipboardScope.launch {
            runCatching { janitor.sweep() }
            janitor.schedule()
        }
    }

    fun openSidebarSettings() {
        appContext.startActivity(
            Intent(appContext, SidebarSettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }

    fun copySmartClipboardItem(item: SmartClipboardEntity) {
        val clipData = when (item.type) {
            SmartClipboardEntity.TYPE_TEXT -> {
                val text = item.text ?: return
                ClipData.newPlainText(text.take(32), text)
            }
            SmartClipboardEntity.TYPE_IMAGE, SmartClipboardEntity.TYPE_FILE -> {
                val uri = item.getShareableUri() ?: return
                ClipData.newUri(appContext.contentResolver, appContext.getString(R.string.smart_clipboard_label), uri)
            }
            else -> return
        }
        runCatching {
            ignoreNextPrimaryClipChange = true
            clipboardManager.setPrimaryClip(clipData)
        }.onFailure { e ->
            ignoreNextPrimaryClipChange = false
            logger.e("failed to copy smart clipboard item", e)
        }
    }

    fun addClipDataToSmartClipboard(
        clipData: ClipData?,
        enableIfNeeded: Boolean = false,
        showToast: Boolean = false,
        dragPermissions: DragAndDropPermissions? = null
    ) {
        if (clipData == null) {
            dragPermissions?.release()
            if (showToast) {
                clipboardScope.launch(Dispatchers.Main) {
                    Toast.makeText(appContext, R.string.smart_clipboard_unsupported, Toast.LENGTH_SHORT).show()
                }
            }
            return
        }
        if (enableIfNeeded && !smartClipboardEnabled) {
            sharedPrefs.edit().putBoolean(KEY_SMART_CLIPBOARD, true).apply()
            clipboardScope.launch(Dispatchers.Main) {
                Toast.makeText(appContext, R.string.smart_clipboard_enabled, Toast.LENGTH_SHORT).show()
            }
        }
        if (!smartClipboardEnabled) {
            dragPermissions?.release()
            return
        }
        val capture = clipboardScope.launch {
            try {
                val savedCount = storePrimaryClip(clipData)
                if (showToast) {
                    withContext(Dispatchers.Main) {
                        if (savedCount > 0) {
                            val msgBase = appContext.getString(R.string.smart_clipboard_saved)
                            val msg = if (savedCount > 1) "$msgBase ($savedCount)" else msgBase
                            Toast.makeText(appContext, msg, Toast.LENGTH_SHORT).show()
                        } else {
                            Toast.makeText(appContext, R.string.smart_clipboard_unsupported, Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (e: IllegalArgumentException) {
                if (e.message == "FILE_TOO_LARGE") {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(appContext, R.string.smart_clipboard_file_too_large, Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
        capture.invokeOnCompletion { dragPermissions?.let { runCatching { it.release() } } }
    }

    fun importClipboardDrop(event: DragEvent): Boolean {
        val clip = event.clipData ?: return false
        val needsGrant = (0 until clip.itemCount).any {
            clip.getItemAt(it).uri?.scheme == "content"
        }
        val grant = if (needsGrant) DragAndDropPermissions.obtain(event) else null
        if (needsGrant && (grant == null || !grant.takeTransient())) {
            grant?.let { runCatching { it.release() } }
            return false
        }
        addClipDataToSmartClipboard(clip, enableIfNeeded = true, showToast = true,
            dragPermissions = grant)
        return true
    }

    fun supportsSmartClipboardContent(description: ClipDescription?): Boolean {
        if (description == null) return false
        // The sidebar's own app drag is a launch request, not clipboard content
        if (description.extras?.getBoolean(EXTRA_SIDEBAR_APP_DRAG) == true) return false
        return description.hasMimeType("image/*") ||
            description.hasMimeType("text/*") ||
            description.hasMimeType("application/*") ||
            description.hasMimeType(ClipDescription.MIMETYPE_TEXT_PLAIN) ||
            description.hasMimeType(ClipDescription.MIMETYPE_TEXT_HTML) ||
            description.hasMimeType(ClipDescription.MIMETYPE_TEXT_URILIST) ||
            description.hasMimeType("*/*")
    }

    fun startSmartClipboardDrag(view: View, item: SmartClipboardEntity): Boolean {
        val clipData = when (item.type) {
            SmartClipboardEntity.TYPE_TEXT -> {
                val text = item.text ?: return false
                ClipData.newPlainText(text.take(32), text)
            }
            SmartClipboardEntity.TYPE_IMAGE, SmartClipboardEntity.TYPE_FILE -> {
                val uri = item.getShareableUri() ?: return false
                ClipData.newUri(
                    appContext.contentResolver,
                    appContext.getString(R.string.smart_clipboard_label),
                    uri
                )
            }
            else -> return false
        }
        val flags = if (item.type == SmartClipboardEntity.TYPE_IMAGE || item.type == SmartClipboardEntity.TYPE_FILE) {
            View.DRAG_FLAG_GLOBAL or View.DRAG_FLAG_GLOBAL_URI_READ
        } else {
            View.DRAG_FLAG_GLOBAL
        }
        return view.startDragAndDrop(
            clipData,
            View.DragShadowBuilder(view),
            null,
            flags
        )
    }

    fun shareSmartClipboardItem(item: SmartClipboardEntity) {
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            when (item.type) {
                SmartClipboardEntity.TYPE_TEXT -> {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, item.text ?: return)
                }
                SmartClipboardEntity.TYPE_IMAGE, SmartClipboardEntity.TYPE_FILE -> {
                    val uri = item.getShareableUri() ?: return
                    type = item.mimeType ?: "image/*"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    clipData = ClipData.newUri(
                        appContext.contentResolver,
                        appContext.getString(R.string.smart_clipboard_label),
                        uri
                    )
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                else -> return
            }
        }
        appContext.startActivity(
            Intent.createChooser(shareIntent, appContext.getString(R.string.smart_clipboard_share)).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }

    fun deleteSmartClipboardItem(item: SmartClipboardEntity) {
        clipboardScope.launch {
            ClipboardPersistence.withOwnership {
                repository.deleteSmartClipboardItem(item.id)
                item.imagePath?.let { clipboardRepository.deleteFile(it) }
            }
        }
    }

    fun clearUnpinnedSmartClipboard() {
        clipboardScope.launch {
            ClipboardPersistence.withOwnership {
                clipboardRepository.clearUnpinned()
            }
        }
    }

    fun toggleSmartClipboardItemPinned(item: SmartClipboardEntity) {
        clipboardScope.launch {
            ClipboardPersistence.withOwnership {
                repository.setSmartClipboardItemPinned(item.id, !item.isPinned)
                janitor.schedule()
            }
        }
    }

    suspend fun loadPreviewBitmap(path: String, reqWidth: Int, reqHeight: Int): ImageBitmap? {
        val key = "$path:${reqWidth}x$reqHeight"
        bitmapCache.get(key)?.let { return it }
        return withContext(Dispatchers.IO) {
            val file = File(path)
            if (!file.exists()) return@withContext null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return@withContext null
            var sample = 1
            if (reqWidth > 0 && reqHeight > 0) {
                val wRatio = w / reqWidth
                val hRatio = h / reqHeight
                sample = maxOf(1, minOf(wRatio, hRatio))
            }
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeFile(path, opts)?.asImageBitmap() ?: return@withContext null
            bitmapCache.put(key, bmp)
            bmp
        }
    }

    fun deleteMissingPreview(item: SmartClipboardEntity) {
        val path = item.imagePath ?: return
        if (File(path).exists()) return
        clipboardScope.launch {
            ClipboardPersistence.withOwnership {
                repository.deleteSmartClipboardItem(item.id)
            }
        }
    }

    private fun registerAppPredictionCallback() {
        if (appPredictionManager == null) {
            logger.e("appPredictionManager is null!")
            return
        }
        appPredictor = appPredictionManager.createAppPredictionSession(
            AppPredictionContext.Builder(appContext)
                .setUiSurface(PREDICTION_UI_SURFACE)
                .setPredictedTargetCount(MAX_PREDICTED_APPS)
                .build()
        ).apply {
            registerPredictionUpdates(handlerExecutor, appPredictionCallback)
            requestPredictionUpdate()
        }
    }

    private fun unregisterAppPredictionCallback() {
        appPredictor?.unregisterPredictionUpdates(appPredictionCallback)
    }

    private fun registerUserProfileReceiver() {
        if (userProfileRegistered) return
        appContext.registerReceiverAsUser(
            userProfileReceiver,
            UserHandle.CURRENT,
            IntentFilter().apply {
                addAction(ACTION_PROFILE_AVAILABLE)
                addAction(ACTION_PROFILE_UNAVAILABLE)
            },
            null,
            null
        )
        userProfileRegistered = true
    }

    private fun initSidebarAppList() {
        viewModelScope.launch(Dispatchers.IO) {
            appsRepository.observe()
                .combine(predictedAppList) { sidebarApps, predictedApps ->
                    mutableListOf<AppInfo>().apply {
                        logger.d("initSidebarAppList: sidebarApps=$sidebarApps predictedApps=$predictedApps")
                        sidebarApps?.forEach { entity ->
                            if (!userManager.isSidebarUserAllowed(entity.userId)) {
                                logger.w("initSidebarAppList: userid not allowed: $entity")
                                return@forEach
                            }
                            runCatching {
                                add(entity.toAppInfo())
                            }.onFailure { e ->
                                logger.w("initSidebarAppList: skipped $entity: $e")
                            }
                        }
                        addAll(
                            predictedApps.filter { sidebarApps?.contains(it)?.not() ?: true }
                        )
                    }
                }
                .collect { sidebarAppList ->
                    logger.d("initSidebarAppList: combinedList=$sidebarAppList")
                    _sidebarAppList.value = sidebarAppList.toList()
                }
        }
    }

    private fun initSmartClipboardHistory() {
        clipboardScope.launch {
            runCatching { janitor.sweep() }
            janitor.schedule()
            repository.getRecentSmartClipboardItemsByFlow(MAX_SMART_CLIPBOARD_ITEMS)
                .combine(_smartClipboardEnabled) { items, enabled ->
                    if (!enabled) {
                        emptyList()
                    } else {
                        val retentionMs = SmartClipboardJanitor.retentionMs(sharedPrefs)
                        if (retentionMs <= 0) {
                            items
                        } else {
                            val cutoff = System.currentTimeMillis() - retentionMs
                            items.filter { it.isPinned || it.createdAt >= cutoff }
                        }
                    }
                }
                .collect { items ->
                    _smartClipboardItems.value = items
                }
        }
    }

    private fun registerPrimaryClipChangedListener(captureCurrent: Boolean = false) {
        if (primaryClipListenerRegistered) return
        clipboardManager.addPrimaryClipChangedListener(primaryClipChangedListener)
        primaryClipListenerRegistered = true
        if (!captureCurrent) return
        clipboardManager.primaryClip?.let { clipData ->
            clipboardScope.launch {
                try {
                    val text = buildClipboardText(clipData)
                    if (text != null) {
                        val latest = repository.getLatestSmartClipboardItem()
                        if (latest != null && latest.contentHash == digest(text.toByteArray())) return@launch
                    }
                    storePrimaryClip(clipData)
                } catch (e: Exception) { }
            }
        }
    }

    private fun unregisterPrimaryClipChangedListener() {
        if (!primaryClipListenerRegistered) return
        clipboardManager.removePrimaryClipChangedListener(primaryClipChangedListener)
        primaryClipListenerRegistered = false
    }

    private suspend fun storePrimaryClip(clipData: ClipData): Int {
        val now = System.currentTimeMillis()
        val uris = extractContentUris(clipData)
        if (uris.isNotEmpty()) {
            // Only content copies wait for each other; a stuck provider must not hold up text clips.
            val savedCount = ClipboardPersistence.withCapture {
                var saved = 0
                try {
                    for (uri in uris) {
                        if (persistContent(uri, clipData, now)) saved++
                    }
                } finally {
                    if (saved > 0) {
                        withContext(NonCancellable) {
                            ClipboardPersistence.withOwnership { janitor.schedule() }
                        }
                    }
                }
                saved
            }
            if (savedCount > 0) return savedCount
        }

        val text = buildClipboardText(clipData)?.takeIf { it.isNotBlank() } ?: return 0
        val item = SmartClipboardEntity(
            type = SmartClipboardEntity.TYPE_TEXT,
            text = text,
            contentHash = digest(text.toByteArray()),
            createdAt = now
        )
        ClipboardPersistence.withOwnership {
            saveSmartClipboardItem(item)
            janitor.schedule()
        }
        return 1
    }

    private suspend fun saveSmartClipboardItem(
        item: SmartClipboardEntity,
        onDuplicate: (() -> Unit)? = null
    ) {
        val removedPaths = repository.clipboardTransaction {
            if (repository.countByHash(item.contentHash) > 0) {
                repository.bumpTimestampByHash(item.contentHash, item.createdAt)
                null
            } else {
                repository.insertSmartClipboardItem(item)
                repository.trimSmartClipboardHistory(SmartClipboardJanitor.MAX_UNPINNED_ITEMS) +
                    repository.trimPinnedHistory(SmartClipboardJanitor.MAX_PINNED_ITEMS)
            }
        }
        // Delete files only after the row transaction commits successfully.
        if (removedPaths == null) onDuplicate?.invoke()
        else removedPaths.forEach { clipboardRepository.deleteFile(it) }
    }

    private fun buildClipboardText(clipData: ClipData): String? {
        val values = mutableListOf<String>()
        for (index in 0 until clipData.itemCount) {
            val value = clipData.getItemAt(index).coerceToText(appContext)?.toString()
                ?.takeIf { it.isNotBlank() } ?: continue
            values.add(value)
        }
        return values.joinToString("\n").takeIf { it.isNotBlank() }
    }

    private fun extractContentUris(clipData: ClipData): List<Uri> {
        val uris = mutableListOf<Uri>()
        for (index in 0 until clipData.itemCount) {
            val uri = clipData.getItemAt(index).uri ?: continue
            if (uri.scheme == "content" || uri.scheme == "file") {
                uris.add(uri)
            }
        }
        return uris
    }

    private suspend fun persistContent(uri: Uri, clipData: ClipData, createdAt: Long): Boolean {
        val captureContext = currentCoroutineContext()
        captureContext.ensureActive()
        var mimeType = appContext.contentResolver.getType(uri)
        if (mimeType == null) {
            clipData.description?.let { desc ->
                if (desc.mimeTypeCount > 0) {
                    mimeType = desc.getMimeType(0)
                }
            }
        }
        mimeType = mimeType ?: "*/*"

        if (mimeType == "*/*") {
            logger.w("unknown mime type, skipping unsafe content")
            return false
        }

        val isAllowedMime =
            mimeType.startsWith("image/") ||
            mimeType.startsWith("text/") ||
            mimeType.startsWith("application/")

        if (!isAllowedMime) {
            logger.w("unsupported mime type: $mimeType")
            return false
        }

        val isImage = mimeType.startsWith("image/")
        val type = if (isImage) SmartClipboardEntity.TYPE_IMAGE else SmartClipboardEntity.TYPE_FILE

        val extension = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
            ?.takeIf { it.isNotBlank() } ?: if (isImage) "png" else "bin"

        val uuid = java.util.UUID.randomUUID().toString().take(8)

        var fileName: String? = null
        var declaredSize: Long? = null
        captureContext.ensureActive()
        runCatching {
            appContext.contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (nameIndex != -1) {
                        fileName = cursor.getString(nameIndex)
                    }
                    val sizeIndex = cursor.getColumnIndex(android.provider.OpenableColumns.SIZE)
                    if (sizeIndex != -1) {
                        val s = cursor.getLong(sizeIndex)
                        if (s >= 0) declaredSize = s
                    }
                }
            }
        }
        if (declaredSize == null) {
            captureContext.ensureActive()
            runCatching {
                appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length >= 0) declaredSize = afd.length
                }
            }
        }
        declaredSize?.let { size ->
            if (size > MAX_CLIPBOARD_FILE_SIZE) {
                throw IllegalArgumentException("FILE_TOO_LARGE")
            }
            if (size > smartClipboardDir.usableSpace) {
                return false
            }
        }

        val stagingDir = File(smartClipboardDir, ".pending").apply { mkdirs() }
        val file = File(stagingDir, "clip_${uuid}_${System.currentTimeMillis()}.$extension")
        val published = File(smartClipboardDir, file.name)
        val digest = MessageDigest.getInstance("SHA-256")
        return ClipboardPersistence.withStagingFile(file) {
            val copied = runCatching {
                captureContext.ensureActive()
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    FileOutputStream(file).use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var totalBytes = 0L
                        while (true) {
                            captureContext.ensureActive()
                            val count = input.read(buffer)
                            if (count <= 0) break

                            totalBytes += count
                            if (totalBytes > MAX_CLIPBOARD_FILE_SIZE) {
                                logger.w("clipboard too large, skipping")
                                throw IllegalArgumentException("FILE_TOO_LARGE")
                            }

                            output.write(buffer, 0, count)
                            digest.update(buffer, 0, count)
                        }
                    }
                } != null
            }.getOrElse { e ->
                if (e is CancellationException) throw e
                logger.e("failed to persist clipboard content", e)
                if (e is IllegalArgumentException && e.message == "FILE_TOO_LARGE") throw e
                false
            }
            if (!copied) return@withStagingFile false

            val item = SmartClipboardEntity(
                type = type,
                fileName = fileName,
                imagePath = published.absolutePath,
                mimeType = mimeType,
                contentHash = hexDigest(digest.digest()),
                createdAt = createdAt
            )
            ClipboardPersistence.withOwnership {
                captureContext.ensureActive()
                runCatching {
                    check(file.renameTo(published)) { "Unable to publish clipboard file" }
                }.getOrElse { e ->
                    logger.e("failed to persist clipboard content", e)
                    return@withOwnership false
                }
                // Complete publication once the file has been moved into the live directory.
                withContext(NonCancellable) {
                    try {
                        saveSmartClipboardItem(item) {
                            clipboardRepository.deleteFile(published.absolutePath)
                        }
                    } catch (e: Exception) {
                        clipboardRepository.deleteFile(published.absolutePath)
                        throw e
                    }
                }
                true
            }
        }
    }

    private suspend fun trimUnusedCachedImages() {
        val activeImagePaths = repository.getAllImagePaths().toSet()
        smartClipboardDir.listFiles()?.forEach { file ->
            if (file.absolutePath !in activeImagePaths) {
                file.delete()
            }
        }
    }

    private fun SmartClipboardEntity.getShareableUri(): Uri? {
        val imagePath = imagePath ?: return null
        val file = File(imagePath)
        if (!file.exists()) {
            logger.w("smart clipboard image missing: $imagePath")
            return null
        }
        return FileProvider.getUriForFile(
            appContext,
            "${appContext.packageName}$FILE_PROVIDER_SUFFIX",
            file
        )
    }

    private fun digest(bytes: ByteArray): String {
        return hexDigest(MessageDigest.getInstance("SHA-256").digest(bytes))
    }

    private fun hexDigest(bytes: ByteArray): String {
        return bytes.joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun SidebarAppsEntity.toAppInfo(): AppInfo {
        if (!application.isResizeableActivity(packageName, activityName)) {
            throw Exception("activity is not resizeable")
        }
        val info = application.packageManager.getApplicationInfo(
            packageName,
            PackageManager.GET_ACTIVITIES
        )
        if (!info.enabled) {
            throw Exception("package is disabled.")
        }
        return AppInfo(
            info.loadLabel(application.packageManager).toString(),
            application.getBadgedIcon(info, userId),
            packageName,
            activityName,
            userId
        )
    }
}

/** One owner for clipboard publication, retention and orphan collection in this process. */
internal object ClipboardPersistence {
    private val mutex = Mutex()
    private val captureMutex = Mutex()
    private val activeStagingFiles = mutableSetOf<File>()

    suspend fun <T> withOwnership(block: suspend () -> T): T = mutex.withLock { block() }

    suspend fun <T> withCapture(block: suspend () -> T): T = captureMutex.withLock { block() }

    suspend fun <T> withStagingFile(file: File, block: suspend () -> T): T {
        withOwnership { activeStagingFiles.add(file) }
        try {
            return block()
        } finally {
            withContext(NonCancellable) {
                withOwnership {
                    runCatching { file.delete() }
                    activeStagingFiles.remove(file)
                }
            }
        }
    }

    // Called by the janitor while it holds ownership.
    fun isActiveStagingFile(file: File): Boolean = file in activeStagingFiles
}
