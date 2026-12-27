package io.greycode.vos.host

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.GLES20

/** The GPU's own name from its GLES driver ("Mali-G715", "Adreno (TM) 740"), through a 1x1 offscreen surface. */
internal fun glRendererName(): String? = runCatching {
    // The display is shared with the UI toolkit, so it is never terminated here.
    val display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    val version = IntArray(2)
    if (!EGL14.eglInitialize(display, version, 0, version, 1)) return null
    val configs = arrayOfNulls<EGLConfig>(1)
    val count = IntArray(1)
    val attrs = intArrayOf(
        EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
        EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE,
    )
    if (!EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, count, 0) || count[0] == 0) return null
    val context = EGL14.eglCreateContext(
        display, configs[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0,
    )
    val surface = EGL14.eglCreatePbufferSurface(
        display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0,
    )
    try {
        if (EGL14.eglMakeCurrent(display, surface, surface, context)) GLES20.glGetString(GLES20.GL_RENDERER) else null
    } finally {
        EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
        if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface)
        if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
    }
}.getOrNull()?.replace("(TM) ", "")?.trim()?.ifBlank { null }
