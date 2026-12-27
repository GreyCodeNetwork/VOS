package io.greycode.vos.host

import android.content.Context
import android.os.Build
import io.greycode.vos.BuildConfig
import java.io.File

/**
 * Remembers that machines only boot with software rendering on this phone. A file, because every
 * machine runs in its own process. A phone update or a new VOS version tries the GPU again.
 */
class GpuFallback(context: Context) {
    private val file = File(context.filesDir, "gpu-fallback")
    private val key = "${Build.FINGERPRINT}|${BuildConfig.VERSION_CODE}"

    val active: Boolean get() = runCatching { file.isFile && file.readText() == key }.getOrDefault(false)

    fun remember() {
        runCatching { file.writeText(key) }
    }

    fun clear() {
        file.delete()
    }
}
