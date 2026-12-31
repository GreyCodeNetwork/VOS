package io.greycode.vos.overlay

import android.Manifest
import android.annotation.SuppressLint
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.os.Environment
import android.os.IBinder
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.content.ContextCompat
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.FrameLayout
import android.os.Handler
import android.os.Looper
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.BiasAlignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.pointerInteropFilter
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.ServiceCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.greycode.vos.MainActivity
import io.greycode.vos.VosApp
import io.greycode.vos.adb.GuestAdb
import io.greycode.vos.adb.GuestEntry
import io.greycode.vos.bridge.HostApp
import io.greycode.vos.bridge.HostApps
import io.greycode.vos.bridge.SharedFolder
import io.greycode.vos.bridge.Spoof
import io.greycode.vos.engine.VmState
import io.greycode.vos.service.Notifications
import io.greycode.vos.ui.components.LocationMapCard
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.NbToggle
import io.greycode.vos.ui.components.StatusDot
import io.greycode.vos.ui.components.fetchHostCurrentLocation
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.VosTheme
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import io.greycode.vos.vm.Catalog
import io.greycode.vos.vm.HardwareProfile
import io.greycode.vos.vm.Health
import io.greycode.vos.vm.VmConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

private enum class HoverMode { Edge, Expanded }
private enum class HoverTab(val label: String) { Info("System"), Location("Location"), Apps("Apps"), Files("Files") }
private enum class EdgeDragPhase { None, Vertical, Free, Opened }

/**
 * Provides Lifecycle + SavedState + ViewModelStore owners so Jetpack Compose renders safely inside
 * a WindowManager overlay attached by a Service.
 */
private class OverlayLifecycleOwner : SavedStateRegistryOwner, ViewModelStoreOwner {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedStateController = SavedStateRegistryController.create(this)
    private val store = ViewModelStore()

    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedStateController.savedStateRegistry
    override val viewModelStore: ViewModelStore get() = store

    fun attach() {
        savedStateController.performRestore(null)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_RESUME)
    }

    fun detach() {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_PAUSE)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        store.clear()
    }
}

/**
 * Floating sidebar overlay shown only while a guest machine is running and enabled in Settings.
 * Displays a slim OnePlus-style edge handle line that can be dragged along either vertical edge,
 * tapped or swiped inward to open the sidebar, hidden on outside touches, and auto-minimized when idle.
 */
class HoverService : Service() {
    private val app by lazy { application as VosApp }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var wm: WindowManager
    private var view: FrameLayout? = null
    private var owner: OverlayLifecycleOwner? = null
    private lateinit var lp: WindowManager.LayoutParams

    private val prefs by lazy { getSharedPreferences(PREF_NAME, MODE_PRIVATE) }

    private var mode by mutableStateOf(HoverMode.Edge)
    private var dockedRight by mutableStateOf(true)
    private var barYFraction by mutableFloatStateOf(DEFAULT_Y_FRACTION)
    private var handleAwake by mutableStateOf(true)
    private var awakeTick by mutableIntStateOf(0)
    private var isDraggingHandle by mutableStateOf(false)
    private var collapseTrigger by mutableIntStateOf(0)
    private var panelInteractTick by mutableIntStateOf(0)
    private var selectedVmId by mutableStateOf<String?>(null)
    private var runningVms by mutableStateOf<List<VmConfig>>(emptyList())

    // Map joystick: its own small window, so touches around it still reach the app below.
    private var joyView: FrameLayout? = null
    private var joyOwner: OverlayLifecycleOwner? = null
    private lateinit var joyLp: WindowManager.LayoutParams
    private var joySpeed by mutableStateOf(WalkSpeed.Walk)
    private var joyNote by mutableStateOf<String?>(null)
    private var joyVmId: String? = null
    private var stick = Offset.Zero
    private var walkJob: Job? = null
    private var shownName: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        dockedRight = prefs.getBoolean(KEY_DOCKED_RIGHT, true)
        barYFraction = prefs.getFloat(KEY_BAR_Y_FRAC, DEFAULT_Y_FRACTION).coerceIn(MIN_Y_FRAC, MAX_Y_FRAC)
        joySpeed = WalkSpeed.entries.firstOrNull { it.name == prefs.getString(KEY_JOY_SPEED, null) } ?: WalkSpeed.Walk
        // Before anything that may stop the service: Android closes the app when a foreground
        // service stops without having shown its notification.
        refreshRunningVms()
        showNotification(runningVms.firstOrNull()?.name ?: "Machine")
        live = this
        observeRunningState()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val currentName = intent?.getStringExtra(EXTRA_VM_NAME)
            ?: runningVms.firstOrNull()?.name
            ?: "Machine"
        showNotification(currentName)
        syncWindows()
        return START_NOT_STICKY
    }

    private fun showNotification(name: String) {
        ServiceCompat.startForeground(
            this,
            NOTIFICATION_ID,
            Notifications.hover(this, name),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
        )
        shownName = name
    }

    /** Stops the service. From here on [sync] starts a new one instead of using this one. */
    private fun shutdown() {
        if (live === this) live = null
        stopSelf()
    }

    /** Shows the windows that are switched on. Returns false if there are none and the service stops. */
    private fun syncWindows(): Boolean {
        refreshRunningVms()
        val edge = app.settings.settings.value.hoverButton
        val joyVm = runningVms.firstOrNull { it.id == selectedVmId && it.spoof.joystick }
            ?: runningVms.firstOrNull { it.spoof.joystick }
        if (!Settings.canDrawOverlays(this) || runningVms.isEmpty() || (!edge && joyVm == null)) {
            shutdown()
            return false
        }
        if (joyVm?.id != joyVmId) stopWalking()
        joyVmId = joyVm?.id
        try {
            if (edge) ensureOverlayAttached() else detachOverlay()
            if (joyVm != null) ensureJoystickAttached() else detachJoystick()
        } catch (e: RuntimeException) {
            // Some phones refuse the window even though they report the permission as granted.
            Log.w(TAG, "Could not show the floating window", e)
            shutdown()
            return false
        }
        return true
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (view != null) applyLayoutForMode(mode)
        placeJoystick()
    }

    override fun onDestroy() {
        if (live === this) live = null
        detachOverlay()
        detachJoystick()
        scope.cancel()
        super.onDestroy()
    }

    private fun observeRunningState() {
        scope.launch {
            while (isActive && syncWindows()) delay(1000)
        }
    }

    private fun refreshRunningVms() {
        val active = app.repo.vms.value.filter { app.engine.state(it.id).value == VmState.Running }
        runningVms = active
        if (active.none { it.id == selectedVmId }) {
            selectedVmId = active.firstOrNull()?.id
        }
    }

    private fun edgeBoundsPx(): Pair<Int, Int> {
        val d = resources.displayMetrics.density
        return (EDGE_HIT_W_DP * d).roundToInt() to (EDGE_HIT_H_DP * d).roundToInt()
    }

    private fun edgeYRangePx(hitH: Int): IntRange {
        val dm = resources.displayMetrics
        val minY = (48 * dm.density).roundToInt()
        val maxY = (dm.heightPixels - hitH - (56 * dm.density).roundToInt()).coerceAtLeast(minY)
        return minY..maxY
    }

    private fun edgeYForFraction(hitH: Int): Int {
        val range = edgeYRangePx(hitH)
        return (range.first + ((range.last - range.first) * barYFraction).roundToInt())
            .coerceIn(range.first, range.last)
    }

    private fun edgeXForSide(hitW: Int, right: Boolean): Int {
        val dm = resources.displayMetrics
        return if (right) (dm.widthPixels - hitW).coerceAtLeast(0) else 0
    }

    private fun ensureOverlayAttached() {
        if (view != null) return
        val (hitW, hitH) = edgeBoundsPx()
        lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = edgeXForSide(hitW, dockedRight)
            y = edgeYForFraction(hitH)
        }

        val (host, life) = overlayHost { HoverRoot() }
        owner = life
        view = host
        wm.addView(host, lp)
        updateSystemGestureExclusion()
    }

    /** A view that can show Compose content in a window without an activity. */
    private fun overlayHost(content: @Composable () -> Unit): Pair<FrameLayout, OverlayLifecycleOwner> {
        val life = OverlayLifecycleOwner().apply { attach() }
        val host = object : FrameLayout(this) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_BACK && event.action == KeyEvent.ACTION_UP && !event.isCanceled && mode == HoverMode.Expanded) {
                    requestCollapse()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            setViewTreeLifecycleOwner(life)
            setViewTreeViewModelStoreOwner(life)
            setViewTreeSavedStateRegistryOwner(life)
        }
        val cv = ComposeView(this).apply {
            setViewTreeLifecycleOwner(life)
            setViewTreeViewModelStoreOwner(life)
            setViewTreeSavedStateRegistryOwner(life)
            setContent {
                VosTheme { content() }
            }
        }
        host.addView(cv, FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT))
        return host to life
    }

    private fun detachOverlay() {
        view?.let { v -> runCatching { wm.removeView(v) } }
        view = null
        owner?.detach()
        owner = null
        mode = HoverMode.Edge
        joyView?.visibility = View.VISIBLE
    }

    private fun ensureJoystickAttached() {
        if (joyView != null) return
        joyLp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.TOP or Gravity.START }
        val dragFrom = IntArray(2)
        val (host, life) = overlayHost {
            JoystickPad(
                speed = joySpeed,
                note = joyNote,
                onSpeed = {
                    joySpeed = joySpeed.next()
                    prefs.edit().putString(KEY_JOY_SPEED, joySpeed.name).apply()
                },
                // After this touch: closing removes the window that is handling it.
                onClose = { scope.launch(Dispatchers.Main) { joyVmId?.let { setJoystick(it, false) } } },
                onMoveStart = {
                    dragFrom[0] = joyLp.x
                    dragFrom[1] = joyLp.y
                },
                onMove = { dx, dy -> moveJoystick(dragFrom[0] + dx.roundToInt(), dragFrom[1] + dy.roundToInt()) },
                onMoveEnd = ::saveJoystickPlace,
                onStick = ::onStick,
            )
        }
        if (mode == HoverMode.Expanded) host.visibility = View.GONE
        joyOwner = life
        joyView = host
        placeJoystick()
        wm.addView(host, joyLp)
    }

    private fun detachJoystick() {
        stopWalking()
        joyView?.let { v -> runCatching { wm.removeView(v) } }
        joyView = null
        joyOwner?.detach()
        joyOwner = null
        joyNote = null
    }

    /** The largest x and y that keep the joystick on the screen. */
    private fun joystickRoom(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        val w = (JOY_W_DP * dm.density).roundToInt()
        val h = (JOY_H_DP * dm.density).roundToInt()
        return (dm.widthPixels - w).coerceAtLeast(1) to (dm.heightPixels - h).coerceAtLeast(1)
    }

    private fun placeJoystick() {
        if (joyView == null) return
        val (roomX, roomY) = joystickRoom()
        moveJoystick(
            (prefs.getFloat(KEY_JOY_X, 0.06f) * roomX).roundToInt(),
            (prefs.getFloat(KEY_JOY_Y, 0.8f) * roomY).roundToInt(),
        )
    }

    private fun moveJoystick(x: Int, y: Int) {
        val (roomX, roomY) = joystickRoom()
        joyLp.x = x.coerceIn(0, roomX)
        joyLp.y = y.coerceIn(0, roomY)
        joyView?.takeIf { it.isAttachedToWindow }?.let { runCatching { wm.updateViewLayout(it, joyLp) } }
    }

    private fun saveJoystickPlace() {
        val (roomX, roomY) = joystickRoom()
        prefs.edit()
            .putFloat(KEY_JOY_X, joyLp.x.toFloat() / roomX)
            .putFloat(KEY_JOY_Y, joyLp.y.toFloat() / roomY)
            .apply()
    }

    private fun setJoystick(vmId: String, on: Boolean) {
        app.repo.update(vmId) { it.copy(spoof = it.spoof.copy(joystick = on)) }
        syncWindows()
    }

    private fun onStick(position: Offset?) {
        if (position == null) {
            stopWalking()
            return
        }
        stick = position
        if (walkJob == null) joyVmId?.let { id -> walkJob = scope.launch { walk(id) } }
    }

    private fun stopWalking() {
        walkJob?.cancel()
        walkJob = null
    }

    /** Where walking starts: the pin, or the phone's own position if the machine follows that. */
    private suspend fun walkStart(vm: VmConfig): Pair<Double, Double>? {
        val place = Catalog.places.firstOrNull { it.name == vm.spoof.place }
        val lat = vm.spoof.lat ?: place?.lat
        val lng = vm.spoof.lng ?: place?.lng
        val pin = if (lat != null && lng != null) lat to lng else null
        return if (vm.hardware.locationMode == "host_gps") fetchHostCurrentLocation(this) ?: pin
        else pin ?: fetchHostCurrentLocation(this)
    }

    /** Moves the pin while the stick is held. */
    private suspend fun walk(vmId: String) {
        val vm = app.repo.get(vmId) ?: return
        val start = walkStart(vm)
        if (start == null) {
            joyNote = "Set a pin on the map first"
            return
        }
        joyNote = null
        var (lat, lng) = start
        var last = SystemClock.elapsedRealtime()
        fun advance() {
            val now = SystemClock.elapsedRealtime()
            val seconds = (now - last) / 1000.0
            last = now
            if (stick == Offset.Zero || seconds <= 0) return
            val next = WalkMath.step(lat, lng, stick, joySpeed, seconds)
            lat = next.first
            lng = next.second
            movePin(vmId, lat, lng)
        }
        try {
            while (true) {
                delay(WALK_TICK_MS)
                advance()
            }
        } finally {
            advance() // the rest of the last step, so a short push counts too
        }
    }

    /** Moves the pin by hand, in the saved profile and in the running machine. */
    private fun movePin(vmId: String, lat: Double, lng: Double) {
        val vm = app.repo.get(vmId) ?: return
        // "Host GPS" and "Off" ignore the pin, so moving it switches the machine to the pin.
        val follows = vm.hardware.locationMode == "auto" || vm.hardware.locationMode == "spoof"
        val hardware = if (follows) vm.hardware else vm.hardware.copy(locationMode = "spoof")
        app.repo.update(vmId) { it.copy(spoof = it.spoof.movedTo(lat, lng), hardware = hardware) }
        scope.launch {
            app.engine.moveLocation(vmId, lat, lng)
                .onFailure { joyNote = "The machine did not take the new position" }
                .onSuccess { joyNote = null }
            if (!follows) app.engine.applyHardware(vmId, hardware)
        }
    }

    private fun wakeHandle() {
        handleAwake = true
        awakeTick++
    }

    private fun requestCollapse() {
        if (mode == HoverMode.Expanded) {
            collapseTrigger++
        }
    }

    private fun updateSystemGestureExclusion() {
        val host = view ?: return
        host.post {
            val h = view ?: return@post
            h.systemGestureExclusionRects = if (mode == HoverMode.Edge && h.width > 0 && h.height > 0) {
                listOf(Rect(0, 0, h.width, h.height))
            } else {
                emptyList()
            }
        }
    }

    private fun applyLayoutForMode(next: HoverMode) {
        val (hitW, hitH) = edgeBoundsPx()
        mode = next
        if (next == HoverMode.Expanded) stopWalking()
        joyView?.visibility = if (next == HoverMode.Expanded) View.GONE else View.VISIBLE
        when (next) {
            HoverMode.Edge -> {
                lp.width = WindowManager.LayoutParams.WRAP_CONTENT
                lp.height = WindowManager.LayoutParams.WRAP_CONTENT
                lp.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                lp.x = edgeXForSide(hitW, dockedRight)
                lp.y = edgeYForFraction(hitH)
            }
            HoverMode.Expanded -> {
                collapseTrigger = 0
                isDraggingHandle = false
                lp.width = WindowManager.LayoutParams.MATCH_PARENT
                lp.height = WindowManager.LayoutParams.MATCH_PARENT
                lp.flags = WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                lp.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
                lp.x = 0
                lp.y = 0
            }
        }
        view?.let { host ->
            val childLp = host.getChildAt(0)?.layoutParams
            if (childLp != null) {
                val targetSize = if (next == HoverMode.Expanded) FrameLayout.LayoutParams.MATCH_PARENT else FrameLayout.LayoutParams.WRAP_CONTENT
                if (childLp.width != targetSize || childLp.height != targetSize) {
                    childLp.width = targetSize
                    childLp.height = targetSize
                    host.getChildAt(0)?.layoutParams = childLp
                }
            }
            runCatching { wm.updateViewLayout(host, lp) }
        }
        if (next == HoverMode.Edge) wakeHandle()
        updateSystemGestureExclusion()
    }

    private fun moveEdgeFreely(targetX: Int, targetY: Int, hitW: Int, hitH: Int) {
        val dm = resources.displayMetrics
        val yRange = edgeYRangePx(hitH)
        lp.x = targetX.coerceIn(0, (dm.widthPixels - hitW).coerceAtLeast(0))
        lp.y = targetY.coerceIn(yRange.first, yRange.last)
        view?.let { runCatching { wm.updateViewLayout(it, lp) } }
    }

    private fun moveEdgeVertically(targetY: Int, hitH: Int) {
        val yRange = edgeYRangePx(hitH)
        lp.y = targetY.coerceIn(yRange.first, yRange.last)
        view?.let { runCatching { wm.updateViewLayout(it, lp) } }
    }

    private fun snapEdgeToSideAndSave(hitW: Int, hitH: Int, snapByX: Boolean) {
        val dm = resources.displayMetrics
        val yRange = edgeYRangePx(hitH)
        val span = (yRange.last - yRange.first).coerceAtLeast(1)
        barYFraction = ((lp.y - yRange.first).toFloat() / span).coerceIn(MIN_Y_FRAC, MAX_Y_FRAC)
        if (snapByX) {
            dockedRight = lp.x + hitW / 2 >= dm.widthPixels / 2
        }
        lp.x = edgeXForSide(hitW, dockedRight)
        lp.y = edgeYForFraction(hitH)
        view?.let { runCatching { wm.updateViewLayout(it, lp) } }
        prefs.edit()
            .putBoolean(KEY_DOCKED_RIGHT, dockedRight)
            .putFloat(KEY_BAR_Y_FRAC, barYFraction)
            .apply()
        updateSystemGestureExclusion()
    }

    @SuppressLint("ClickableViewAccessibility")
    @Composable
    private fun HoverRoot() {
        val list = runningVms
        val repoVms by app.repo.vms.collectAsState()
        val runningIds = remember(list) { list.map { it.id }.toSet() }
        val liveList = remember(repoVms, runningIds, list) {
            repoVms.filter { it.id in runningIds }.ifEmpty { list }
        }
        val activeVm = liveList.firstOrNull { it.id == selectedVmId } ?: liveList.firstOrNull() ?: return
        var health by remember(activeVm.id) { mutableStateOf<Health?>(null) }
        LaunchedEffect(activeVm.id) {
            app.engine.health(activeVm.id).collectLatest { health = it }
        }

        when (mode) {
            HoverMode.Edge -> HoverEdgeHandle { applyLayoutForMode(HoverMode.Expanded) }
            HoverMode.Expanded -> HoverSidebarOverlay(activeVm, liveList, health)
        }
    }

    private class EdgeTouchTracker {
        var downRawX = 0f
        var downRawY = 0f
        var startWinX = 0
        var startWinY = 0
        var startDockedRight = true
        var phase = EdgeDragPhase.None
        var longPressTask: Runnable? = null
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    private fun HoverEdgeHandle(onOpen: () -> Unit) {
        val density = LocalDensity.current
        val haptic = LocalHapticFeedback.current
        val mainHandler = remember { Handler(Looper.getMainLooper()) }
        val tracker = remember { EdgeTouchTracker() }
        val (hitW, hitH) = remember(resources.displayMetrics.density) { edgeBoundsPx() }
        val openSwipePx = with(density) { 18.dp.toPx() }
        val slop = remember { ViewConfiguration.get(this@HoverService).scaledTouchSlop.toFloat() }

        LaunchedEffect(awakeTick, isDraggingHandle, mode) {
            if (mode != HoverMode.Edge) return@LaunchedEffect
            handleAwake = true
            if (!isDraggingHandle) {
                delay(EDGE_DIM_DELAY_MS)
                if (!isDraggingHandle) handleAwake = false
            }
        }

        val barWidth by animateDpAsState(
            targetValue = when {
                isDraggingHandle -> 6.dp
                handleAwake -> 4.5.dp
                else -> 3.dp
            },
            animationSpec = tween(220),
            label = "barW",
        )
        val barHeight by animateDpAsState(
            targetValue = when {
                isDraggingHandle -> 80.dp
                handleAwake -> 68.dp
                else -> 52.dp
            },
            animationSpec = tween(220),
            label = "barH",
        )
        val barAlpha by animateFloatAsState(
            targetValue = when {
                isDraggingHandle -> 1f
                handleAwake -> 0.88f
                else -> 0.36f
            },
            animationSpec = tween(320),
            label = "barAlpha",
        )

        Box(
            Modifier
                .size(width = EDGE_HIT_W_DP.dp, height = EDGE_HIT_H_DP.dp)
                .onSizeChanged { updateSystemGestureExclusion() }
                .pointerInteropFilter { ev ->
                    when (ev.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            wakeHandle()
                            tracker.downRawX = ev.rawX
                            tracker.downRawY = ev.rawY
                            tracker.startWinX = lp.x
                            tracker.startWinY = lp.y
                            tracker.startDockedRight = dockedRight
                            tracker.phase = EdgeDragPhase.None
                            tracker.longPressTask?.let { mainHandler.removeCallbacks(it) }
                            val lpTask = Runnable {
                                if (tracker.phase == EdgeDragPhase.None) {
                                    tracker.phase = EdgeDragPhase.Free
                                    isDraggingHandle = true
                                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                                }
                            }
                            tracker.longPressTask = lpTask
                            mainHandler.postDelayed(lpTask, 220L)
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            val dx = ev.rawX - tracker.downRawX
                            val dy = ev.rawY - tracker.downRawY
                            if (tracker.phase == EdgeDragPhase.None && hypot(dx, dy) > slop) {
                                tracker.longPressTask?.let { mainHandler.removeCallbacks(it) }
                                val inward = isInwardSwipe(tracker.startDockedRight, dx, dy, 0f, strictSlope = 1.25f)
                                if (inward) {
                                    if (abs(dx) >= openSwipePx) {
                                        tracker.phase = EdgeDragPhase.Opened
                                        onOpen()
                                    }
                                } else if (abs(dy) >= abs(dx) * 0.8f) {
                                    tracker.phase = EdgeDragPhase.Vertical
                                    isDraggingHandle = true
                                }
                            }
                            when (tracker.phase) {
                                EdgeDragPhase.Free -> moveEdgeFreely(
                                    targetX = tracker.startWinX + dx.roundToInt(),
                                    targetY = tracker.startWinY + dy.roundToInt(),
                                    hitW = hitW,
                                    hitH = hitH,
                                )
                                EdgeDragPhase.Vertical -> moveEdgeVertically(
                                    targetY = tracker.startWinY + dy.roundToInt(),
                                    hitH = hitH,
                                )
                                EdgeDragPhase.None -> if (isInwardSwipe(tracker.startDockedRight, dx, dy, openSwipePx, strictSlope = 1.15f)) {
                                    tracker.longPressTask?.let { mainHandler.removeCallbacks(it) }
                                    tracker.phase = EdgeDragPhase.Opened
                                    onOpen()
                                }
                                EdgeDragPhase.Opened -> Unit
                            }
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            tracker.longPressTask?.let { mainHandler.removeCallbacks(it) }
                            val dx = ev.rawX - tracker.downRawX
                            val dy = ev.rawY - tracker.downRawY
                            when (tracker.phase) {
                                EdgeDragPhase.Free, EdgeDragPhase.Vertical -> {
                                    val snapX = tracker.phase == EdgeDragPhase.Free
                                    isDraggingHandle = false
                                    snapEdgeToSideAndSave(hitW, hitH, snapByX = snapX)
                                }
                                EdgeDragPhase.None -> {
                                    val isTap = hypot(dx, dy) <= slop
                                    val isFlick = isInwardSwipe(tracker.startDockedRight, dx, dy, slop * 0.75f, strictSlope = 1.15f)
                                    if (isTap || isFlick) {
                                        tracker.phase = EdgeDragPhase.Opened
                                        onOpen()
                                    }
                                }
                                EdgeDragPhase.Opened -> Unit
                            }
                            tracker.phase = EdgeDragPhase.None
                            wakeHandle()
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            tracker.longPressTask?.let { mainHandler.removeCallbacks(it) }
                            if (tracker.phase == EdgeDragPhase.Free || tracker.phase == EdgeDragPhase.Vertical) {
                                val snapX = tracker.phase == EdgeDragPhase.Free
                                isDraggingHandle = false
                                snapEdgeToSideAndSave(hitW, hitH, snapByX = snapX)
                            }
                            tracker.phase = EdgeDragPhase.None
                            wakeHandle()
                            true
                        }
                        else -> false
                    }
                },
            contentAlignment = when {
                isDraggingHandle -> Alignment.Center
                dockedRight -> Alignment.CenterEnd
                else -> Alignment.CenterStart
            },
        ) {
            Box(
                Modifier
                    .padding(
                        start = if (isDraggingHandle || dockedRight) 0.dp else 2.dp,
                        end = if (!isDraggingHandle && dockedRight) 2.dp else 0.dp,
                    )
                    .size(width = barWidth, height = barHeight)
                    .alpha(barAlpha)
                    .clip(RoundedCornerShape(50))
                    .background(if (isDraggingHandle) Nb.Accent else Color(0xFFF1F5FB))
                    .border(0.75.dp, Color.Black.copy(alpha = 0.28f), RoundedCornerShape(50)),
            )
        }
    }

    private fun isInwardSwipe(
        fromRight: Boolean,
        dx: Float,
        dy: Float,
        minHorizontalPx: Float,
        strictSlope: Float = 1.0f,
    ): Boolean {
        val inward = if (fromRight) dx < -minHorizontalPx else dx > minHorizontalPx
        return inward && abs(dx) >= abs(dy) * strictSlope
    }

    @Composable
    private fun HoverSidebarOverlay(vm: VmConfig, allRunning: List<VmConfig>, health: Health?) {
        var visible by remember { mutableStateOf(false) }
        var collapsing by remember { mutableStateOf(false) }
        var busy by remember { mutableStateOf(false) }

        fun beginCollapse() {
            if (!collapsing) {
                collapsing = true
                visible = false
            }
        }

        LaunchedEffect(Unit) {
            panelInteractTick++
            visible = true
        }

        LaunchedEffect(collapseTrigger) {
            if (collapseTrigger > 0) beginCollapse()
        }

        LaunchedEffect(collapsing) {
            if (collapsing) {
                delay(180)
                applyLayoutForMode(HoverMode.Edge)
            }
        }

        // Auto-minimize the expanded sidebar after idle timeout when no transfer/install is active.
        LaunchedEffect(panelInteractTick, busy, collapsing) {
            if (!collapsing && !busy) {
                delay(PANEL_IDLE_HIDE_MS)
                if (!busy) beginCollapse()
            }
        }

        val scrimAlpha by animateFloatAsState(
            targetValue = if (visible) 0.26f else 0f,
            animationSpec = tween(180),
            label = "scrim",
        )
        val verticalBias = remember(barYFraction) { ((barYFraction - 0.5f) * 0.7f).coerceIn(-0.32f, 0.24f) }
        val cardAlignment = BiasAlignment(
            horizontalBias = if (dockedRight) 1f else -1f,
            verticalBias = verticalBias,
        )

        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = scrimAlpha))
                .pointerInput(Unit) {
                    detectTapGestures { beginCollapse() }
                },
        ) {
            AnimatedVisibility(
                visible = visible,
                modifier = Modifier
                    .align(cardAlignment)
                    .padding(horizontal = 10.dp, vertical = 40.dp),
                enter = slideInHorizontally(tween(200)) { fullW -> if (dockedRight) fullW else -fullW } + fadeIn(tween(160)),
                exit = slideOutHorizontally(tween(170)) { fullW -> if (dockedRight) fullW else -fullW } + fadeOut(tween(140)),
            ) {
                HoverPanel(
                    vm = vm,
                    allRunning = allRunning,
                    health = health,
                    busy = busy,
                    onBusy = { busy = it },
                    onInteract = { panelInteractTick++ },
                    onCollapse = ::beginCollapse,
                )
            }
        }
    }

    @Composable
    private fun HoverPanel(
        vm: VmConfig,
        allRunning: List<VmConfig>,
        health: Health?,
        busy: Boolean,
        onBusy: (Boolean) -> Unit,
        onInteract: () -> Unit,
        onCollapse: () -> Unit,
    ) {
        val scopeUi = rememberCoroutineScope()
        val settings by app.settings.settings.collectAsState()
        var tab by remember { mutableStateOf(HoverTab.Info) }
        var statusMsg by remember { mutableStateOf<String?>(null) }
        val swipeDismissPx = with(LocalDensity.current) { 42.dp.toPx() }
        var outwardDrag by remember { mutableFloatStateOf(0f) }

        LaunchedEffect(tab, statusMsg, busy) {
            onInteract()
        }

        Column(
            Modifier
                .width(332.dp)
                .heightIn(max = 560.dp)
                .clip(RoundedCornerShape(Nb.R24))
                .background(Color(0xEE11151E))
                .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(Nb.R24))
                .pointerInput(Unit) {
                    awaitEachGesture {
                        while (true) {
                            awaitPointerEvent(PointerEventPass.Initial)
                            onInteract()
                        }
                    }
                }
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                ) { /* consume non-button taps inside sidebar */ }
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            val fpsVal = health?.fps ?: -1
            val fpsColor = when {
                fpsVal < 0 -> Nb.Text3
                fpsVal >= 45 -> Nb.Accent
                fpsVal >= 20 -> Nb.Amber
                fpsVal > 0 -> Nb.Red
                else -> Nb.Text3
            }
            val fpsLabel = if (fpsVal >= 0) "$fpsVal fps" else "— fps"
            val sdkTag = "A${io.greycode.vos.engine.modern.GuestProps.release(Catalog.rom(vm.romId).sdk)}"

            // Header: active VM name + Android badge + live FPS pill + collapse chevron
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(dockedRight) {
                        detectHorizontalDragGestures(
                            onDragStart = { outwardDrag = 0f },
                            onDragCancel = { outwardDrag = 0f },
                            onDragEnd = { outwardDrag = 0f },
                            onHorizontalDrag = { _, dragAmount ->
                                outwardDrag += dragAmount
                                val dismissed = if (dockedRight) outwardDrag > swipeDismissPx else outwardDrag < -swipeDismissPx
                                if (dismissed) {
                                    outwardDrag = 0f
                                    onCollapse()
                                }
                            },
                        )
                    },
            ) {
                StatusDot(Nb.Accent, 8.dp)
                Text(
                    vm.name,
                    style = ui(Nb.T15, 600),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    sdkTag,
                    style = mono(Nb.T10_5, 600, Nb.Text2),
                    modifier = Modifier
                        .clip(RoundedCornerShape(Nb.RPill))
                        .background(Color.White.copy(alpha = 0.08f))
                        .padding(horizontal = 7.dp, vertical = 3.dp),
                )
                Text(
                    fpsLabel,
                    style = mono(Nb.T10_5, 700, fpsColor),
                    modifier = Modifier
                        .clip(RoundedCornerShape(Nb.RPill))
                        .background(fpsColor.copy(alpha = 0.14f))
                        .border(0.75.dp, fpsColor.copy(alpha = 0.30f), RoundedCornerShape(Nb.RPill))
                        .padding(horizontal = 8.dp, vertical = 3.dp),
                )
                HeaderBadge(if (dockedRight) "›" else "‹") { onCollapse() }
            }

            // Multi-OS switcher bar (shown automatically whenever 2+ machines are running)
            if (allRunning.size > 1) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(Nb.R16))
                        .background(Color.White.copy(alpha = 0.04f))
                        .border(0.75.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(Nb.R16))
                        .padding(horizontal = 6.dp, vertical = 5.dp)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "${allRunning.size} OS",
                        style = mono(Nb.T10_5, 600, Nb.Text3),
                        modifier = Modifier.padding(start = 4.dp, end = 2.dp),
                    )
                    allRunning.forEach { entry ->
                        val active = entry.id == vm.id
                        val entryRel = "A${io.greycode.vos.engine.modern.GuestProps.release(Catalog.rom(entry.romId).sdk)}"
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            modifier = Modifier
                                .clip(RoundedCornerShape(Nb.RPill))
                                .background(if (active) Nb.AccentContainer else Nb.Surface2.copy(alpha = 0.72f))
                                .border(
                                    width = 0.8.dp,
                                    color = if (active) Nb.Accent.copy(alpha = 0.55f) else Color.White.copy(alpha = 0.06f),
                                    shape = RoundedCornerShape(Nb.RPill),
                                )
                                .clickable {
                                    if (active) {
                                        // Tapping the active OS opens it full-screen.
                                        startActivity(
                                            Intent(this@HoverService, MainActivity::class.java)
                                                .putExtra(Notifications.EXTRA_OPEN_VM, entry.id)
                                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                                        )
                                        onCollapse()
                                    } else {
                                        selectedVmId = entry.id
                                        onInteract()
                                    }
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            StatusDot(if (active) Nb.Accent else Color(0xFF4ADE80), 6.dp)
                            Text(
                                entry.name,
                                style = ui(Nb.T11_5, if (active) 600 else 500, if (active) Nb.Accent else Nb.Text),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                entryRel,
                                style = mono(Nb.T10_5, 500, if (active) Nb.Accent.copy(alpha = 0.8f) else Nb.Text3),
                            )
                        }
                    }
                }
            }

            // Segmented Tabs
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Nb.RPill))
                    .background(Color.White.copy(alpha = 0.05f))
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                HoverTab.entries.forEach { t ->
                    val on = tab == t
                    Box(
                        Modifier.weight(1f).height(32.dp).clip(RoundedCornerShape(Nb.RPill))
                            .background(if (on) Nb.SegmentActive else Color.Transparent)
                            .clickable { tab = t },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            t.label,
                            style = ui(Nb.T11_5, if (on) 600 else 500, if (on) Nb.Text else Nb.Text3),
                            maxLines = 1,
                        )
                    }
                }
            }

            statusMsg?.let { msg ->
                Text(
                    msg,
                    style = mono(Nb.T11, 400, Nb.Accent),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).background(Nb.Surface).padding(horizontal = 10.dp, vertical = 6.dp),
                )
            }

            when (tab) {
                HoverTab.Info -> InfoPanel(vm, health, settings.gpuAcceleration, settings.skiaVulkan, settings.perfHud, scopeUi, onCollapse) { statusMsg = it }
                HoverTab.Location -> LocationPanel(vm, scopeUi) { statusMsg = it }
                HoverTab.Apps -> AppsPanel(vm, busy, onBusy = onBusy, onStatus = { statusMsg = it })
                HoverTab.Files -> FilesPanel(vm, busy, onBusy = onBusy, onStatus = { statusMsg = it })
            }
        }
    }

    @Composable
    private fun HeaderBadge(label: String, onClick: () -> Unit) {
        Text(
            label,
            style = mono(Nb.T11, 500, Nb.Text2),
            modifier = Modifier
                .clip(RoundedCornerShape(Nb.RPill))
                .background(Nb.Surface2)
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 5.dp),
        )
    }

    @Composable
    private fun InfoPanel(
        vm: VmConfig,
        health: Health?,
        gpuAccel: Boolean,
        skiaVulkan: Boolean,
        hudEnabled: Boolean,
        scopeUi: CoroutineScope,
        onCollapse: () -> Unit,
        onStatus: (String) -> Unit,
    ) {
        var adbUp by remember { mutableStateOf<Boolean?>(null) }
        val adbPort = remember(vm.id) { GuestAdb.portForVm(this@HoverService, vm.id) }
        val battery = remember(health) { app.host.battery() }
        val sim = remember(vm.spoof) { Spoof.resolvedSim(vm.spoof, app.host.hostSim()) }
        val preset = Catalog.preset(vm.preset)
        val cores = vm.effectiveCores(app.host.cpuCores)
        val ramCap = vm.effectiveRamGb(app.host.ramGb)

        LaunchedEffect(vm.id, adbPort) {
            adbUp = GuestAdb.isReachable(this@HoverService, adbPort)
        }

        val fpsCap = vm.effectiveRefreshHz(app.host.maxRefreshHz)
        val liveFps = health?.fps ?: -1
        val fpsTone = when {
            liveFps < 0 -> Nb.Text2
            liveFps >= 45 -> Nb.Accent
            liveFps >= 20 -> Nb.Amber
            liveFps > 0 -> Nb.Red
            else -> Nb.Text2
        }
        val cpuPct = health?.cpuPct ?: -1f
        val ramStr = health?.let { String.format(Locale.US, "%.2f", it.ramBytes / 1e9) } ?: "—"
        val soc = health?.socTempC ?: 0
        val batTemp = health?.tempC ?: app.host.tempC()
        val tempTitle = if (soc > 0) "SOC TEMP" else "BAT TEMP"
        val tempVal = if (soc > 0) "${soc}°C" else "${batTemp}°C"
        val watts = health?.watts ?: 0f
        val tempSub = when {
            watts < 0f -> "Charging"
            watts > 0f -> String.format(Locale.US, "%.1f W", watts)
            else -> "Bat ${battery?.level ?: 85}%"
        }

        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // 2×2 Hero Telemetry Grid (OxygenOS Smart Sidebar style)
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.fillMaxWidth()) {
                StatTile(
                    label = "LIVE FPS",
                    value = if (liveFps >= 0) "$liveFps" else "—",
                    sub = "cap $fpsCap Hz",
                    valueColor = fpsTone,
                    modifier = Modifier.weight(1f),
                )
                StatTile(
                    label = "GUEST CPU",
                    value = if (cpuPct >= 0f) "${cpuPct.toInt()}%" else "—",
                    sub = "$cores cores",
                    modifier = Modifier.weight(1f),
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(7.dp), modifier = Modifier.fillMaxWidth()) {
                StatTile(
                    label = "MEMORY",
                    value = if (ramStr == "—") "—" else "$ramStr GB",
                    sub = "cap $ramCap GB",
                    modifier = Modifier.weight(1f),
                )
                StatTile(
                    label = tempTitle,
                    value = tempVal,
                    sub = tempSub,
                    valueColor = if ((if (soc > 0) soc else batTemp) >= 42) Nb.Amber else Nb.Text,
                    modifier = Modifier.weight(1f),
                )
            }

            // Quick actions integrated into the OnePlus-style floating sidebar
            Column(verticalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    ActionChip("Open", Nb.Accent, Nb.OnAccent, Modifier.weight(1f)) {
                        startActivity(
                            Intent(this@HoverService, MainActivity::class.java)
                                .putExtra(Notifications.EXTRA_OPEN_VM, vm.id)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                        )
                        onCollapse()
                    }
                    ActionChip("Minimize", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                        startActivity(
                            Intent(this@HoverService, MainActivity::class.java)
                                .putExtra(Notifications.EXTRA_OPEN_VM, vm.id)
                                .putExtra(Notifications.EXTRA_MINIMIZE_VM, true)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                        )
                        onCollapse()
                    }
                    ActionChip(
                        if (hudEnabled) "HUD On" else "HUD Off",
                        if (hudEnabled) Nb.AccentContainer else Nb.Surface2,
                        if (hudEnabled) Nb.Accent else Nb.Text,
                        Modifier.weight(1f),
                    ) {
                        app.settings.update { it.copy(perfHud = !it.perfHud) }
                        onStatus(if (!hudEnabled) "Performance HUD shown" else "Performance HUD hidden")
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    ActionChip("Back", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                        app.engine.sendKey(vm.id, KeyEvent.KEYCODE_BACK)
                    }
                    ActionChip("Home", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                        app.engine.sendKey(vm.id, KeyEvent.KEYCODE_HOME)
                    }
                    ActionChip("Recents", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                        app.engine.sendKey(vm.id, KeyEvent.KEYCODE_APP_SWITCH)
                    }
                }
                // Hardware button emulation (volume, mute, power / Android power menu)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    ActionChip("Vol −", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                        app.engine.sendKey(vm.id, KeyEvent.KEYCODE_VOLUME_DOWN)
                    }
                    ActionChip("Vol +", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                        app.engine.sendKey(vm.id, KeyEvent.KEYCODE_VOLUME_UP)
                    }
                    ActionChip("Power", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                        app.engine.sendKey(vm.id, KeyEvent.KEYCODE_POWER)
                    }
                    ActionChip("Pwr Menu", Nb.Surface2, Nb.Accent, Modifier.weight(1.2f)) {
                        scopeUi.launch {
                            app.engine.sendKeyEvent(vm.id, KeyEvent.KEYCODE_POWER, true)
                            delay(700)
                            app.engine.sendKeyEvent(vm.id, KeyEvent.KEYCODE_POWER, false)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth()) {
                    ActionChip("Touch FP", Nb.AccentContainer, Nb.Accent, Modifier.weight(1f)) {
                        scopeUi.launch {
                            app.engine.touchFingerprint(vm.id, 1, match = true)
                                .onSuccess { onStatus("Virtual fingerprint touched") }
                                .onFailure { onStatus(it.message ?: "Fingerprint HAL offline") }
                        }
                    }
                    ActionChip("Restart", Nb.Surface2, Nb.Text, Modifier.weight(1f)) {
                        onStatus("Restarting ${vm.name}…")
                        scopeUi.launch { app.engine.restart(vm.id) }
                        onCollapse()
                    }
                    ActionChip("Power off", Nb.Red.copy(alpha = 0.14f), Nb.Red, Modifier.weight(1f)) {
                        onStatus("Stopping ${vm.name}…")
                        scopeUi.launch { app.engine.stop(vm.id) }
                    }
                }
            }

            // Compact system details card
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Nb.R16))
                    .background(Color.White.copy(alpha = 0.04f))
                    .border(0.75.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(Nb.R16))
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                InfoLine("System", "${Catalog.rom(vm.romId).short} · ${preset.name}")
                InfoLine("Display", "${vm.res} @ $fpsCap Hz")
                InfoLine("Renderer", when {
                    !gpuAccel -> "Software (CPU)"
                    skiaVulkan -> "Skia (Vulkan) + gfxstream"
                    else -> "Skia (OpenGL) + gfxstream"
                })
                InfoLine("Network", buildString {
                    val down = health?.downBps ?: 0L
                    val up = health?.upBps ?: 0L
                    append("↓${io.greycode.vos.host.Telemetry.formatRate(down)} ↑${io.greycode.vos.host.Telemetry.formatRate(up)}")
                })
                InfoLine("SIM carrier", sim?.let { "${it.carrier} (${it.mcc}/${it.mnc})" } ?: "Absent")
                Box(Modifier.fillMaxWidth().clickable {
                    adbUp = null
                    scopeUi.launch { adbUp = GuestAdb.isReachable(this@HoverService, adbPort) }
                }) {
                    InfoLine("Guest ADB", when (adbUp) {
                        true -> "Connected (${GuestAdb.HOST}:$adbPort)"
                        false -> "Offline (${GuestAdb.HOST}:$adbPort) · retry"
                        null -> "Checking…"
                    })
                }
            }
        }
    }

    @Composable
    private fun StatTile(
        label: String,
        value: String,
        sub: String,
        modifier: Modifier = Modifier,
        valueColor: Color = Nb.Text,
    ) {
        Column(
            modifier = modifier
                .clip(RoundedCornerShape(Nb.R16))
                .background(Color.White.copy(alpha = 0.05f))
                .border(0.75.dp, Color.White.copy(alpha = 0.07f), RoundedCornerShape(Nb.R16))
                .padding(horizontal = 11.dp, vertical = 9.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(label, style = mono(Nb.T10_5, 600, Nb.Text3), maxLines = 1)
            Text(value, style = mono(Nb.T16, 700, valueColor), maxLines = 1)
            Text(sub, style = mono(Nb.T10_5, 400, Nb.Text3), maxLines = 1)
        }
    }

    @Composable
    private fun InfoLine(k: String, v: String) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(k, style = ui(Nb.T12, 400, Nb.Text3), modifier = Modifier.weight(1f))
            Text(v, style = mono(Nb.T11_5, 400, Nb.Text), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    @Composable
    private fun LocationPanel(
        vm: VmConfig,
        scopeUi: CoroutineScope,
        onStatus: (String) -> Unit,
    ) {
        val catalogPlace = remember(vm.spoof.place) { Catalog.places.firstOrNull { it.name == vm.spoof.place } }
        val activeLat = vm.spoof.lat ?: catalogPlace?.lat
        val activeLng = vm.spoof.lng ?: catalogPlace?.lng
        val coordsLabel = if (activeLat != null && activeLng != null) {
            String.format(Locale.US, "%.4f, %.4f", activeLat, activeLng)
        } else {
            "device GPS"
        }
        var stepMeters by remember { mutableIntStateOf(50) }

        fun nudge(dNorthMeters: Double, dEastMeters: Double) {
            scopeUi.launch {
                val current = app.repo.get(vm.id) ?: return@launch
                val start = walkStart(current)
                if (start == null) {
                    onStatus("Set a pin on the map first")
                    return@launch
                }
                val (lat, lng) = WalkMath.move(start.first, start.second, dNorthMeters, dEastMeters)
                movePin(vm.id, lat, lng)
                onStatus("Location → ${String.format(Locale.US, "%.4f, %.4f", lat, lng)}")
            }
        }

        Column(
            Modifier.fillMaxWidth().heightIn(max = 395.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Current Location & GPS Bridge Mode
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R16)).background(Nb.Surface).padding(horizontal = 12.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                InfoLine("Place", vm.spoof.place)
                InfoLine("Coords", coordsLabel)
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    listOf("auto" to "Auto", "spoof" to "Spoof", "host_gps" to "Host GPS", "off" to "Off").forEach { (modeKey, modeLabel) ->
                        val active = vm.hardware.locationMode == modeKey
                        Text(
                            modeLabel,
                            style = mono(Nb.T10_5, 600, if (active) Nb.OnAccent else Nb.Text2),
                            modifier = Modifier
                                .clip(RoundedCornerShape(Nb.RPill))
                                .background(if (active) Nb.Accent else Nb.Surface2)
                                .clickable {
                                    updateVmLocation(
                                        vm = vm,
                                        label = vm.spoof.place,
                                        lat = activeLat,
                                        lng = activeLng,
                                        newLocationMode = modeKey,
                                        scopeUi = scopeUi,
                                        onStatus = onStatus,
                                    )
                                }
                                .padding(horizontal = 9.dp, vertical = 5.dp),
                        )
                    }
                }
            }

            // Map joystick on/off
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface)
                    .clickable {
                        val on = !vm.spoof.joystick
                        setJoystick(vm.id, on)
                        onStatus(if (on) "Joystick on · close this panel to use it" else "Joystick off")
                    }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Map joystick", style = ui(Nb.T12, 500), modifier = Modifier.weight(1f))
                NbToggle(vm.spoof.joystick)
            }

            // Quick Walk / Step Nudge Controls
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).padding(horizontal = 8.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(5.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeaderBadge("${stepMeters}m") {
                    stepMeters = when (stepMeters) {
                        25 -> 50
                        50 -> 150
                        150 -> 500
                        else -> 25
                    }
                }
                Spacer(Modifier.weight(1f))
                HeaderBadge("←W") { nudge(0.0, -stepMeters.toDouble()) }
                HeaderBadge("↑N") { nudge(stepMeters.toDouble(), 0.0) }
                HeaderBadge("↓S") { nudge(-stepMeters.toDouble(), 0.0) }
                HeaderBadge("→E") { nudge(0.0, stepMeters.toDouble()) }
            }

            // City / Real GPS Presets
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Catalog.places.forEach { p ->
                    val on = vm.spoof.place == p.name
                    Text(
                        p.name,
                        style = mono(Nb.T11, 500, if (on) Nb.OnAccent else Nb.Text2),
                        modifier = Modifier
                            .clip(RoundedCornerShape(Nb.RPill))
                            .background(if (on) Nb.Accent else Nb.Surface2)
                            .clickable {
                                updateVmLocation(vm, p.name, p.lat, p.lng, scopeUi = scopeUi, onStatus = onStatus)
                            }
                            .padding(horizontal = 10.dp, vertical = 5.dp),
                    )
                }
            }

            // Map Pin & Place Search
            LocationMapCard(
                placeLabel = vm.spoof.place,
                coordsLabel = coordsLabel,
                selectedLat = activeLat,
                selectedLng = activeLng,
                onSelectLocation = { label, lat, lng ->
                    updateVmLocation(vm, label, lat, lng, scopeUi = scopeUi, onStatus = onStatus)
                },
            )
        }
    }

    private fun updateVmLocation(
        vm: VmConfig,
        label: String,
        lat: Double?,
        lng: Double?,
        newLocationMode: String? = null,
        scopeUi: CoroutineScope,
        onStatus: (String) -> Unit,
    ) {
        val nextMode = newLocationMode ?: when {
            lat == null || lng == null -> if (vm.hardware.locationMode == "spoof") "auto" else vm.hardware.locationMode
            vm.hardware.locationMode == "off" || vm.hardware.locationMode == "host_gps" -> "spoof"
            else -> vm.hardware.locationMode
        }
        val updatedSpoof = vm.spoof.copy(place = label, lat = lat, lng = lng)
        val updatedHw: HardwareProfile = vm.hardware.copy(locationMode = nextMode)
        val modeChanged = updatedHw.locationMode != vm.hardware.locationMode
        app.repo.update(vm.id) { it.copy(spoof = updatedSpoof, hardware = updatedHw) }
        refreshRunningVms()
        panelInteractTick++
        val summary = if ((nextMode == "host_gps" || (nextMode == "auto" && (lat == null || lng == null))) &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED
        ) {
            "Host GPS selected · grant location permission in VOS"
        } else if (lat != null && lng != null) {
            "$label (${String.format(Locale.US, "%.4f, %.4f", lat, lng)})"
        } else {
            "$label · $nextMode"
        }
        onStatus("Location → $summary")
        scopeUi.launch {
            app.engine.applySpoof(vm.id, updatedSpoof)
                .onFailure { onStatus("Location update failed: ${it.message?.take(48)}") }
            if (modeChanged) {
                app.engine.applyHardware(vm.id, updatedHw)
                    .onFailure { onStatus("Location mode update failed: ${it.message?.take(48)}") }
            }
        }
    }

    @Composable
    private fun ActionChip(label: String, bg: Color, fg: Color, modifier: Modifier, onClick: () -> Unit) {
        Box(
            modifier.height(34.dp).clip(RoundedCornerShape(Nb.R12)).background(bg).clickable(onClick = onClick),
            contentAlignment = Alignment.Center,
        ) { Text(label, style = ui(Nb.T12, 600, fg)) }
    }

    @Composable
    private fun AppsPanel(vm: VmConfig, busy: Boolean, onBusy: (Boolean) -> Unit, onStatus: (String) -> Unit) {
        val scopeUi = rememberCoroutineScope()
        var query by remember { mutableStateOf("") }
        var showApkFiles by remember { mutableStateOf(false) }
        var apps by remember { mutableStateOf<List<HostApp>>(emptyList()) }
        var apkFiles by remember { mutableStateOf<List<File>>(emptyList()) }
        var installedKeys by remember { mutableStateOf<Set<String>>(emptySet()) }

        LaunchedEffect(showApkFiles) {
            if (!showApkFiles && apps.isEmpty()) {
                apps = withContext(Dispatchers.IO) { HostApps.list(this@HoverService) }
            } else if (showApkFiles && apkFiles.isEmpty()) {
                apkFiles = withContext(Dispatchers.IO) { findHostApks() }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                SearchBox(query, "Search ${if (showApkFiles) "APK files" else "host apps"}…", Modifier.weight(1f)) { query = it }
                HeaderBadge(if (showApkFiles) "Apps" else ".apk") { showApkFiles = !showApkFiles }
            }

            if (!showApkFiles) {
                val filtered = remember(apps, query) {
                    if (query.isBlank()) apps else apps.filter { it.name.contains(query, true) || it.pkg.contains(query, true) }
                }
                LazyColumn(Modifier.fillMaxWidth().height(300.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(filtered, key = { it.pkg }) { a ->
                        val done = (vm.id + a.pkg) in installedKeys
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (a.icon != null) Image(a.icon.asImageBitmap(), null, Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)))
                            else Box(Modifier.size(30.dp).clip(RoundedCornerShape(8.dp)).background(Nb.Surface3))
                            Column(Modifier.weight(1f)) {
                                Text(a.name, style = ui(Nb.T13, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(formatSize(a.sizeBytes), style = mono(Nb.T10_5, 400, Nb.Text3))
                            }
                            HeaderBadge(if (done) "Done" else if (busy) "…" else "ADB Install") {
                                if (busy) return@HeaderBadge
                                onBusy(true)
                                onStatus("Installing ${a.name}…")
                                scopeUi.launch {
                                    val (res, viaAdb) = installViaAdbOrEngine(vm, a.apks)
                                    onBusy(false)
                                    res.onSuccess {
                                        installedKeys = installedKeys + (vm.id + a.pkg)
                                        onStatus(if (viaAdb) "Installed ${a.name} via ADB" else "Installed ${a.name}")
                                    }.onFailure {
                                        onStatus("Install failed: ${it.message?.take(60)}")
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                val filtered = remember(apkFiles, query) {
                    if (query.isBlank()) apkFiles else apkFiles.filter { it.name.contains(query, true) }
                }
                LazyColumn(Modifier.fillMaxWidth().height(300.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (filtered.isEmpty()) {
                        item {
                            Text("No .apk files found in /sdcard/Download or /sdcard/VOS", style = ui(Nb.T12, 400, Nb.Text3), modifier = Modifier.padding(8.dp))
                        }
                    }
                    items(filtered, key = { it.path }) { f ->
                        Row(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            NbIcon(NbIcons.UploadFile, 20.dp, Nb.Accent)
                            Column(Modifier.weight(1f)) {
                                Text(f.name, style = ui(Nb.T13, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(formatSize(f.length()), style = mono(Nb.T10_5, 400, Nb.Text3))
                            }
                            HeaderBadge(if (busy) "…" else "Install") {
                                if (busy) return@HeaderBadge
                                onBusy(true)
                                onStatus("Installing ${f.name}…")
                                scopeUi.launch {
                                    val (res, viaAdb) = installViaAdbOrEngine(vm, listOf(f))
                                    onBusy(false)
                                    res.onSuccess { onStatus(if (viaAdb) "Installed ${f.name} via ADB" else "Installed ${f.name}") }
                                        .onFailure { onStatus("Install failed: ${it.message?.take(60)}") }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    @Composable
    private fun FilesPanel(vm: VmConfig, busy: Boolean, onBusy: (Boolean) -> Unit, onStatus: (String) -> Unit) {
        val scopeUi = rememberCoroutineScope()
        val extRoot = remember { Environment.getExternalStorageDirectory() }
        val hasStoragePerm = ContextCompat.checkSelfPermission(this@HoverService, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
        var hostToGuest by remember { mutableStateOf(true) }
        var hostDir by remember { mutableStateOf(File(extRoot, "Download").takeIf { it.isDirectory } ?: extRoot) }
        var guestDir by remember { mutableStateOf("/sdcard/Download") }
        var targetGuestDir by remember { mutableStateOf("/sdcard/Download") }
        var targetHostDir by remember { mutableStateOf(SharedFolder.hostDir()) }
        var hostEntries by remember { mutableStateOf<List<File>>(emptyList()) }
        var guestEntries by remember { mutableStateOf<List<GuestEntry>>(emptyList()) }
        var reloadTick by remember { mutableIntStateOf(0) }

        LaunchedEffect(hostToGuest, hostDir, guestDir, reloadTick) {
            if (hostToGuest) {
                hostEntries = withContext(Dispatchers.IO) {
                    hostDir.listFiles()
                        ?.filter { !it.name.startsWith(".nb_") }
                        ?.sortedWith(compareBy<File> { !it.isDirectory }.thenBy { it.name.lowercase() })
                        .orEmpty()
                }
            } else {
                listGuestDirWithFallback(vm.id, guestDir)
                    .onSuccess { guestEntries = it }
                    .onFailure { onStatus("Guest list failed: ${it.message?.take(48)}") }
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // Direction toggle
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.RPill)).background(Nb.Surface).padding(3.dp)) {
                listOf(true to "Host → Guest", false to "Guest → Host").forEach { (dirFlag, label) ->
                    val on = hostToGuest == dirFlag
                    Box(
                        Modifier.weight(1f).height(30.dp).clip(RoundedCornerShape(Nb.RPill))
                            .background(if (on) Nb.Accent else Color.Transparent)
                            .clickable { hostToGuest = dirFlag },
                        contentAlignment = Alignment.Center,
                    ) { Text(label, style = ui(Nb.T12, 600, if (on) Nb.OnAccent else Nb.Text3)) }
                }
            }

            // Source quick shortcuts + Up button + Refresh
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                HeaderBadge("↑ Up") {
                    if (hostToGuest) {
                        hostDir.parentFile?.takeIf { it.path.startsWith(extRoot.path) }?.let { hostDir = it }
                    } else {
                        val trimmed = guestDir.trimEnd('/')
                        val p = trimmed.substringBeforeLast('/', "")
                        guestDir = if (trimmed.isEmpty() || p.isEmpty()) "/" else p
                    }
                }
                if (hostToGuest) {
                    listOf("Download" to File(extRoot, "Download"), "VOS" to SharedFolder.hostDir(), "Pictures" to File(extRoot, "Pictures"), "/sdcard" to extRoot).forEach { (lbl, dir) ->
                        if (dir.isDirectory) HeaderBadge(lbl) { hostDir = dir }
                    }
                } else {
                    listOf("Download" to "/sdcard/Download", "Host" to "/sdcard/Host", "Pictures" to "/sdcard/Pictures", "/sdcard" to "/sdcard").forEach { (lbl, path) ->
                        HeaderBadge(lbl) { guestDir = path }
                    }
                }
                HeaderBadge("↻") { reloadTick++ }
            }

            // Target selector row
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    if (hostToGuest) "From: ${hostDir.path.replace(extRoot.path, "/sdcard")}" else "From: $guestDir",
                    style = mono(Nb.T10_5, 400, Nb.Text3),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (hostToGuest) {
                    val alt = if (targetGuestDir == "/sdcard/Download") "/sdcard/Host" else "/sdcard/Download"
                    HeaderBadge("To: ${targetGuestDir.substringAfterLast('/')}") { targetGuestDir = alt }
                } else {
                    val dl = File(extRoot, "Download")
                    val isDl = targetHostDir.path == dl.path
                    HeaderBadge("To: ${targetHostDir.name}") { targetHostDir = if (isDl) SharedFolder.hostDir() else dl }
                }
            }

            // File list
            LazyColumn(Modifier.fillMaxWidth().height(235.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
                if (hostToGuest) {
                    if (hostEntries.isEmpty()) {
                        item {
                            Text(
                                if (!hasStoragePerm) "Grant storage permission in VOS to browse phone files" else "Empty folder",
                                style = ui(Nb.T12, 400, Nb.Text3),
                                modifier = Modifier.padding(8.dp),
                            )
                        }
                    }
                    items(hostEntries, key = { it.path }) { f ->
                        FileRow(f.name, f.isDirectory, f.length(), busy) {
                            if (f.isDirectory) {
                                hostDir = f
                            } else if (!busy) {
                                onBusy(true)
                                onStatus("Copying ${f.name} → $targetGuestDir…")
                                scopeUi.launch {
                                    pushFileWithFallback(vm, f, targetGuestDir)
                                        .onSuccess {
                                            reloadTick++
                                            onStatus("Copied → $it")
                                        }
                                        .onFailure { onStatus("Copy failed: ${it.message?.take(48)}") }
                                    onBusy(false)
                                }
                            }
                        }
                    }
                } else {
                    if (guestEntries.isEmpty()) {
                        item {
                            Text("Empty folder", style = ui(Nb.T12, 400, Nb.Text3), modifier = Modifier.padding(8.dp))
                        }
                    }
                    items(guestEntries, key = { it.path }) { e ->
                        FileRow(e.name, e.isDir, e.sizeBytes, busy) {
                            if (e.isDir) {
                                guestDir = e.path
                            } else if (!busy) {
                                onBusy(true)
                                onStatus("Pulling ${e.name} → ${targetHostDir.name}…")
                                scopeUi.launch {
                                    pullFileWithFallback(vm, e.path, targetHostDir)
                                        .onSuccess {
                                            reloadTick++
                                            onStatus("Saved → ${it.path.replace(extRoot.path, "/sdcard")}")
                                        }
                                        .onFailure { onStatus("Copy failed: ${it.message?.take(48)}") }
                                    onBusy(false)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    private suspend fun installViaAdbOrEngine(vm: VmConfig, apks: List<File>): Pair<Result<String>, Boolean> {
        val port = GuestAdb.portForVm(this, vm.id)
        val adbRes = GuestAdb.installApks(this, apks, vm.shared, port)
        return if (adbRes.isSuccess) adbRes to true
        else app.engine.installApk(vm.id, apks) to false
    }

    private suspend fun listGuestDirWithFallback(vmId: String, guestDir: String): Result<List<GuestEntry>> {
        val port = GuestAdb.portForVm(this, vmId)
        val adbRes = GuestAdb.listGuestDir(this, guestDir, port)
        return if (adbRes.isSuccess) adbRes else app.engine.listGuestDir(vmId, guestDir)
    }

    private suspend fun pushFileWithFallback(vm: VmConfig, hostFile: File, guestDir: String): Result<String> {
        val port = GuestAdb.portForVm(this, vm.id)
        val adbRes = GuestAdb.copyHostToGuest(this, hostFile, guestDir, vm.shared, port)
        return if (adbRes.isSuccess) adbRes else app.engine.pushFile(vm.id, hostFile, guestDir)
    }

    private suspend fun pullFileWithFallback(vm: VmConfig, guestFilePath: String, hostDir: File): Result<File> {
        val port = GuestAdb.portForVm(this, vm.id)
        val adbRes = GuestAdb.copyGuestToHost(this, guestFilePath, hostDir, vm.shared, port)
        return if (adbRes.isSuccess) adbRes else app.engine.pullFile(vm.id, guestFilePath, hostDir)
    }

    @Composable
    private fun FileRow(name: String, isDir: Boolean, sizeBytes: Long, busy: Boolean, onClick: () -> Unit) {
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            NbIcon(if (isDir) NbIcons.Zip else NbIcons.Text, 18.dp, if (isDir) Nb.Accent else Nb.Text3)
            Column(Modifier.weight(1f)) {
                Text(name, style = ui(Nb.T12_5, 500), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(if (isDir) "Folder" else formatSize(sizeBytes), style = mono(Nb.T10_5, 400, Nb.Text3))
            }
            Text(
                if (isDir) "Open" else if (busy) "…" else "Copy",
                style = mono(Nb.T11, 500, if (isDir) Nb.Text3 else Nb.Accent),
            )
        }
    }

    @Composable
    private fun SearchBox(value: String, hint: String, modifier: Modifier, onChange: (String) -> Unit) {
        BasicTextField(
            value = value,
            onValueChange = {
                panelInteractTick++
                onChange(it)
            },
            singleLine = true,
            textStyle = ui(Nb.T13, 400, Nb.Text),
            cursorBrush = SolidColor(Nb.Accent),
            modifier = modifier,
            decorationBox = { inner ->
                Box(
                    Modifier.fillMaxWidth().height(34.dp).clip(RoundedCornerShape(Nb.R12)).background(Nb.Surface).padding(horizontal = 10.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (value.isEmpty()) Text(hint, style = ui(Nb.T12_5, 400, Nb.Text3))
                    inner()
                }
            },
        )
    }

    private fun findHostApks(): List<File> {
        val ext = Environment.getExternalStorageDirectory()
        val roots = listOf(File(ext, "Download"), SharedFolder.hostDir(), ext)
            .filter { it.isDirectory }
            .distinctBy { it.path }
        val out = LinkedHashMap<String, File>()
        for (dir in roots) {
            dir.listFiles()?.forEach { f ->
                if (f.isFile && f.extension.equals("apk", true)) out[f.path] = f
            }
        }
        return out.values.sortedByDescending { it.lastModified() }
    }

    private fun formatSize(bytes: Long): String = when {
        bytes >= 1_000_000_000 -> String.format(Locale.US, "%.1f GB", bytes / 1e9)
        bytes >= 1_000_000 -> String.format(Locale.US, "%.1f MB", bytes / 1e6)
        else -> "${(bytes + 999) / 1000} KB"
    }

    companion object {
        private const val TAG = "HoverService"
        private const val NOTIFICATION_ID = 999
        private const val EXTRA_VM_NAME = "vmName"
        private const val PREF_NAME = "hover_sidebar"
        private const val KEY_DOCKED_RIGHT = "docked_right"
        private const val KEY_BAR_Y_FRAC = "bar_y_fraction"
        private const val DEFAULT_Y_FRACTION = 0.34f
        private const val MIN_Y_FRAC = 0.04f
        private const val MAX_Y_FRAC = 0.96f
        private const val EDGE_HIT_W_DP = 28
        private const val EDGE_HIT_H_DP = 92
        private const val EDGE_DIM_DELAY_MS = 2200L
        private const val PANEL_IDLE_HIDE_MS = 10000L
        private const val KEY_JOY_X = "joystick_x"
        private const val KEY_JOY_Y = "joystick_y"
        private const val KEY_JOY_SPEED = "joystick_speed"
        private const val JOY_W_DP = 148
        private const val JOY_H_DP = 182
        private const val WALK_TICK_MS = 500L

        /** The service that shows the windows now. Main thread only. */
        private var live: HoverService? = null

        /** Starts/updates or stops the floating windows according to running VMs and settings. */
        fun sync(context: Context, enabled: Boolean, runningVmName: String?) {
            // The running service is updated directly. Starting it again, or stopping one that is still
            // starting, makes Android expect its notification again and close the app when it is late.
            // A service that is still starting checks by itself whether it is needed.
            val current = live
            if (enabled && runningVmName != null && Settings.canDrawOverlays(context)) {
                if (current == null) {
                    val intent = Intent(context, HoverService::class.java).putExtra(EXTRA_VM_NAME, runningVmName)
                    runCatching { context.startForegroundService(intent) }
                } else if (current.syncWindows() && current.shownName != runningVmName) {
                    current.showNotification(runningVmName)
                }
            } else {
                current?.shutdown()
            }
        }
    }
}
