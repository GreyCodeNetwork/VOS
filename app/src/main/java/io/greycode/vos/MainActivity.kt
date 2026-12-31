package io.greycode.vos

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import io.greycode.vos.service.Notifications
import io.greycode.vos.ui.AppViewModel
import io.greycode.vos.ui.VosRoot
import io.greycode.vos.ui.theme.VosTheme

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)
        preferHighRefreshRate()
        if (savedInstanceState == null) handle(intent)
        setContent {
            VosTheme { VosRoot(vm) }
        }
    }

    /** Ask ColorOS / LTPO compositors not to pin VOS to 60 Hz when higher modes exist. */
    private fun preferHighRefreshRate() {
        val d = if (Build.VERSION.SDK_INT >= 30) display else @Suppress("DEPRECATION") windowManager.defaultDisplay
        val cur = d?.mode ?: return
        val best = d.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .maxByOrNull { it.refreshRate } ?: return
        if (best.modeId != cur.modeId) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
        }
    }

    override fun onResume() {
        super.onResume()
        (application as? VosApp)?.syncHover()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) vm.syncHostClipboard()
    }

    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (vm.handleHostKey(event)) return true
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    /** A tap on a machine notification, floating sidebar action, or pinned guest app shortcut. */
    private fun handle(intent: Intent?) {
        val vmId = intent?.getStringExtra(Notifications.EXTRA_OPEN_VM) ?: return
        if (intent.getBooleanExtra(Notifications.EXTRA_MINIMIZE_VM, false)) {
            vm.requestMinimize(vmId)
            return
        }
        val pkg = intent.getStringExtra(Notifications.EXTRA_LAUNCH_PKG)
        vm.openFromIntent(vmId, pkg)
    }
}
