package io.greycode.vos.xiaomi

import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import io.greycode.vos.host.HostInfo

/**
 * OEM deep links (Xiaomi, OPPO/OnePlus/realme, Samsung, vivo, Huawei/Honor, Tecno/Infinix, ASUS).
 * Each one falls back to the app details screen when an OEM update moves activities around.
 */
object XiaomiIntents {

    /** Auto-launch / Autostart management */
    fun autostart(context: Context, oem: HostInfo.Oem = HostInfo(context).oem) = when (oem) {
        HostInfo.Oem.Xiaomi -> launch(
            context,
            Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")),
        )
        HostInfo.Oem.ColorOS -> launch(
            context,
            Intent("com.oplus.battery.permission.startup.StartupAppListActivity"),
            Intent().setComponent(ComponentName("com.oplus.battery", "com.oplus.startupapp.view.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity")),
            Intent().setComponent(ComponentName("com.oppo.safe", "com.oppo.safe.permission.startup.StartupAppListActivity")),
        )
        HostInfo.Oem.Samsung -> launch(
            context,
            component("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.usage.CheckableAppListActivity"),
            component("com.samsung.android.lool", "com.samsung.android.sm.battery.ui.BatteryActivity"),
            component("com.samsung.android.lool", "com.samsung.android.sm.ui.battery.BatteryActivity"),
            component("com.samsung.android.sm_cn", "com.samsung.android.sm.ui.battery.BatteryActivity"),
        )
        HostInfo.Oem.Vivo -> launch(
            context,
            component("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
            component("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
        )
        HostInfo.Oem.Huawei -> launch(
            context,
            component("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            component("com.huawei.systemmanager", "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity"),
            component("com.huawei.systemmanager", "com.huawei.systemmanager.optimize.process.ProtectActivity"),
        )
        HostInfo.Oem.Transsion -> launch(
            context,
            component("com.transsion.phonemaster", "com.cyin.himgr.autostart.AutoStartActivity"),
        )
        HostInfo.Oem.Asus -> launch(
            context,
            component("com.asus.mobilemanager", "com.asus.mobilemanager.autostart.AutoStartActivity"),
            component("com.asus.mobilemanager", "com.asus.mobilemanager.powersaver.PowerSaverSettings"),
        )
        // OnePlus phones on OxygenOS 11 and older; every other phone goes to app details
        HostInfo.Oem.Other -> launch(
            context,
            component("com.oneplus.security", "com.oneplus.security.chainlaunch.view.ChainLaunchAppListActivity"),
        )
    }

    private fun component(pkg: String, activity: String) = Intent().setComponent(ComponentName(pkg, activity))

    /** Battery optimization / background activity allowance */
    @SuppressLint("BatteryLife")
    fun battery(context: Context, oem: HostInfo.Oem = HostInfo(context).oem) = when (oem) {
        HostInfo.Oem.Xiaomi -> launch(
            context,
            Intent().setComponent(ComponentName("com.miui.powerkeeper", "com.miui.powerkeeper.ui.HiddenAppsConfigActivity"))
                .putExtra("package_name", context.packageName)
                .putExtra("package_label", "VOS"),
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + context.packageName)),
        )
        else -> launch(
            context,
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + context.packageName)),
            Intent("oplus.intent.action.power_control"),
        )
    }

    /** Floating / overlay permission */
    fun popup(context: Context, oem: HostInfo.Oem = HostInfo(context).oem) = when (oem) {
        HostInfo.Oem.Xiaomi -> launch(
            context,
            Intent("miui.intent.action.APP_PERM_EDITOR")
                .setClassName("com.miui.securitycenter", "com.miui.permcenter.permissions.PermissionsEditorActivity")
                .putExtra("extra_pkgname", context.packageName),
            Intent("miui.intent.action.APP_PERM_EDITOR").putExtra("extra_pkgname", context.packageName),
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName)),
        )
        HostInfo.Oem.ColorOS -> launch(
            context,
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName)),
            Intent().setComponent(ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.floatwindow.FloatWindowListActivity")),
            Intent().setComponent(ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.floatwindow.FloatWindowListActivity")),
        )
        else -> launch(
            context,
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:" + context.packageName)),
        )
    }

    /** Developer options › Wireless debugging (highlighted where the Settings app supports it). */
    fun wirelessDebugging(context: Context) = launch(
        context,
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
            .putExtra(":settings:show_fragment_args", android.os.Bundle().apply { putString(":settings:fragment_args_key", "toggle_adb_wireless") }),
        Intent(Settings.ACTION_DEVICE_INFO_SETTINGS), // developer options are off: tap OS version 7 times
    )

    fun appDetails(context: Context) = launch(context)

    /** Tries each intent in order, then the app details screen. Returns false only if nothing opened. */
    private fun launch(context: Context, vararg intents: Intent): Boolean {
        for (i in intents.toList() + appDetailsIntent(context)) {
            try {
                context.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                return true
            } catch (_: ActivityNotFoundException) {
            } catch (_: SecurityException) {
            }
        }
        return false
    }

    private fun appDetailsIntent(context: Context) =
        Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
}
