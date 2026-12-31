package io.greycode.vos.ui.screens

import android.annotation.SuppressLint
import android.app.Activity
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.PixelCopy
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.keyframes
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavHostController
import io.greycode.vos.engine.VmState
import io.greycode.vos.settings.MinimizeMode
import io.greycode.vos.settings.NavButtons
import io.greycode.vos.settings.ScreenFit
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.MinimizeGesture
import io.greycode.vos.ui.components.Bar
import io.greycode.vos.ui.components.FloatingMenuKnob
import io.greycode.vos.ui.components.NbIcon
import io.greycode.vos.ui.components.NbIcons
import io.greycode.vos.ui.components.PerfHud
import io.greycode.vos.ui.components.PillButton
import io.greycode.vos.ui.theme.Nb
import io.greycode.vos.ui.theme.mono
import io.greycode.vos.ui.theme.ui
import io.greycode.vos.ui.toDetail
import io.greycode.vos.vm.Catalog
import kotlinx.coroutines.delay

/**
 * The machine in full screen, like VMOS: the guest fills the phone, with no VOS controls on top.
 * Phone back = guest back. Three-finger tap (or leaving the app) minimizes to the machine card,
 * which keeps the last screen with Enter and Power off.
 */
@Composable
fun RunScreen(vm: AppViewModel, nav: NavHostController, id: String) {
    val vms by vm.vms.collectAsStateWithLifecycle()
    val states by vm.states.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val v = vms.firstOrNull { it.id == id } ?: return
    val state = states[id] ?: VmState.Stopped
    val running = state == VmState.Running
    var surfaceView by remember { mutableStateOf<SurfaceView?>(null) }
    var leaving by remember { mutableStateOf(false) }
    var wasRunning by remember { mutableStateOf(running) }
    val ctx = LocalContext.current
    val minimizeReq by vm.minimizeVm.collectAsStateWithLifecycle()

    // Minimize: keep the last frame for the machine card, then show the card.
    val minimize = minimize@{
        if (leaving) return@minimize
        leaving = true
        // Copy first: the display surface goes away as soon as this screen leaves.
        captureFrame(surfaceView) { bmp ->
            vm.minimized(id, bmp)
            nav.toDetail(id)
        }
    }

    // Handle Minimize button tapped inside the OnePlus-style floating sidebar.
    LaunchedEffect(minimizeReq) {
        if (minimizeReq == id) {
            vm.minimizeVm.value = null
            minimize()
        }
    }

    // Guest-initiated power off / shutdown: return cleanly to the machine card.
    LaunchedEffect(state) {
        if (state == VmState.Running) {
            wasRunning = true
        } else if (wasRunning && state == VmState.Stopped && !leaving) {
            leaving = true
            wasRunning = false
            vm.showToast("${v.name} powered off")
            nav.toDetail(id)
        }
    }

    ImmersiveMode()
    val view = LocalView.current
    DisposableEffect(settings.keepScreenOn) {
        view.keepScreenOn = settings.keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(id, running, settings.forwardHardwareKeys) {
        vm.activeKeyVmId = if (running && settings.forwardHardwareKeys) id else null
        onDispose { if (vm.activeKeyVmId == id) vm.activeKeyVmId = null }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        vm.setVisible(id, true)
        vm.syncHostClipboard()
    }
    // Leaving the app (home, recents) minimizes too, so coming back shows the card.
    LifecycleEventEffect(Lifecycle.Event.ON_PAUSE) { if (running) minimize() }
    BackHandler {
        if (running) vm.sendKey(id, KeyEvent.KEYCODE_BACK) else minimize()
    }
    val swipeEnabled = settings.minimizeMode != MinimizeMode.Button
    val buttonEnabled = settings.minimizeMode != MinimizeMode.Swipe
    // When the OnePlus-style floating sidebar is active, all quick controls live inside it
    // (no duplicate standalone floating knob on screen).
    val sidebarActive = settings.hoverButton && Settings.canDrawOverlays(ctx)

    LaunchedEffect(running) {
        if (running && vm.firstFullScreen()) {
            vm.showToast(
                when {
                    sidebarActive -> "Swipe the edge sidebar for Minimize, nav keys, HUD and power controls"
                    buttonEnabled && !swipeEnabled -> "Tap the floating button to minimize"
                    else -> "Swipe down with three fingers or use the floating button to minimize"
                },
            )
        }
    }

    val targetFps = v.effectiveRefreshHz(vm.host.maxRefreshHz).toFloat()
    LaunchedEffect(surfaceView, targetFps) {
        val s = surfaceView?.holder?.surface
        if (s != null && s.isValid) applySurfaceFrameRate(s, targetFps)
    }
    DisposableEffect(surfaceView, running, settings.blockHostGestures) {
        val sv = surfaceView
        val apply = { if (sv != null) applyHostGestureExclusion(sv, running && settings.blockHostGestures) }
        val listener = View.OnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> apply() }
        apply()
        sv?.addOnLayoutChangeListener(listener)
        onDispose {
            sv?.removeOnLayoutChangeListener(listener)
            if (sv != null) applyHostGestureExclusion(sv, false)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (vm.hasGuestDisplay) {
            // The surface takes the machine's shape, so touches (scaled by the view's size) stay exact.
            val shape = if (settings.screenFit == ScreenFit.KeepAspect) Catalog.parseResolution(v.res) else null
            val fit = if (shape == null) Modifier.fillMaxSize() else {
                Modifier.align(Alignment.Center).aspectRatio(shape.first.toFloat() / shape.second)
            }
            GuestSurface(vm, id, running, targetFps, swipeEnabled, settings.blockHostGestures, fit, onView = { surfaceView = it }, onThreeFingerTap = minimize)
        }
        if (!running) BootConsole(state, v.res, vm.hasGuestDisplay, onMinimize = minimize)
        if (running && !vm.hasGuestDisplay) DemoScreen(v.res)
        if (running && settings.perfHud) {
            val latestMap by vm.healthLatest.collectAsStateWithLifecycle()
            val histMap by vm.healthHistory.collectAsStateWithLifecycle()
            PerfHud(
                health = latestMap[id],
                cpuHistory = histMap[id].orEmpty().map { it.cpuPct.coerceAtLeast(0f) },
                modifier = Modifier.align(Alignment.TopStart),
            )
        }
        if (running && buttonEnabled && !sidebarActive) {
            FloatingMenuKnob(
                hudEnabled = settings.perfHud,
                onMinimize = minimize,
                onBack = { vm.sendKey(id, KeyEvent.KEYCODE_BACK) },
                onHome = { vm.sendKey(id, KeyEvent.KEYCODE_HOME) },
                onRecents = { vm.sendKey(id, KeyEvent.KEYCODE_APP_SWITCH) },
                onToggleHud = { vm.updateSettings { it.copy(perfHud = !it.perfHud) } },
                onPowerOff = {
                    vm.stop(id)
                    minimize()
                },
                modifier = Modifier.align(Alignment.CenterEnd).padding(end = 14.dp),
            )
        }
        if (running && settings.navButtons != NavButtons.Hidden) {
            Box(Modifier.align(Alignment.BottomCenter).systemBarsPadding()) {
                GuestNavBar(settings.navButtons) { vm.sendKey(id, it) }
            }
        }
    }
}

/** Hides the phone's status and navigation bars and locks the host container to portrait while the guest display is on screen; swipe shows system bars briefly. */
@Composable
private fun ImmersiveMode() {
    val activity = LocalContext.current as? Activity ?: return
    DisposableEffect(Unit) {
        val prevOrientation = activity.requestedOrientation
        // Keep the host SurfaceView in its natural portrait frame because guest SurfaceFlinger
        // already composes rotated guest orientations into the fixed portrait framebuffer.
        activity.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        val controller = WindowCompat.getInsetsController(activity.window, activity.window.decorView)
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        onDispose {
            controller.show(WindowInsetsCompat.Type.systemBars())
            activity.requestedOrientation = prevOrientation
        }
    }
}

/** Copies the guest's current frame (half size) for the machine card. */
private fun captureFrame(view: SurfaceView?, done: (Bitmap?) -> Unit) {
    if (view == null || view.width <= 0 || view.height <= 0 || !view.holder.surface.isValid) return done(null)
    val bmp = Bitmap.createBitmap(view.width / 2, view.height / 2, Bitmap.Config.ARGB_8888)
    runCatching {
        PixelCopy.request(view, bmp, { r -> done(if (r == PixelCopy.SUCCESS) bmp else null) }, Handler(Looper.getMainLooper()))
    }.onFailure { done(null) }
}

private fun applySurfaceFrameRate(surface: Surface, fps: Float) {
    if (Build.VERSION.SDK_INT >= 31) {
        surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE, Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)
    } else if (Build.VERSION.SDK_INT >= 30) {
        @Suppress("DEPRECATION")
        surface.setFrameRate(fps, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
    }
}

private fun applyHostGestureExclusion(view: View, enabled: Boolean) {
    if (Build.VERSION.SDK_INT < 29) return
    if (!enabled || view.width <= 0 || view.height <= 0) {
        view.systemGestureExclusionRects = emptyList()
        return
    }
    val d = view.resources.displayMetrics.density
    val w = view.width
    val h = view.height
    // Android caps vertical side-edge exclusion at 200 dp per side; center the strip in the thumb swipe zone.
    val edgeW = (36 * d).toInt().coerceAtMost(w / 4)
    val maxEdgeH = (200 * d).toInt().coerceAtMost(h)
    val edgeTop = ((h * 0.55f) - maxEdgeH / 2f).toInt().coerceIn(0, (h - maxEdgeH).coerceAtLeast(0))
    val edgeBottom = (edgeTop + maxEdgeH).coerceAtMost(h)
    val bottomH = (40 * d).toInt().coerceAtMost(h / 6)
    view.systemGestureExclusionRects = listOf(
        Rect(0, edgeTop, edgeW, edgeBottom),
        Rect(w - edgeW, edgeTop, w, edgeBottom),
        Rect(0, h - bottomH, w, h),
    )
}

@SuppressLint("ClickableViewAccessibility")
@Composable
private fun GuestSurface(
    vm: AppViewModel,
    id: String,
    running: Boolean,
    targetFps: Float,
    swipeEnabled: Boolean,
    blockHostGestures: Boolean,
    modifier: Modifier,
    onView: (SurfaceView) -> Unit,
    onThreeFingerTap: () -> Unit,
) {
    val live by rememberUpdatedState(running)
    val tap by rememberUpdatedState(onThreeFingerTap)
    val fps by rememberUpdatedState(targetFps)
    val useSwipe by rememberUpdatedState(swipeEnabled)
    val blockEdges by rememberUpdatedState(blockHostGestures)
    AndroidView(
        modifier = modifier,
        factory = { ctx ->
            SurfaceView(ctx).apply {
                onView(this)
                holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(h: SurfaceHolder) {
                        applySurfaceFrameRate(h.surface, fps)
                        vm.attachSurface(id, h.surface, width, height)
                    }
                    override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, hgt: Int) {
                        applySurfaceFrameRate(h.surface, fps)
                        vm.attachSurface(id, h.surface, w, hgt)
                    }
                    override fun surfaceDestroyed(h: SurfaceHolder) = vm.attachSurface(id, null, 0, 0)
                })
                val handler = Handler(Looper.getMainLooper())
                val gesture = MinimizeGesture(ctx.resources.displayMetrics.density)
                val buffered = ArrayList<MotionEvent>(8)
                var forwardedToGuest = false
                fun clearBuffer() {
                    buffered.forEach { it.recycle() }
                    buffered.clear()
                }
                fun flushBuffer() {
                    handler.removeCallbacksAndMessages(null)
                    if (live) {
                        buffered.forEach {
                            vm.sendInput(id, it)
                            it.recycle()
                        }
                        forwardedToGuest = true
                    } else {
                        buffered.forEach { it.recycle() }
                    }
                    buffered.clear()
                }
                val lateFlush = Runnable { if (gesture.late()) flushBuffer() }
                val stillFlush = Runnable { if (gesture.still()) flushBuffer() }
                fun sendCancel(ev: MotionEvent) {
                    if (!forwardedToGuest) return
                    val cancel = MotionEvent.obtain(ev).apply { action = MotionEvent.ACTION_CANCEL }
                    vm.sendInput(id, cancel)
                    cancel.recycle()
                    forwardedToGuest = false
                }
                setOnTouchListener { v, ev ->
                    if (blockEdges && ev.actionMasked == MotionEvent.ACTION_DOWN) {
                        v.requestUnbufferedDispatch(ev)
                    }
                    if (!useSwipe) {
                        if (live) vm.sendInput(id, ev)
                        return@setOnTouchListener true
                    }
                    val n = ev.pointerCount
                    val px = FloatArray(n) { ev.getX(it) }
                    val py = FloatArray(n) { ev.getY(it) }
                    val act = ev.actionMasked
                    val fresh = act == MotionEvent.ACTION_DOWN || act == MotionEvent.ACTION_POINTER_DOWN || act == MotionEvent.ACTION_POINTER_UP
                    val lifted = act == MotionEvent.ACTION_UP || act == MotionEvent.ACTION_CANCEL
                    when (gesture.see(px, py, v.width.coerceAtLeast(1), v.height.coerceAtLeast(1), fresh, lifted)) {
                        MinimizeGesture.Turn.PASS -> {
                            if (live) {
                                vm.sendInput(id, ev)
                                forwardedToGuest = !lifted
                            }
                        }
                        MinimizeGesture.Turn.WAIT -> {
                            buffered.add(MotionEvent.obtain(ev))
                            handler.removeCallbacks(lateFlush)
                            handler.postDelayed(lateFlush, MinimizeGesture.PATIENCE_MS)
                        }
                        MinimizeGesture.Turn.GIVE -> {
                            flushBuffer()
                            if (live) {
                                vm.sendInput(id, ev)
                                forwardedToGuest = !lifted
                            }
                        }
                        MinimizeGesture.Turn.TAKE -> {
                            buffered.add(MotionEvent.obtain(ev))
                            handler.removeCallbacks(lateFlush)
                            handler.postDelayed(stillFlush, 220L)
                        }
                        MinimizeGesture.Turn.HOLD -> {
                            if (lifted) {
                                handler.removeCallbacksAndMessages(null)
                                clearBuffer()
                                forwardedToGuest = false
                            }
                        }
                        MinimizeGesture.Turn.OPEN -> {
                            handler.removeCallbacksAndMessages(null)
                            clearBuffer()
                            sendCancel(ev)
                            tap()
                        }
                        MinimizeGesture.Turn.BACK -> {
                            flushBuffer()
                            if (live) {
                                vm.sendInput(id, ev)
                                forwardedToGuest = !lifted
                            }
                        }
                    }
                    true
                }
            }
        },
    )
}

@Composable
private fun BootConsole(state: VmState, res: String, overSurface: Boolean, onMinimize: () -> Unit) {
    val failed = state as? VmState.Failed
    val booting = state as? VmState.Booting
    val targetPct = booting?.pct ?: if (failed != null) 1f else 0f
    val pct by animateFloatAsState(targetPct.coerceIn(0f, 1f), tween(280), label = "bootPct")
    val lines = booting?.log ?: failed?.log.orEmpty()
    val hasGuestFrame = overSurface && booting?.hasFrame == true && failed == null
    var showLog by remember { mutableStateOf(false) }
    val effectiveShowLog = showLog || failed != null

    val infinite = rememberInfiniteTransition(label = "bootBlink")
    val blink by infinite.animateFloat(
        1f, 0.25f,
        infiniteRepeatable(keyframes { durationMillis = 1000; 1f at 0; 0.25f at 500 }, RepeatMode.Restart),
        label = "blink",
    )

    // Keep the overlay transparent once the guest presents frames so the original boot animation
    // renders full-screen on the underlying SurfaceView; cover it only when "See log" is toggled or on failure.
    val bgColor = when {
        effectiveShowLog -> Nb.Console.copy(alpha = 0.94f)
        hasGuestFrame -> Color.Transparent
        else -> Color.Black
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(bgColor)
            .systemBarsPadding()
            .padding(horizontal = 20.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        // Top bar
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .then(
                    if (hasGuestFrame && !effectiveShowLog) {
                        Modifier
                            .clip(RoundedCornerShape(Nb.RPill))
                            .background(Color.Black.copy(alpha = 0.42f))
                            .padding(end = 6.dp)
                    } else Modifier
                ),
        ) {
            Box(
                Modifier.size(Nb.Touch).clip(RoundedCornerShape(Nb.RPill)).clickable(onClick = onMinimize),
                contentAlignment = Alignment.Center,
            ) {
                NbIcon(NbIcons.Back, 22.dp, Nb.Text2)
            }
            Text(
                if (failed != null) "Could not start" else "Starting · $res",
                style = mono(Nb.T12, 400, Nb.Text2),
                modifier = Modifier.weight(1f),
            )
            if (failed == null) {
                PillButton(
                    text = if (showLog) "Hide log" else "See log",
                    bg = if (showLog) Nb.AccentContainer else Nb.Surface2.copy(alpha = 0.9f),
                    fg = if (showLog) Nb.Accent else Nb.Text,
                ) { showLog = !showLog }
            }
        }

        // Center: leave completely clear for the guest's original boot animation unless the user taps "See log".
        if (effectiveShowLog) {
            val style = mono(Nb.T11, 400, Nb.ConsoleText).copy(lineHeight = Nb.T11 * 1.5)
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .padding(vertical = 12.dp)
                    .clip(RoundedCornerShape(Nb.R20))
                    .background(Nb.Console)
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.Bottom),
            ) {
                lines.takeLast(32).forEach { Text(it, style = style) }
                if (failed == null) Text("▌", style = style, modifier = Modifier.alpha(if (blink > 0.6f) 1f else 0.25f))
            }
        } else {
            Box(Modifier.weight(1f).fillMaxWidth())
        }

        // Bottom status / subtle progress bar
        Column(
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = if (hasGuestFrame && !effectiveShowLog) {
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(Nb.R12))
                    .background(Color.Black.copy(alpha = 0.36f))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            } else Modifier.fillMaxWidth(),
        ) {
            if (failed != null) {
                Text(failed.message, style = ui(Nb.T13, 500, Nb.Red))
                failed.logsDir?.let { Text("Logs saved to $it", style = mono(Nb.T11, 400, Nb.Text3)) }
            } else {
                Row {
                    Text(
                        if (hasGuestFrame) "Starting Android…" else "Preparing display…",
                        style = mono(Nb.T11, 400, Nb.Text2),
                        modifier = Modifier.weight(1f),
                    )
                    Text("${(pct * 100).toInt()}%", style = mono(Nb.T11, 500, Nb.Text))
                }
                Bar(pct, Nb.ConsoleTrack, Nb.Accent, 4.dp, 2.dp)
            }
        }
    }
}

/** Demo engine (emulators): no real guest to show. */
@Composable
private fun DemoScreen(res: String) {
    Column(
        Modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
    ) {
        Text("guest display", style = mono(Nb.T12))
        Text("$res · demo engine", style = mono(Nb.T11, 400, Nb.Text4))
    }
}

@Composable
private fun GuestNavBar(mode: NavButtons, onKey: (Int) -> Unit) {
    var shown by remember { mutableStateOf(mode == NavButtons.Always) }
    LaunchedEffect(mode, shown) {
        if (mode == NavButtons.AutoHide && shown) {
            delay(3000)
            shown = false
        }
    }
    when {
        mode == NavButtons.Always || shown -> Row(
            Modifier.fillMaxWidth().height(44.dp).background(Color.Black.copy(alpha = 0.35f)),
            horizontalArrangement = Arrangement.SpaceAround,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NavKey(NbIcons.NavBack) { onKey(KeyEvent.KEYCODE_BACK) }
            NavKey(NbIcons.NavHome) { onKey(KeyEvent.KEYCODE_HOME) }
            NavKey(NbIcons.NavRecents) { onKey(KeyEvent.KEYCODE_APP_SWITCH) }
        }
        mode == NavButtons.AutoHide -> Box(Modifier.fillMaxWidth().height(20.dp).clickable { shown = true }, contentAlignment = Alignment.Center) {
            Box(Modifier.size(36.dp, 4.dp).clip(RoundedCornerShape(2.dp)).background(Nb.Text4))
        }
        else -> Unit
    }
}

@Composable
private fun NavKey(icon: ImageVector, onClick: () -> Unit) {
    Box(Modifier.size(56.dp, 44.dp).clickable(onClick = onClick), contentAlignment = Alignment.Center) { NbIcon(icon, 20.dp, Nb.Text2) }
}
