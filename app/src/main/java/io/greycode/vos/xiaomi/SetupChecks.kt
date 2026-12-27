package io.greycode.vos.xiaomi

import android.app.ActivityManager
import android.app.AppOpsManager
import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import io.greycode.vos.host.DeviceCompat
import io.greycode.vos.host.HostInfo

/** Reads what the phone allows. null means the OEM gives no way to check, so the user confirms. */
class SetupChecks(private val context: Context) {

    private val isXiaomi: Boolean = HostInfo(context).oem == HostInfo.Oem.Xiaomi

    /** MIUI keeps autostart in a private app op (10008); ColorOS has no public check. */
    fun autostart(): Boolean? = miuiOp(10008)

    fun battery(): Boolean =
        context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

    fun popup(): Boolean = Settings.canDrawOverlays(context)

    /** Android Go phones never allow floating windows, so setup must not wait for them. */
    val popupAvailable: Boolean = !context.getSystemService(ActivityManager::class.java).isLowRamDevice

    /** Android before 12 has no child process limit to lift. */
    val processLimitExists: Boolean = DeviceCompat.hasProcessLimit(Build.VERSION.SDK_INT)

    /**
     * True when the limit is off: set by VOS's pairing or a PC (global setting), or by
     * "Disable child process restrictions" in Android 14+ Developer options (system property).
     */
    fun processLimitOff(): Boolean = !processLimitExists ||
        runCatching { Settings.Global.getString(context.contentResolver, PHANTOM_FLAG) }.getOrNull() == "false" ||
        HostInfo.prop("persist.sys.fflag.override.$PHANTOM_FLAG") == "false"

    private fun miuiOp(op: Int): Boolean? {
        if (!isXiaomi) return null
        return runCatching {
            val ops = context.getSystemService(AppOpsManager::class.java)
            val m = AppOpsManager::class.java.getMethod(
                "checkOpNoThrow", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType, String::class.java,
            )
            (m.invoke(ops, op, Process.myUid(), context.packageName) as Int) == AppOpsManager.MODE_ALLOWED
        }.getOrNull()
    }

    private companion object {
        const val PHANTOM_FLAG = "settings_enable_monitor_phantom_procs"
    }
}
