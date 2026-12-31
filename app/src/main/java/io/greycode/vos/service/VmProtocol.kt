package io.greycode.vos.service

import android.os.Bundle
import io.greycode.vos.engine.VmState
import io.greycode.vos.vm.Health

/** Messages between the UI process (ServiceEngine) and a machine's process (VmService). */
object VmProtocol {
    // UI → service
    const val MSG_REGISTER = 1
    const val MSG_UNREGISTER = 2
    const val MSG_STOP = 3
    const val MSG_SURFACE = 4   // data: "surface" (Surface or absent), "w", "h"
    const val MSG_INPUT = 5     // data: "ev" (MotionEvent)
    const val MSG_KEY = 6       // arg1: keycode, arg2: 0=tap, 1=down, 2=up
    const val MSG_VISIBLE = 7   // arg1: 1 shown, 0 minimized
    /** A request with an answer: data "call" (id), "op" (OP_*), "files" (paths), "spoof" (JSON). */
    const val MSG_CALL = 8
    const val MSG_RESTART = 9

    // service → UI
    const val MSG_STATE = 10
    const val MSG_HEALTH = 11
    /** Answer to MSG_CALL: data "call", "ok", "text". */
    const val MSG_RESULT = 12
    /** Guest clipboard updated: data "text". */
    const val MSG_CLIPBOARD = 13
    /** A package was uninstalled inside the running guest: data "vmId", "pkg". */
    const val MSG_PKG_REMOVED = 14

    const val OP_INSTALL = "install"
    const val OP_SPOOF = "spoof"
    const val OP_SCREENSHOT = "screenshot"
    const val OP_HARDWARE = "hardware"
    /** Moves the simulated position: data "lat", "lng". */
    const val OP_MOVE = "move"
    const val OP_SYNC = "sync"
    const val OP_LIST_DIR = "list_dir"
    const val OP_PUSH_FILE = "push_file"
    const val OP_PULL_FILE = "pull_file"
    const val OP_CLIPBOARD = "clipboard"
    const val OP_LIST_APPS = "list_apps"
    const val OP_APP_ICON = "app_icon"
    const val OP_LAUNCH_APP = "launch_app"
    const val OP_GMS = "gms"
    const val OP_CLEAR_GMS = "clear_gms"
    const val OP_TOUCH_FP = "touch_fp"

    // Intents
    const val ACTION_START = "io.greycode.vos.action.START"
    const val ACTION_STOP = "io.greycode.vos.action.STOP"
    const val EXTRA_VM = "vm"           // VmConfig JSON
    const val EXTRA_VM_ID = "vmId"
    const val EXTRA_GPU = "gpu"
    const val EXTRA_SETTINGS = "settings" // AppSettings JSON

    fun stateToBundle(s: VmState) = Bundle().apply {
        when (s) {
            VmState.Stopped -> putString("kind", "stopped")
            VmState.Running -> putString("kind", "running")
            is VmState.Killed -> putString("kind", "killed")
            is VmState.Failed -> {
                putString("kind", "failed")
                putString("message", s.message)
                putString("logs", s.logsDir)
                putStringArrayList("log", ArrayList(s.log.takeLast(60)))
            }
            is VmState.Booting -> {
                putString("kind", "booting")
                putFloat("pct", s.pct)
                putStringArrayList("log", ArrayList(s.log.takeLast(60)))
                putBoolean("hasFrame", s.hasFrame)
            }
        }
    }

    fun bundleToState(b: Bundle): VmState = when (b.getString("kind")) {
        "running" -> VmState.Running
        "booting" -> {
            val log = b.getStringArrayList("log").orEmpty()
            VmState.Booting(b.getFloat("pct"), log.lastOrNull().orEmpty(), log, b.getBoolean("hasFrame", false))
        }
        "killed" -> VmState.Killed(null)
        "failed" -> VmState.Failed(b.getString("message").orEmpty(), b.getString("logs"), b.getStringArrayList("log").orEmpty())
        else -> VmState.Stopped
    }

    fun healthToBundle(h: Health) = Bundle().apply {
        putInt("fps", h.fps)
        putInt("temp", h.tempC)
        putLong("ram", h.ramBytes)
        putBoolean("throttled", h.throttled)
        putFloat("cpuPct", h.cpuPct)
        putInt("socTemp", h.socTempC)
        putFloat("watts", h.watts)
        putLong("downBps", h.downBps)
        putLong("upBps", h.upBps)
    }

    fun bundleToHealth(b: Bundle) = Health(
        fps = b.getInt("fps"),
        tempC = b.getInt("temp"),
        ramBytes = b.getLong("ram"),
        throttled = b.getBoolean("throttled"),
        cpuPct = b.getFloat("cpuPct", -1f),
        socTempC = b.getInt("socTemp", 0),
        watts = b.getFloat("watts", 0f),
        downBps = b.getLong("downBps", 0L),
        upBps = b.getLong("upBps", 0L),
    )
}
