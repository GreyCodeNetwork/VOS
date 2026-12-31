package io.greycode.vos.engine.modern

import android.content.res.AssetManager
import android.system.Os
import io.greycode.vos.bridge.SharedFolder
import io.greycode.vos.bridge.Spoof
import io.greycode.vos.vm.VmConfig
import java.io.File

/**
 * VOS's own system properties for a Modern (Android 13) guest, kept in a marked block at the
 * end of the guest's /product/etc/build.prop. The product partition loads last and Wayondroid's
 * prep step does not rewrite it, so the block survives boots and wins over earlier values.
 */
object GuestProps {
    private const val BEGIN = "# vos-begin"
    private const val END = "# vos-end"

    /** Android Go mode plus smaller app heaps and lighter app compilation. */
    private val LOW_MEMORY = listOf(
        "ro.config.low_ram=true",
        "dalvik.vm.heapstartsize=4m",
        "dalvik.vm.heapgrowthlimit=128m",
        "dalvik.vm.heapsize=256m",
        "dalvik.vm.heapminfree=512k",
        "dalvik.vm.heapmaxfree=8m",
        "dalvik.vm.dex2oat-threads=2",
        "dalvik.vm.boot-dex2oat-threads=2",
        "dalvik.vm.dex2oat-Xmx=256m",
        "ro.config.max_starting_bg=2",
    )

    /** Full-RAM mode for 12+ GB devices: disables low_ram throttling and restores ART compiler threads. */
    private val FULL_MEMORY = listOf(
        "ro.config.low_ram=false",
        "dalvik.vm.dex2oat-threads=4",
        "dalvik.vm.boot-dex2oat-threads=4",
        "dalvik.vm.dex2oat-Xmx=512m",
    )

    private val COMMON_RUNTIME_COMMANDS = listOf(
        listOf("device_config", "put", "activity_manager", "max_phantom_processes", "2147483647"),
        listOf("cmd", "notification", "allow_listener", "io.greycode.vos.guestbridge/io.greycode.vos.guestbridge.VosNotifService"),
        // Exempt VosBridge from Android 13 background-activity-launch blocks when opening pinned shortcuts.
        listOf("cmd", "appops", "set", "io.greycode.vos.guestbridge", "SYSTEM_ALERT_WINDOW", "allow"),
    )

    /** Run in the guest once it has booted (ActivityManager reads these live). */
    val RUNTIME_COMMANDS = listOf(
        listOf("device_config", "put", "activity_manager", "max_cached_processes", "8"),
    ) + COMMON_RUNTIME_COMMANDS

    /** Restores normal cached-process capacity when Low memory mode is off. */
    val FULL_RUNTIME_COMMANDS = listOf(
        listOf("device_config", "put", "activity_manager", "max_cached_processes", "32"),
    ) + COMMON_RUNTIME_COMMANDS

    /**
     * Applied when the guest lock screen is ON (default): keeps the real lock screen enabled,
     * turns off container-broken AOD/Doze/wake-gesture loops, clears stray policy_control flags
     * that hide the status bar, and restarts SystemUI ONLY when provisioning or locksettings state
     * actually changed so Keyguard and the status bar stay in sync (fixes the "locked but usable
     * with hidden status bar" desync on Android 10–17 guests).
     */
    const val LOCKSCREEN_STABILITY_SHELL =
        "changed=0; " +
            "if [ \"${'$'}(settings get global device_provisioned)\" != \"1\" ] || [ \"${'$'}(settings get secure user_setup_complete)\" != \"1\" ]; then " +
            "settings put global device_provisioned 1; settings put secure user_setup_complete 1; changed=1; fi; " +
            "if [ \"${'$'}(settings get secure lockscreen.disabled)\" != \"0\" ] || [ \"${'$'}(locksettings get-disabled 2>/dev/null)\" = \"true\" ]; then " +
            "locksettings set-disabled false >/dev/null 2>&1; settings put secure lockscreen.disabled 0; changed=1; fi; " +
            "settings delete global policy_control >/dev/null 2>&1; " +
            "settings put secure doze_always_on 0; " +
            "settings put secure doze_enabled 0; " +
            "settings put secure doze_pulse_on_pick_up 0; " +
            "settings put secure doze_pulse_on_double_tap 0; " +
            "settings put secure doze_pulse_on_long_press 0; " +
            "settings put secure wake_gesture_enabled 0; " +
            "settings put secure lock_screen_show_notifications 1; " +
            "if [ \"${'$'}changed\" = \"1\" ]; then " +
            "cmd statusbar collapse >/dev/null 2>&1; " +
            "pkill -f com.android.systemui >/dev/null 2>&1; fi; true"

    /** Applied only if the user explicitly turns on "Disable guest lock screen" in Settings. */
    const val LOCKSCREEN_OFF_SHELL =
        "changed=0; " +
            "if [ \"${'$'}(settings get secure lockscreen.disabled)\" != \"1\" ] || [ \"${'$'}(locksettings get-disabled 2>/dev/null)\" != \"true\" ]; then " +
            "locksettings set-disabled true >/dev/null 2>&1; settings put secure lockscreen.disabled 1; changed=1; fi; " +
            "settings delete global policy_control >/dev/null 2>&1; " +
            "settings put secure lock_screen_lock_after_timeout 0; " +
            "settings put system screen_off_timeout 2147483647; " +
            "settings put global stay_on_while_plugged_in 7; " +
            "svc power stayon true >/dev/null 2>&1; " +
            "wm dismiss-keyguard >/dev/null 2>&1; " +
            "if [ \"${'$'}changed\" = \"1\" ]; then " +
            "cmd statusbar collapse >/dev/null 2>&1; " +
            "pkill -f com.android.systemui >/dev/null 2>&1; fi; true"

    /** Google Services / GApps packages toggled by the machine's "Google services" switch (disabled, never removed). */
    val GMS_PACKAGES = listOf(
        "com.google.android.gms",
        "com.google.android.gsf",
        "com.google.android.gsf.login",
        "com.android.vending",
        "com.google.android.backuptransport",
        "com.google.android.partnersetup",
        "com.google.android.onetimeinitializer",
        "com.google.android.feedback",
        "com.google.android.configupdater",
        "com.google.android.gms.location.history",
        "com.google.android.syncadapters.contacts",
        "com.google.android.syncadapters.calendar",
        "com.google.android.googlequicksearchbox",
        "com.google.android.setupwizard",
        "com.google.android.apps.wellbeing",
        "com.google.android.apps.restore",
        "com.google.android.projection.gearhead",
        "com.google.android.tts",
    )

    /**
     * Run once per machine version after boot, so user edits in the guest stick.
     * Bumping [TUNED_VERSION] re-runs [TUNE_SHELL] on existing machines.
     */
    const val TUNED_VERSION = "1"
    val TUNE_SHELL: String = listOf(
        // "VOS 13", unless the user renamed the machine already
        "case \"${'$'}(settings get global device_name)\" in null|*[Ww]ay[Dd]roid*|\"${'$'}(getprop ro.product.model)\") " +
            "settings put global device_name \"VOS ${'$'}(getprop ro.build.version.release)\";; esac",
        // Suppress LineageOS first-start contributors / trust hint
        "pm disable org.lineageos.lineageparts/org.lineageos.lineageparts.contributors.ContributorsCloudFragment >/dev/null 2>&1",
        "settings --lineage put system trust_interface_hinted 1 >/dev/null 2>&1",
        // Default user name in Settings
        "case ${'$'}(getprop ro.build.version.sdk) in 29) service call user 12 i32 0 s16 VOS;; " +
            "33) service call user 13 i32 0 s16 VOS;; *) pm rename-user 0 VOS;; esac >/dev/null 2>&1",
        // Straight to the home screen until the user sets a lock (controlled by disableGuestLockscreen in ModernEngine)
        // Mark setup complete so Home works immediately even on ROMs without a setup wizard
        "settings put secure user_setup_complete 1",
        "settings put global device_provisioned 1",
        // Stop Google Play Services from polling for OS OTA updates (can spin ~60x/s on Android 10)
        "am broadcast -a com.google.gservices.intent.action.GSERVICES_OVERRIDE " +
            "-n 'com.google.android.gsf/.gservices.GservicesProvider\$OverrideReceiver' --es update_url '' >/dev/null 2>&1",
        // Android 10 Play Services spams open Wi-Fi network rating logs (>1 CPU core); -1 disables it
        "[ \"${'$'}(getprop ro.build.version.sdk)\" != 29 ] || { settings put global network_recommendations_enabled -1; " +
            "kill ${'$'}(pidof com.google.android.gms.persistent); } >/dev/null 2>&1",
        // Wait for Settings to flush before marking tuned
        "sleep 4; [ \"${'$'}(settings get global device_provisioned)${'$'}(settings get secure user_setup_complete)\" = 11 ]",
    ).joinToString("; ")

    /** Run only on a machine's very first tuned boot so later user tweaks stick. */
    val FIRST_BOOT_SHELL: String = (
        listOf("window_animation_scale", "transition_animation_scale", "animator_duration_scale")
            .map { "settings put global $it 0.5" } +
            listOf(
                "org.lineageos.updater",
                "org.lineageos.recorder",
                "org.lineageos.etar",
                "org.lineageos.eleven",
                "com.android.egg",
                "com.android.traceur",
                "com.android.dreams.basic",
                "com.android.dreams.phototable",
                "com.android.wallpaper.livepicker",
                "com.android.bips",
                "com.android.bookmarkprovider",
                "com.android.emergency",
            ).map { "pm disable-user --user 0 $it >/dev/null 2>&1" } +
            TUNE_SHELL
        ).joinToString("; ")

    /** One-time background dexopt pass run shortly after boot so apps stop starting interpreted. */
    const val COMPILE = "cmd package bg-dexopt-job"

    fun release(sdk: Int) = when (sdk) { 29 -> "10"; 30 -> "11"; 31, 32 -> "12"; 34 -> "14"; 35 -> "15"; 36 -> "16"; 37 -> "17"; else -> "13" }

    /**
     * The machine's overlay, applied before every boot (the first one included) by VOS's build
     * of the rootless helper (scripts/patch_helper.py):
     * - vos.prop: system properties (low memory mode, the ROM's tuning, spoofing)
     * - vos.remove: guest paths to delete (bloat apps; su when root is off)
     * - vos.files/: files copied into the guest with their modes (su, nb-runas)
     * - vos.shared: the phone folder mounted at the guest's /sdcard/Host
     */
    fun writeOverlay(
        guest: File, rom: io.greycode.vos.vm.Catalog.Rom, lowMemory: Boolean, vm: VmConfig, libDir: String,
        assets: android.content.res.AssetManager, skiaVulkan: Boolean = false, hostSim: Spoof.SimInfo? = null,
        adbPort: Int = 5556, adbPublicKeyLine: String? = null, cameras: String = "",
        vectorDir: File? = null, disableLockscreen: Boolean = false,
    ) {
        guest.mkdirs()
        val xposed = vm.xposed
        // Prefer Vector v2.2 on ALL Android versions (10, 13, 16, 17). Fall back to legacy
        // LSPosed only on API 33 if Vector could not be downloaded/cached.
        val xposedVector = xposed && vectorDir != null
        val xposedLegacy = xposed && !xposedVector && rom.sdk == 33
        val extra = if (skiaVulkan) {
            listOf("debug.hwui.renderer=skiavk")
        } else {
            // GLES RenderEngine avoids SkiaGL's per-frame EGLImage/VkImageView churn over ANGLE.
            listOf("debug.renderengine.backend=gles")
        }
        val hwProps = listOf(
            "ro.vos.vm_id=${vm.id}",
            "ro.vos.hw_socket=vos-hw-${vm.id}",
            "ro.vos.adb_port=$adbPort",
            "service.adb.tcp.port=$adbPort",
            "persist.adb.tcp.port=$adbPort",
            "ro.adb.secure=0",
            "persist.sys.usb.config=adb",
            "ro.radio.noril=no",
            "ro.boot.qemu.wifi=1",
            "telephony.lteOnGsmDevice=1",
            "media.settings.xml=/system/etc/media_profiles.xml",
            "debug.stagefright.c2inputsurface=-1",
            "ro.setupwizard.rotation_locked=false",
            "persist.vos.sim.mode=${vm.hardware.simMode}",
            "persist.vos.camera.mode=${vm.hardware.cameraMode}",
            "persist.vos.wifi.mode=${vm.hardware.wifiMode}",
            "persist.vos.ethernet.enabled=${vm.hardware.ethernetEnabled}",
            "persist.vos.location.mode=${vm.hardware.locationMode}",
            "persist.vos.sensors.mode=${vm.hardware.sensorMode}",
            "persist.vos.biometrics.mode=${vm.hardware.biometricsMode}",
        )
        val xposedProps = if (xposed) listOf("dalvik.vm.dex2oat-flags=--inline-max-code-units=0") else emptyList()
        val lockscreenProps = if (disableLockscreen) listOf("ro.lockscreen.disable.default=true") else emptyList()
        val serialProps = Spoof.serial(vm.id, vm.spoof).let { listOf("ro.serialno=$it", "ro.boot.serialno=$it") }
        val props = (if (lowMemory) LOW_MEMORY else FULL_MEMORY) + rom.props + Spoof.bootProps(vm.spoof, hostSim) + serialProps + hwProps + xposedProps + lockscreenProps + extra
        File(guest, "vos.prop").writeText(props.joinToString(NL, postfix = NL))
        val remove = rom.remove +
            LEGACY_NESTBOX_PATHS +
            "/system/product/overlay/VosConnectivityOverlay.apk" +
            "/system/app/LSPosedManager" +
            (if (vm.root) emptyList() else listOf(SU, ROOT_APP)) +
            (when {
                xposedLegacy -> VECTOR_LSPOSED_PATHS
                xposedVector -> LEGACY_LSPOSED_PATHS
                else -> LSPOSED_PATHS
            }) +
            (if (rom.sdk >= 34) HIDL_RIL_PATHS else AIDL_RIL_PATHS) +
            replacedHals(rom.sdk)
        File(guest, "vos.remove").writeText(remove.joinToString(NL, postfix = NL))
        // Left by the removed Android 10 port
        File(guest, "vos.compat-q").delete()

        val files = File(guest, "vos.files")
        files.deleteRecursively()
        // assets/guest/common/ holds shared hardware bridge daemons; assets/guest/<rom id>/ can override them
        if (assets.list("guest/common").orEmpty().isNotEmpty()) copyAssetTree(assets, "guest/common", files)
        if (assets.list("guest/${rom.id}").orEmpty().isNotEmpty()) copyAssetTree(assets, "guest/${rom.id}", files)
        if (rom.sdk >= 33) {
            // For the camera driver: what this phone has (0644 so non-root daemons can read it too)
            File(files, "system/etc/vos-cameras").apply {
                parentFile?.mkdirs()
                writeText(cameras)
                Os.chmod(path, 0b110_100_100)
            }
            if (rom.sdk >= 34) {
                // Android 14+ dropped HIDL IRadio < 1.4; use AIDL v4 vos-rild-aidl.
                for (p in HIDL_RIL_PATHS) File(files, p.removePrefix("/")).delete()
                val halsRc = File(files, "vendor/etc/init/init.vos-hals.rc")
                if (halsRc.isFile) {
                    halsRc.writeText(halsRc.readText().replace("/vendor/bin/vos-rild", "/vendor/bin/vos-rild-aidl"))
                    Os.chmod(halsRc.path, 0b110_100_100)
                }
            } else {
                for (p in AIDL_RIL_PATHS) File(files, p.removePrefix("/")).delete()
            }
        } else {
            // Keep HIDL RIL (vos-rild) and vos-hwd on Android 10 (API 29); remove AIDL-only HALs.
            for (p in AIDL_RIL_PATHS) File(files, p.removePrefix("/")).delete()
            for (f in AIDL_ONLY_HALS) File(files, f).delete()
            for (f in CAMERA_DRIVER) File(files, f).delete()
            File(files, "vendor/etc/init/init.vos-hals.rc").apply {
                parentFile?.mkdirs()
                writeText(LEGACY_HALS_RC)
                Os.chmod(path, 0b110_100_100)
            }
        }
        // Android 17 plays no video or sound without it (never opened, only looked for)
        if (rom.sdk >= 37) File(files, "dev/ion").apply { parentFile?.mkdirs() }.writeText("")
        ensureSimApn(File(files, "system/etc/apns-conf.xml"), Spoof.resolvedSim(vm.spoof, hostSim))
        stageGuestAdbFiles(files, adbPort, adbPublicKeyLine)
        if (xposedLegacy) stageGuestLsposedFiles(assets, libDir, files)
        if (xposedVector) stageGuestVectorFiles(vectorDir!!, libDir, files, rom.sdk)
        // Force TelephonyProvider.onCreate() to verify apns-conf.xml checksum against telephony.db on boot.
        File(guest, "rootless/data/user_de/0/com.android.providers.telephony/shared_prefs/build-id.xml").delete()
        if (!vm.root) File(files, ROOT_APP.removePrefix("/")).deleteRecursively()
        val nbsu = File(libDir, "libnbsu.so")
        if (nbsu.isFile) {
            // nb-runas lets VOS's own root commands run as another user (location as shell).
            install(nbsu, File(files, "system/bin/nb-runas"), 0b111_101_101)          // 0755
            // tawcroot honours the setuid bit: su makes its caller root inside the guest only.
            if (vm.root) install(nbsu, File(files, SU.removePrefix("/")), 0b100_111_101_101) // 04755
        }

        val shared = File(guest, "vos.shared")
        if (vm.shared) {
            val host = SharedFolder.hostDir()
            if (host.isDirectory || host.mkdirs()) shared.writeText(host.absolutePath + NL) else shared.delete()
        } else shared.delete()
    }

    private fun stageGuestAdbFiles(files: File, adbPort: Int, adbPublicKeyLine: String?) {
        val initDir = File(files, "system/product/etc/init").apply { mkdirs() }
        val keySetup = if (!adbPublicKeyLine.isNullOrBlank()) {
            val keysFile = File(files, "system/product/etc/vos_adb_keys").apply {
                parentFile?.mkdirs()
                writeText(adbPublicKeyLine)
            }
            Os.chmod(keysFile.path, 0b110_100_100)
            "    copy /system/product/etc/vos_adb_keys /data/misc/adb/adb_keys\n" +
                "    chmod 0644 /data/misc/adb/adb_keys\n"
        } else {
            ""
        }
        val rcFile = File(initDir, "vos-adb.rc")
        rcFile.writeText(
            "# VOS guest ADB over TCP (port $adbPort)\n" +
                "on post-fs-data\n" +
                "    mkdir /data/misc/adb 0775 system shell\n" +
                keySetup +
                "\n" +
                "on property:sys.boot_completed=1\n" +
                "    setprop persist.adb.tcp.port $adbPort\n" +
                "    setprop service.adb.tcp.port $adbPort\n" +
                "    setprop sys.usb.config adb\n" +
                "    restart adbd\n" +
                "    exec_background - system system -- /system/bin/cmd window fixed-to-user-rotation disabled\n",
        )
        Os.chmod(rcFile.path, 0b110_100_100)
    }

    private fun stageGuestLsposedFiles(assets: AssetManager, libDir: String, files: File) {
        if (assets.list("guest/lsposed").orEmpty().isEmpty()) return
        val modDir = File(files, "system/etc/vos-lsposed/riru_lsposed").apply { mkdirs() }
        copyAssetTree(assets, "guest/lsposed", modDir)
        // manager.apk stays inside /system/etc/vos-lsposed/riru_lsposed/ for parasitic mode;
        // do not install it as a standalone APK under /system/app/LSPosedManager.
        val riru = File(libDir, "libvos_riru.so")
        val lspd = File(libDir, "libvos_lspd.so")
        val daemon = File(libDir, "libvos_daemon.so")
        if (riru.isFile) install(riru, File(files, "system/lib64/libvos_riru.so"), 0b111_101_101)
        if (lspd.isFile) install(lspd, File(files, "system/lib64/libvos_lspd.so"), 0b111_101_101)
        if (daemon.isFile) install(daemon, File(files, "system/lib64/libdaemon.so"), 0b111_101_101)

        val script = File(files, "system/etc/vos-lsposed/vos-lspd.sh").apply {
            parentFile?.mkdirs()
            writeText(
                "#!/system/bin/sh\n" +
                    "mkdir -p /data/adb/lspd\n" +
                    "exec >>/data/adb/lspd/daemon_boot.log 2>&1\n" +
                    "echo \"[vos-lspd] starting pid=\$\$\"\n" +
                    "cd /system/etc/vos-lsposed/riru_lsposed || exit 1\n" +
                    "exec /system/bin/app_process64 -Djava.class.path=/system/etc/vos-lsposed/riru_lsposed/daemon.apk " +
                    "-Djava.library.path=/system/lib64 -Dlsp.library.path=/system/lib64 /system/bin --nice-name=lspd org.lsposed.lspd.Main\n",
            )
        }
        Os.chmod(script.path, 0b111_101_101)

        val rcFile = File(files, "system/product/etc/init/vos-lsposed.rc").apply {
            parentFile?.mkdirs()
            writeText(
                "# VOS LSPosed container integration\n" +
                    "on post-fs-data\n" +
                    "    mkdir /data/adb 0700 root root\n" +
                    "    mkdir /data/adb/lspd 0700 root root\n\n" +
                    "service vos-lspd /system/etc/vos-lsposed/vos-lspd.sh\n" +
                    "    class main\n" +
                    "    user root\n" +
                    "    group root readproc\n" +
                    "    onrestart restart vos-lspd\n\n" +
                    "service zygote /system/bin/app_process64 -Xzygote /system/bin --zygote --start-system-server\n" +
                    "    override\n" +
                    "    class main\n" +
                    "    priority -20\n" +
                    "    user root\n" +
                    "    group root readproc reserved_disk\n" +
                    "    setenv LD_PRELOAD /system/lib64/libvos_riru.so\n" +
                    "    socket zygote stream 660 root system\n" +
                    "    socket usap_pool_primary stream 660 root system\n" +
                    "    onrestart exec_background - system system -- /system/bin/vdc volume abort_fuse\n" +
                    "    onrestart write /sys/power/state on\n" +
                    "    onrestart write /sys/power/wake_lock zygote_kwl\n" +
                    "    onrestart restart audioserver\n" +
                    "    onrestart restart cameraserver\n" +
                    "    onrestart restart media\n" +
                    "    onrestart restart media.tuner\n" +
                    "    onrestart restart netd\n" +
                    "    onrestart restart wificond\n" +
                    "    task_profiles ProcessCapacityHigh\n" +
                    "    critical window=\${zygote.critical_window.minute:-off} target=zygote-fatal\n",
            )
        }
        Os.chmod(rcFile.path, 0b110_100_100)
    }

    /** Stages Vector v2.2 (downloaded on demand into [vectorDir]) in parasitic mode. */
    private fun stageGuestVectorFiles(vectorDir: File, libDir: String, files: File, sdk: Int) {
        val modDir = File(files, "system/etc/vos-lsposed/vector").apply { mkdirs() }
        for (rel in listOf("daemon.apk", "manager.apk", "module.prop", "framework/vector.dex")) {
            val src = File(vectorDir, rel)
            if (!src.isFile) return
            install(src, File(modDir, rel), 0b110_100_100)
        }
        val zygisk = File(libDir, "libvos_zygisk.so")
        val vector = File(vectorDir, "libvos_vector.so")
        val daemonLib = File(vectorDir, "libvos_vector_daemon.so")
        if (zygisk.isFile) install(zygisk, File(files, "system/lib64/libvos_zygisk.so"), 0b111_101_101)
        if (vector.isFile) install(vector, File(files, "system/lib64/libvos_vector.so"), 0b111_101_101)
        if (daemonLib.isFile) install(daemonLib, File(files, "system/lib64/libdaemon.so"), 0b111_101_101)

        val script = File(files, "system/etc/vos-lsposed/vos-vectord.sh").apply {
            parentFile?.mkdirs()
            writeText(
                "#!/system/bin/sh\n" +
                    "mkdir -p /data/adb/lspd\n" +
                    "exec >>/data/adb/lspd/vector_boot.log 2>&1\n" +
                    "echo \"[vos-vectord] starting pid=\$\$\"\n" +
                    "# Android 14+ linker namespace clns-1 permits dlopen from /data but not /system/etc.\n" +
                    "cp -f /system/etc/vos-lsposed/vector/daemon.apk /data/adb/lspd/daemon.apk\n" +
                    "# Vector resolves parasitic manager.apk relative to daemon.apk's directory.\n" +
                    "cp -f /system/etc/vos-lsposed/vector/manager.apk /data/adb/lspd/manager.apk\n" +
                    "chmod 0644 /data/adb/lspd/daemon.apk /data/adb/lspd/manager.apk\n" +
                    "i=0\n" +
                    "while [ ! -S /dev/socket/zygote ] && [ \"\$i\" -lt 100 ]; do sleep 0.1; i=\$((i+1)); done\n" +
                    "cd /system/etc/vos-lsposed/vector || exit 1\n" +
                    "exec /system/bin/app_process64 -Djava.class.path=/data/adb/lspd/daemon.apk " +
                    "-Djava.library.path=/system/lib64 " +
                    "/system/bin --nice-name=vectord org.matrix.vector.daemon.VectorDaemon --system-server-max-retry=3\n",
            )
        }
        Os.chmod(script.path, 0b111_101_101)

        val zygoteTail = if (sdk < 30) {
            "    onrestart write /sys/android_power/request_state wake\n" +
                "    onrestart write /sys/power/state on\n" +
                "    onrestart restart audioserver\n" +
                "    onrestart restart cameraserver\n" +
                "    onrestart restart media\n" +
                "    onrestart restart netd\n" +
                "    onrestart restart wificond\n" +
                "    writepid /dev/cpuset/foreground/tasks\n"
        } else {
            "    onrestart exec_background - system system -- /system/bin/vdc volume abort_fuse\n" +
                "    onrestart write /sys/power/state on\n" +
                "    onrestart write /sys/power/wake_lock zygote_kwl\n" +
                "    onrestart restart audioserver\n" +
                "    onrestart restart cameraserver\n" +
                "    onrestart restart media\n" +
                "    onrestart restart --only-if-running media.tuner\n" +
                "    onrestart restart netd\n" +
                "    onrestart restart wificond\n" +
                "    task_profiles ProcessCapacityHigh MaxPerformance\n" +
                "    critical window=\${zygote.critical_window.minute:-off} target=zygote-fatal\n"
        }

        val rcFile = File(files, "system/product/etc/init/vos-lsposed.rc").apply {
            parentFile?.mkdirs()
            writeText(
                "# VOS Vector (LSPosed A8.1-A17) parasitic container integration\n" +
                    "on post-fs-data\n" +
                    "    mkdir /data/adb 0700 root root\n" +
                    "    mkdir /data/adb/lspd 0700 root root\n\n" +
                    "service vos-vectord /system/etc/vos-lsposed/vos-vectord.sh\n" +
                    "    class main\n" +
                    "    user root\n" +
                    "    group root readproc\n" +
                    "    onrestart restart vos-vectord\n\n" +
                    "service zygote /system/bin/app_process64 -Xzygote /system/bin --zygote --start-system-server --socket-name=zygote\n" +
                    "    override\n" +
                    "    class main\n" +
                    "    priority -20\n" +
                    "    user root\n" +
                    "    group root readproc reserved_disk\n" +
                    "    setenv LD_PRELOAD /system/lib64/libvos_zygisk.so\n" +
                    "    socket zygote stream 660 root system\n" +
                    "    socket usap_pool_primary stream 660 root system\n" +
                    zygoteTail,
            )
        }
        Os.chmod(rcFile.path, 0b110_100_100)
    }

    /**
     * The image's own drivers in the place of VOS's. Android refuses the whole list of drivers, and
     * never starts, when two of them declare the same one.
     */
    internal fun replacedHals(sdk: Int): List<String> = when {
        sdk < 34 -> emptyList()
        sdk < 37 -> WIFI_HAL
        else -> WIFI_HAL + SENSORS_HAL
    }

    private val WIFI_HAL = listOf(
        "/vendor/etc/vintf/manifest/android.hardware.wifi.supplicant.xml",
        "/vendor/etc/init/android.hardware.wifi.supplicant-service.rc",
    )
    private val SENSORS_HAL = listOf("/vendor/apex/com.android.hardware.sensors.apex", "/apex/com.android.hardware.sensors")
    private val CAMERA_DRIVER = listOf("system/bin/vos-camera", "system/etc/init/vos-camera.rc")
    private val AIDL_ONLY_HALS = listOf(
        "vendor/bin/vos-gnss",
        "vendor/bin/vos-fingerprint",
        "vendor/bin/vos-supplicant",
        "vendor/bin/vos-sensors",
        "vendor/etc/vintf/manifest/vos-gnss.xml",
        "vendor/etc/vintf/manifest/vos-fingerprint.xml",
        "vendor/etc/vintf/manifest/vos-wifi.xml",
        "vendor/etc/vintf/manifest/vos-sensors.xml",
        "vendor/etc/vintf/manifest/vos-camera.xml",
        "vendor/etc/permissions/android.hardware.fingerprint.xml",
        "vendor/etc/init/android.hardware.sensors@1.0-service.waydroid.rc",
    )
    private const val LEGACY_HALS_RC = """# VOS Hardware Bridge Guest Services (Android 10 HIDL)
service vos-hwd /vendor/bin/vos-hwd
    class main
    user root
    group root radio wifi inet camera gps
    onrestart restart vos-hwd

service vendor.ril-daemon /vendor/bin/vos-rild
    class main
    user radio
    group radio cache inet misc audio log readproc wakelock
    capabilities BLOCK_SUSPEND NET_ADMIN NET_RAW
    onrestart restart vendor.ril-daemon

service vos-clip /system/bin/app_process /system/bin io.greycode.vos.guest.VosClip
    class late_start
    user shell
    group shell inet
    setenv CLASSPATH /system/framework/vos-clip.jar
"""

    private const val SU = "/system/xbin/su"
    /** The per-app root manager (scripts/guest_root), only beside su. */
    private const val ROOT_APP = "/system/product/app/VosRoot"
    private const val NL = "\n"

    private val HIDL_RIL_PATHS = listOf(
        "/vendor/bin/vos-rild",
        "/vendor/etc/vintf/manifest/vos-ril.xml",
    )
    private val AIDL_RIL_PATHS = listOf(
        "/vendor/bin/vos-rild-aidl",
        "/vendor/etc/vintf/manifest/vos-ril-aidl.xml",
    )
    private val LEGACY_LSPOSED_PATHS = listOf(
        "/system/lib64/libvos_riru.so",
        "/system/lib64/libvos_lspd.so",
        "/system/lib64/libdaemon.so",
        "/system/etc/vos-lsposed/riru_lsposed",
        "/system/etc/vos-lsposed/vos-lspd.sh",
    )
    private val VECTOR_LSPOSED_PATHS = listOf(
        "/system/lib64/libvos_zygisk.so",
        "/system/lib64/libvos_vector.so",
        "/system/lib64/libdaemon.so",
        "/system/etc/vos-lsposed/vector",
        "/system/etc/vos-lsposed/vos-vectord.sh",
    )
    private val LSPOSED_PATHS = listOf(
        "/system/lib64/libvos_riru.so",
        "/system/lib64/libvos_lspd.so",
        "/system/lib64/libvos_zygisk.so",
        "/system/lib64/libvos_vector.so",
        "/system/lib64/libdaemon.so",
        "/system/etc/vos-lsposed",
        "/system/product/etc/init/vos-lsposed.rc",
        "/system/app/LSPosedManager",
    )

    /** Leftovers from pre-rebrand Nestbox overlays that would conflict with VOS HAL manifests/init. */
    private val LEGACY_NESTBOX_PATHS = listOf(
        "/vendor/etc/vintf/manifest/nestbox-camera.xml",
        "/vendor/etc/vintf/manifest/nestbox-gnss.xml",
        "/vendor/etc/vintf/manifest/nestbox-ril.xml",
        "/vendor/etc/vintf/manifest/nestbox-sensors.xml",
        "/vendor/etc/vintf/manifest/nestbox-wifi.xml",
        "/vendor/etc/init/init.nestbox-hals.rc",
        "/vendor/bin/vos-camera", // in /system/bin now
        "/vendor/bin/nestbox-camera",
        "/vendor/bin/nestbox-gnss",
        "/vendor/bin/nestbox-hwd",
        "/vendor/bin/nestbox-rild",
        "/vendor/bin/nestbox-sensors",
        "/vendor/bin/nestbox-supplicant",
        "/system/framework/nestbox-clip.jar",
        "/system/product/overlay/NestboxFrameworkOverlay.apk",
        "/system/product/overlay/NestboxConnectivityOverlay.apk",
        "/system/product/etc/init/nestbox-adb.rc",
        "/system/product/etc/init/nestbox-shared.rc",
        "/system/product/etc/nestbox_adb_keys",
        "/nestbox_host",
    )

    /** Copies an asset folder into [dst]; files under a bin/ folder get 0755, others 0644. */
    private fun copyAssetTree(assets: android.content.res.AssetManager, path: String, dst: File) {
        val children = assets.list(path).orEmpty()
        if (children.isEmpty()) {
            dst.parentFile?.mkdirs()
            assets.open(path).use { i -> dst.outputStream().use { i.copyTo(it) } }
            Os.chmod(dst.path, if ("/bin/" in path) 0b111_101_101 else 0b110_100_100)
            return
        }
        for (c in children) copyAssetTree(assets, "$path/$c", File(dst, c))
    }

    /** Ensures the staged apns-conf.xml always contains an active default APN for [sim]. */
    private fun ensureSimApn(file: File, sim: Spoof.SimInfo?) {
        if (sim == null || !file.isFile) return
        val xml = file.readText()
        if (xml.contains("""mcc="${sim.mcc}"""") && xml.contains("""mnc="${sim.mnc}"""")) return
        val carrierEsc = sim.carrier.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;")
        val entry = """    <apn carrier="$carrierEsc" mcc="${sim.mcc}" mnc="${sim.mnc}" apn="internet" type="default,supl,mms,ia" protocol="IPV4V6" roaming_protocol="IPV4V6" carrier_enabled="true" />"""
        val updated = xml.replace("</apns>", "$entry\n</apns>")
        file.writeText(updated)
        Os.chmod(file.path, 0b110_100_100)
    }

    private fun install(src: File, dst: File, mode: Int) {
        dst.parentFile?.mkdirs()
        src.copyTo(dst, overwrite = true)
        Os.chmod(dst.path, mode)
    }

    /** Writes or removes the block. Returns false when the rootfs is not extracted yet. */
    fun apply(rootfs: File, lowMemory: Boolean): Boolean {
        if (!File(rootfs, "system/bin/init").exists()) return false
        val prop = resolve(rootfs, "/product/etc/build.prop") ?: return false
        val old = if (prop.isFile) prop.readText() else ""
        val kept = old.replace(Regex("(?s)\\n?$BEGIN.*?$END\\n?"), "\n").trimEnd()
        val lines = if (lowMemory) LOW_MEMORY else FULL_MEMORY
        val block = "\n$BEGIN\n" + lines.joinToString("\n") + "\n$END\n"
        val text = kept + block
        if (text != old) {
            prop.parentFile?.mkdirs()
            prop.writeText(text)
        }
        return true
    }

    /** Resolves a guest path inside [rootfs], following guest symlinks (e.g. /product → /system/product). */
    private fun resolve(rootfs: File, guestPath: String, depth: Int = 0): File? {
        if (depth > 8) return null
        var cur = rootfs
        val parts = guestPath.trim('/').split('/')
        for ((i, part) in parts.withIndex()) {
            val next = File(cur, part)
            val target = runCatching { Os.readlink(next.path) }.getOrNull()
            if (target != null) {
                val rest = parts.drop(i + 1).joinToString("/")
                val guestTarget = if (target.startsWith("/")) target
                else "/" + cur.relativeTo(rootfs).path.replace('\\', '/') + "/" + target
                return resolve(rootfs, "$guestTarget/$rest".replace("//", "/"), depth + 1)
            }
            cur = next
        }
        return cur
    }
}
