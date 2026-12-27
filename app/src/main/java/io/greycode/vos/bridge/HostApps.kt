package io.greycode.vos.bridge

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import androidx.core.graphics.drawable.toBitmap
import java.io.File
import java.util.zip.ZipFile

/** Installed user app on the host phone; [apks] is the base APK followed by split APKs. */
data class HostApp(val pkg: String, val name: String, val sizeBytes: Long, val apks: List<File>, val icon: Bitmap?)

object HostApps {
    fun list(context: Context): List<HostApp> {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return pm.queryIntentActivities(launcher, 0)
            .map { it.activityInfo.applicationInfo }
            .distinctBy { it.packageName }
            .filter { it.packageName != context.packageName && (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .map { ai ->
                val files = listOf(ai.sourceDir) + ai.splitSourceDirs.orEmpty()
                HostApp(
                    pkg = ai.packageName,
                    name = pm.getApplicationLabel(ai).toString(),
                    sizeBytes = files.sumOf { File(it).length() },
                    apks = files.map { File(it) },
                    icon = runCatching { pm.getApplicationIcon(ai).toBitmap(96, 96) }.getOrNull(),
                )
            }
            .sortedBy { it.name.lowercase() }
    }

    /**
     * Why an app can't run on a system with these CPU types, or null when it can. An app without
     * native code runs on all of them.
     */
    fun cpuMismatch(apks: List<File>, guestAbis: List<String>): String? {
        if (guestAbis.isEmpty()) return null
        val abis = apks.flatMap { f ->
            runCatching {
                ZipFile(f).use { z ->
                    z.entries().asSequence().map { it.name }.filter { it.startsWith("lib/") && it.endsWith(".so") }
                        .map { it.split('/')[1] }.toSet()
                }
            }.getOrDefault(emptySet())
        }.toSet()
        if (abis.isEmpty() || abis.any { it in guestAbis }) return null
        val app = if (abis.any { "64" in it }) "for ${abis.joinToString()} processors" else "32-bit only (${abis.joinToString()})"
        val guest = if (guestAbis.all { "64" in it }) "64-bit apps only" else "${guestAbis.joinToString()} apps only"
        return "This app is $app. This machine runs $guest."
    }
}
