package io.greycode.vos.overlay

import android.app.Application
import android.content.Context
import android.os.Looper
import android.view.WindowManager
import android.widget.FrameLayout
import androidx.compose.ui.platform.ComposeView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.greycode.vos.ui.components.LocationMapCard
import io.greycode.vos.ui.theme.VosTheme
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import kotlin.test.assertTrue

/** The floating sidebar draws in a window that belongs to a service, with no activity behind it. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = Application::class)
@ConscryptMode(ConscryptMode.Mode.OFF) // the app ships Conscrypt for phones only
class OverlayMapTest {
    private class Owner : SavedStateRegistryOwner {
        private val registry = LifecycleRegistry(this)
        private val saved = SavedStateRegistryController.create(this)
        override val lifecycle: Lifecycle get() = registry
        override val savedStateRegistry: SavedStateRegistry get() = saved.savedStateRegistry

        init {
            saved.performRestore(null)
            registry.currentState = Lifecycle.State.RESUMED
        }
    }

    @Test
    fun mapOpensInAWindowWithoutAnActivity() {
        val context: Context = RuntimeEnvironment.getApplication()
        val owner = Owner()
        val content = ComposeView(context).apply {
            setContent {
                VosTheme { LocationMapCard("Tokyo", "35.6812, 139.7671", 35.6812, 139.7671) { _, _, _ -> } }
            }
        }
        val host = FrameLayout(context).apply {
            setViewTreeLifecycleOwner(owner)
            setViewTreeSavedStateRegistryOwner(owner)
            addView(content)
        }
        context.getSystemService(WindowManager::class.java).addView(
            host,
            WindowManager.LayoutParams(720, 1280, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, 0, 0),
        )
        shadowOf(Looper.getMainLooper()).idle()
        assertTrue(content.childCount > 0, "the map was not drawn")
    }
}
