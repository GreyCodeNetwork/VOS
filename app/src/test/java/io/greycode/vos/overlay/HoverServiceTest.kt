package io.greycode.vos.overlay

import android.content.Intent
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getAllSemanticsNodes
import androidx.compose.ui.semantics.getOrNull
import io.greycode.vos.VosApp
import io.greycode.vos.engine.FakeEngine
import io.greycode.vos.vm.Catalog
import io.greycode.vos.vm.SpoofProfile
import io.greycode.vos.vm.VmConfig
import io.greycode.vos.vm.VmStatus
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.shadow.api.Shadow
import org.robolectric.shadows.ShadowSettings
import org.robolectric.shadows.ShadowWindowManagerImpl
import java.time.Duration
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The floating windows as the service shows them, over a simulated machine. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
@ConscryptMode(ConscryptMode.Mode.OFF) // the app ships Conscrypt for phones only
class HoverServiceTest {
    private lateinit var app: VosApp

    @Before
    fun setUp() {
        ShadowSettings.setCanDrawOverlays(true)
        app = RuntimeEnvironment.getApplication() as VosApp
        app.engine = FakeEngine(app.host)
    }

    private fun startWith(joystick: Boolean): ServiceController<HoverService> {
        val vm = VmConfig(
            "test", "Test", Catalog.MODERN, "a13gapps", preset = "balanced", res = "720×1600",
            root = false, xposed = false, gms = false, keepAlive = false, lastStatus = VmStatus.Running,
            spoof = SpoofProfile("Tokyo", 35.6812, 139.7671, joystick = joystick),
        )
        app.repo.vms.value.forEach { app.repo.remove(it.id) }
        app.repo.add(vm)
        runBlocking { app.engine.start(vm, null) }
        val service = Robolectric.buildService(HoverService::class.java, Intent()).create().startCommand(0, 1)
        passTime(300)
        return service
    }

    private fun passTime(ms: Long) = shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(ms))

    private fun windows(): List<View> =
        Shadow.extract<ShadowWindowManagerImpl>(app.getSystemService(WindowManager::class.java)).views

    private fun roots(v: View): List<RootForTest> =
        if (v is RootForTest) listOf(v)
        else (v as? ViewGroup)?.let { g -> (0 until g.childCount).flatMap { roots(g.getChildAt(it)) } }.orEmpty()

    private fun find(label: String): Pair<View, SemanticsNode>? = windows().firstNotNullOfOrNull { w ->
        roots(w).flatMap { it.semanticsOwner.getAllSemanticsNodes(mergingEnabled = true) }.firstOrNull { n ->
            n.config.getOrNull(SemanticsProperties.Text)?.any { it.text == label } == true ||
                n.config.getOrNull(SemanticsProperties.ContentDescription)?.contains(label) == true
        }?.let { w to it }
    }

    private fun click(label: String) {
        val (_, node) = assertNotNull(find(label), "$label is not on the screen")
        assertNotNull(node.config.getOrNull(SemanticsActions.OnClick), "$label has no click").action?.invoke()
        passTime(400)
    }

    private fun touch(w: View, action: Int, x: Float, y: Float) {
        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(now, now, action, x, y, 0)
        w.dispatchTouchEvent(ev)
        ev.recycle()
    }

    @Test
    fun everySidebarTabOpens() {
        val service = startWith(joystick = false)
        val edge = windows().single()
        touch(edge, MotionEvent.ACTION_DOWN, 10f, 40f)
        touch(edge, MotionEvent.ACTION_UP, 10f, 40f)
        passTime(500)
        for (tab in listOf("Location", "Apps", "Files", "System")) click(tab)
        click("Location")
        click("Map joystick")
        assertTrue(app.repo.get("test")!!.spoof.joystick)
        assertEquals(2, windows().size)
        service.destroy()
    }

    @Test
    fun holdingTheStickRightWalksThePinEast() {
        val service = startWith(joystick = true)
        val (window, node) = assertNotNull(find("Joystick"), "the joystick is not on the screen")
        val b = node.boundsInRoot
        assertTrue(b.width > 0, "the joystick has no size")
        touch(window, MotionEvent.ACTION_DOWN, b.right - 2, b.center.y)
        passTime(2_000)
        touch(window, MotionEvent.ACTION_UP, b.right - 2, b.center.y)
        passTime(100)
        val walked = app.repo.get("test")!!.spoof
        assertEquals(35.6812, walked.lat!!, 1e-6)
        // 2 seconds at 1.4 m/s is 2.8 m east.
        assertEquals(2.8 / (111_320.0 * Math.cos(Math.toRadians(35.6812))), walked.lng!! - 139.7671, 3e-6)
        assertEquals(SpoofProfile.CUSTOM_PIN, walked.place)

        passTime(2_000)
        assertEquals(walked, app.repo.get("test")!!.spoof, "the pin moved after letting go")
        click("Turn off joystick")
        assertEquals(1, windows().size)
        service.destroy()
    }
}
