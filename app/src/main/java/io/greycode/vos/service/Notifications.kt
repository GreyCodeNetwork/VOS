package io.greycode.vos.service

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.core.app.NotificationCompat
import io.greycode.vos.MainActivity
import io.greycode.vos.R
import io.greycode.vos.bridge.LauncherShortcuts
import io.greycode.vos.vm.GuestNotificationEvent

object Notifications {
    const val CHANNEL_MACHINES = "machines"
    const val CHANNEL_SETUP = "setup"
    const val CHANNEL_GUEST_APPS = "guest_apps"
    const val EXTRA_OPEN_VM = "openVm"
    const val EXTRA_LAUNCH_PKG = "launchPkg"
    const val EXTRA_MINIMIZE_VM = "minimizeVm"
    private const val GUEST_NOTIF_BASE = 10_000

    fun ensureChannels(context: Context) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_MACHINES, "Running machines", NotificationManager.IMPORTANCE_LOW).apply {
                description = "Shown while a machine runs, with a Stop button"
                setShowBadge(false)
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_SETUP, "Phone setup", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Wireless debugging pairing code"
            }
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_GUEST_APPS, "VM app notifications", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "Notifications pushed from selected apps running inside virtual machines"
                setShowBadge(true)
            }
        )
    }

    private fun guestNotificationId(vmId: String, key: String): Int {
        val raw = (vmId + "\u0000" + key).hashCode() and 0x0FFFFFFF
        return GUEST_NOTIF_BASE + raw
    }

    fun postGuestNotification(context: Context, vmId: String, vmName: String, event: GuestNotificationEvent) {
        ensureChannels(context)
        val nm = context.getSystemService(NotificationManager::class.java)
        val nid = guestNotificationId(vmId, event.key)
        val open = PendingIntent.getActivity(
            context, nid,
            Intent(context, MainActivity::class.java)
                .putExtra(EXTRA_OPEN_VM, vmId)
                .putExtra(EXTRA_LAUNCH_PKG, event.pkg)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val cachedIcon = LauncherShortcuts.loadCachedIcon(context, vmId, event.pkg)
        val decodedIcon = if (cachedIcon == null && !event.iconPng.isNullOrEmpty()) {
            runCatching {
                val bytes = Base64.decode(event.iconPng, Base64.DEFAULT)
                LauncherShortcuts.saveCachedIcon(context, vmId, event.pkg, bytes)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        } else null
        val appBitmap = cachedIcon ?: decodedIcon
        val largeIcon = appBitmap?.let { LauncherShortcuts.badgeIcon(context, it, event.appName.ifBlank { event.pkg }, 128) }
        val appLabel = event.appName.ifBlank { event.pkg }
        val builder = NotificationCompat.Builder(context, CHANNEL_GUEST_APPS)
            .setSmallIcon(R.drawable.ic_stat_vos)
            .setContentTitle(event.title.ifBlank { appLabel })
            .setContentText(event.text)
            .setSubText(listOf(appLabel, vmName, event.subText).filter { it.isNotBlank() }.joinToString(" · "))
            .setWhen(if (event.whenMs > 0) event.whenMs else System.currentTimeMillis())
            .setShowWhen(true)
            .setOngoing(event.ongoing)
            .setAutoCancel(!event.ongoing)
            .setGroup("vos_guest_$vmId")
            .setContentIntent(open)
        if (event.text.length > 48) {
            builder.setStyle(NotificationCompat.BigTextStyle().bigText(event.text))
        }
        if (largeIcon != null) {
            builder.setLargeIcon(largeIcon)
        }
        nm.notify(nid, builder.build())
    }

    fun cancelGuestNotification(context: Context, vmId: String, key: String) {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.cancel(guestNotificationId(vmId, key))
    }

    /** Ongoing "Main · Running · Stop" notification for one machine. */
    fun machine(context: Context, slot: Int, vmId: String, name: String, status: String, serviceClass: Class<*>): android.app.Notification {
        val open = PendingIntent.getActivity(
            context, 100 + slot,
            Intent(context, MainActivity::class.java).putExtra(EXTRA_OPEN_VM, vmId)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val stop = PendingIntent.getService(
            context, 200 + slot,
            Intent(context, serviceClass).setAction(VmProtocol.ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_MACHINES)
            .setSmallIcon(R.drawable.ic_stat_vos)
            .setContentTitle(name)
            .setContentText(status)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, "Stop", stop)
            .build()
    }

    /** Low-priority ongoing notification for the floating hover overlay service. */
    fun hover(context: Context, vmName: String): android.app.Notification {
        val open = PendingIntent.getActivity(
            context, 99,
            Intent(context, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return NotificationCompat.Builder(context, CHANNEL_MACHINES)
            .setSmallIcon(R.drawable.ic_stat_vos)
            .setContentTitle("Hover tools active")
            .setContentText("$vmName running")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setContentIntent(open)
            .build()
    }
}
