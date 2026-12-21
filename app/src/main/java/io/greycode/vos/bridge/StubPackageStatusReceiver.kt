package io.greycode.vos.bridge

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build

/**
 * Receives PackageInstaller commit/uninstall status intents when ADB is unavailable
 * and HostStubManager falls back to the Android system Package Manager UI.
 */
class StubPackageStatusReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent == null) return
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runCatching { context.startActivity(confirm) }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                HostStubManager.refreshInstalledState(context)
            }
            else -> {
                val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                val pkg = intent.getStringExtra(EXTRA_STUB_PKG)
                android.util.Log.w(TAG, "PackageInstaller status=$status pkg=$pkg msg=$msg")
                HostStubManager.refreshInstalledState(context)
            }
        }
    }

    companion object {
        private const val TAG = "VosStubPkg"
        private const val EXTRA_STUB_PKG = "stub_pkg"

        fun pendingIntent(context: Context, requestCode: Int, action: String, stubPkg: String): PendingIntent {
            val i = Intent(context, StubPackageStatusReceiver::class.java)
                .setAction(action)
                .putExtra(EXTRA_STUB_PKG, stubPkg)
            val flags = if (Build.VERSION.SDK_INT >= 31) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            return PendingIntent.getBroadcast(context, requestCode, i, flags)
        }
    }
}
