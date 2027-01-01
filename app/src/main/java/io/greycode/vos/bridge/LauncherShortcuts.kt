package io.greycode.vos.bridge

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RectF
import android.graphics.drawable.Drawable
import androidx.core.content.ContextCompat
import androidx.core.content.pm.ShortcutInfoCompat
import androidx.core.content.pm.ShortcutManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.greycode.vos.MainActivity
import io.greycode.vos.R
import io.greycode.vos.service.Notifications
import java.io.File

/**
 * Manages cached guest app icons, composited VM-badged launcher icons, and host pinned shortcuts.
 */
object LauncherShortcuts {
    private const val SHORTCUT_PREFIX = "vos_app_"
    private const val ICON_PX = 192

    fun iconCacheDir(context: Context, vmId: String): File =
        File(context.filesDir, "vms/$vmId/app_icons").also { it.mkdirs() }

    fun iconFile(context: Context, vmId: String, pkg: String): File {
        val safe = pkg.replace(Regex("[^A-Za-z0-9._-]"), "_")
        return File(iconCacheDir(context, vmId), "$safe.png")
    }

    fun loadCachedIcon(context: Context, vmId: String, pkg: String): Bitmap? {
        val f = iconFile(context, vmId, pkg)
        if (!f.isFile || f.length() == 0L) return null
        return runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull()
    }

    fun saveCachedIcon(context: Context, vmId: String, pkg: String, pngBytes: ByteArray): File {
        val f = iconFile(context, vmId, pkg)
        f.parentFile?.mkdirs()
        f.writeBytes(pngBytes)
        return f
    }

    fun canPin(context: Context): Boolean = ShortcutManagerCompat.isRequestPinShortcutSupported(context)

    fun shortcutId(vmId: String, pkg: String): String = "$SHORTCUT_PREFIX${vmId}_$pkg"

    /**
     * Renders a guest app icon WITHOUT the host VOS badge (used for dynamic mini stub APK
     * shortcuts in the host app drawer). Falls back to a clean letter tile if [appIcon] is null.
     */
    fun unbadgedIconBitmap(appIcon: Bitmap?, label: String = "", sizePx: Int = ICON_PX): Bitmap {
        val target = sizePx.coerceAtLeast(32)
        if (appIcon == null) return fallbackAppBitmap(label, target)
        if (appIcon.width == target && appIcon.height == target && appIcon.config == Bitmap.Config.ARGB_8888) {
            return appIcon.copy(Bitmap.Config.ARGB_8888, false)
        }
        return Bitmap.createScaledBitmap(appIcon, target, target, true)
    }

    fun unbadgedIconPng(appIcon: Bitmap?, label: String = "", sizePx: Int = ICON_PX): ByteArray {
        val bmp = unbadgedIconBitmap(appIcon, label, sizePx)
        val out = java.io.ByteArrayOutputStream(8192)
        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
        bmp.recycle()
        return out.toByteArray()
    }

    /**
     * Composites a guest app icon with the host VM (VOS) app logo badged on the bottom-right side.
     * Falls back to a clean letter/Android glyph if [appIcon] is null.
     */
    fun badgeIcon(context: Context, appIcon: Bitmap?, label: String = "", sizePx: Int = ICON_PX): Bitmap {
        val out = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val s = sizePx.toFloat()

        // Main guest app icon inset slightly so the side VM badge sits clearly without cramping
        val mainPad = s * 0.04f
        val mainSize = s * 0.84f
        val mainRect = RectF(mainPad, mainPad, mainPad + mainSize, mainPad + mainSize)
        val corner = mainSize * 0.23f

        val baseBitmap = appIcon ?: fallbackAppBitmap(label, mainSize.toInt().coerceAtLeast(32))
        val scaledMain = Bitmap.createScaledBitmap(
            baseBitmap,
            mainSize.toInt().coerceAtLeast(1),
            mainSize.toInt().coerceAtLeast(1),
            true,
        )
        val clipPath = Path().apply { addRoundRect(mainRect, corner, corner, Path.Direction.CW) }
        val saveMain = canvas.save()
        canvas.clipPath(clipPath)
        canvas.drawBitmap(scaledMain, mainRect.left, mainRect.top, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        canvas.restoreToCount(saveMain)
        if (scaledMain !== baseBitmap) scaledMain.recycle()
        if (appIcon == null) baseBitmap.recycle()

        // VM app logo badge on the bottom-right side
        val badgeRadius = s * 0.21f
        val badgeCx = s - badgeRadius - s * 0.03f
        val badgeCy = s - badgeRadius - s * 0.03f
        val borderWidth = s * 0.032f

        // Subtle drop shadow + crisp white ring so the VM logo separates over any icon background
        val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(110, 0, 0, 0)
        }
        canvas.drawCircle(badgeCx, badgeCy + s * 0.015f, badgeRadius + borderWidth, shadowPaint)

        val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
        }
        canvas.drawCircle(badgeCx, badgeCy, badgeRadius + borderWidth, ringPaint)

        // Draw host VM launcher logo inside the circular badge
        val badgeBg = ContextCompat.getColor(context, R.color.vos_bg)
        val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = badgeBg }
        canvas.drawCircle(badgeCx, badgeCy, badgeRadius, bgPaint)

        val badgeSize = (badgeRadius * 2f).toInt().coerceAtLeast(1)
        val badgeBmp = renderVmLogoBadge(context, badgeSize)
        val badgeRect = RectF(
            badgeCx - badgeRadius,
            badgeCy - badgeRadius,
            badgeCx + badgeRadius,
            badgeCy + badgeRadius,
        )
        canvas.drawBitmap(badgeBmp, null, badgeRect, Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG))
        badgeBmp.recycle()

        return out
    }

    private fun renderVmLogoBadge(context: Context, sizePx: Int): Bitmap {
        val raw = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val c = Canvas(raw)
        ContextCompat.getDrawable(context, R.drawable.ic_launcher_background)?.let { bg ->
            bg.setBounds(0, 0, sizePx, sizePx)
            bg.draw(c)
        }
        val fg: Drawable? = ContextCompat.getDrawable(context, R.drawable.ic_launcher_foreground)
            ?: ContextCompat.getDrawable(context, R.drawable.ic_stat_vos)
        if (fg != null) {
            // Adaptive launcher foreground uses a 108dp canvas; zoom in so the mark fills the circular badge
            val pad = (-sizePx * 0.28f).toInt()
            fg.setBounds(pad, pad, sizePx - pad, sizePx - pad)
            fg.draw(c)
        }
        // Clip cleanly to a circle
        val masked = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val mc = Canvas(masked)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        val r = sizePx / 2f
        mc.drawCircle(r, r, r, paint)
        paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
        mc.drawBitmap(raw, 0f, 0f, paint)
        raw.recycle()
        return masked
    }

    private fun fallbackAppBitmap(label: String, sizePx: Int): Bitmap {
        val bmp = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.parseColor("#252B37"))
        val ch = label.trim().firstOrNull()?.uppercaseChar()?.toString() ?: "A"
        val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = sizePx * 0.48f
            isFakeBoldText = true
        }
        val y = sizePx / 2f - (p.descent() + p.ascent()) / 2f
        c.drawText(ch, sizePx / 2f, y, p)
        return bmp
    }

    fun pinAppShortcut(
        context: Context,
        vmId: String,
        vmName: String,
        pkg: String,
        label: String,
        appIcon: Bitmap?,
    ): Result<Unit> = runCatching {
        check(canPin(context)) { "This launcher does not support pinned shortcuts" }
        val badged = badgeIcon(context, appIcon, label)
        val launchIntent = Intent(context, MainActivity::class.java).apply {
            action = Intent.ACTION_VIEW
            putExtra(Notifications.EXTRA_OPEN_VM, vmId)
            putExtra(Notifications.EXTRA_LAUNCH_PKG, pkg)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val shortcut = ShortcutInfoCompat.Builder(context, shortcutId(vmId, pkg))
            .setShortLabel(label.ifBlank { pkg }.take(25))
            .setLongLabel("${label.ifBlank { pkg }} ($vmName)")
            .setIcon(IconCompat.createWithBitmap(badged))
            .setIntent(launchIntent)
            .build()
        val ok = ShortcutManagerCompat.requestPinShortcut(context, shortcut, null)
        check(ok) { "Could not request shortcut pin from launcher" }
    }

    fun removeShortcutsForVm(context: Context, vmId: String) {
        runCatching {
            val prefix = "$SHORTCUT_PREFIX${vmId}_"
            val pinned = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_PINNED)
                .map { it.id }
                .filter { it.startsWith(prefix) }
            if (pinned.isNotEmpty()) {
                ShortcutManagerCompat.disableShortcuts(context, pinned, "Machine removed")
            }
            val dynamic = ShortcutManagerCompat.getShortcuts(context, ShortcutManagerCompat.FLAG_MATCH_DYNAMIC)
                .map { it.id }
                .filter { it.startsWith(prefix) }
            if (dynamic.isNotEmpty()) {
                ShortcutManagerCompat.removeDynamicShortcuts(context, dynamic)
            }
            iconCacheDir(context, vmId).deleteRecursively()
        }
    }
}
