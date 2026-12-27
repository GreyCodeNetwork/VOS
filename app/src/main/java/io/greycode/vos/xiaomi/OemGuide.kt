package io.greycode.vos.xiaomi

import io.greycode.vos.host.HostInfo

/** Setup wording for each phone maker: where its background settings are and what they are called. */
data class OemGuide(
    /** "Samsung setup" in Settings, "VOS · SAMSUNG SETUP" on the setup screen. */
    val name: String,
    val autostartTitle: String,
    val autostartPath: String,
    val batteryTitle: String,
    val batteryPath: String,
    val recentsPath: String,
    val recentsHelp: String,
    val popupPath: String = "Display over other apps",
) {
    companion object {
        fun of(oem: HostInfo.Oem, osName: String): OemGuide = when (oem) {
            HostInfo.Oem.ColorOS -> OemGuide(
                "ColorOS setup",
                "Auto-launch", "App info › Battery usage › Allow auto-launch",
                "Battery: Allow background", "Allow background activity & no optimization",
                "Open Recents › ⋮ › Lock",
                "Open Recents, tap the menu (⋮) on the VOS card, then tap Lock. $osName will not clear a locked app.",
                "Settings › Apps › Display over other apps",
            )
            HostInfo.Oem.Xiaomi -> OemGuide(
                "Xiaomi setup",
                "Autostart", "Security › Permissions › Autostart",
                "Battery: No restrictions", "App info › Battery saver",
                "Long-press VOS card › Lock",
                "Open Recents, long-press the VOS card, then tap the lock. $osName will not clear a locked app.",
                "Other permissions › Display pop-up",
            )
            HostInfo.Oem.Samsung -> OemGuide(
                "Samsung setup",
                "Never sleeping apps", "Battery › Background usage limits › add VOS",
                "Battery: Unrestricted", "App info › Battery › Unrestricted",
                "Tap the VOS icon › Keep open",
                "Open Recents, tap the VOS icon above its card, then tap Keep open (or Lock this app).",
            )
            HostInfo.Oem.Vivo -> OemGuide(
                "vivo setup",
                "Autostart", "Permission manager › Autostart",
                "Battery: High background use", "Battery › Background power consumption",
                "Open Recents › ⋮ › Lock",
                "Open Recents, tap the menu on the VOS card (or pull the card down), then tap Lock.",
            )
            HostInfo.Oem.Huawei -> OemGuide(
                "Huawei / Honor setup",
                "App launch", "Battery › App launch › Manage manually",
                "Battery: Don't optimize", "Ignore battery optimizations",
                "Pull the VOS card down to lock",
                "Open Recents and pull the VOS card down until a lock appears.",
            )
            HostInfo.Oem.Transsion -> OemGuide(
                "Tecno / Infinix / itel setup",
                "Autostart", "Phone Master › Autostart management",
                "Battery: Unrestricted", "Ignore battery optimizations",
                "Open Recents › Lock",
                "Open Recents, tap the menu or lock on the VOS card so cleaning memory skips it.",
            )
            HostInfo.Oem.Asus -> OemGuide(
                "ASUS setup",
                "Autostart", "Mobile Manager › Autostart manager",
                "Battery: Unrestricted", "Ignore battery optimizations",
                "Open Recents › Lock",
                "Open Recents and tap the lock on the VOS card.",
            )
            HostInfo.Oem.Other -> OemGuide(
                "Phone setup",
                "Background start", "App info › Battery › Unrestricted",
                "Battery: Unrestricted", "Ignore battery optimizations",
                "Pin or lock VOS in Recents",
                "Open Recents and lock or pin the VOS card if your launcher supports it. If it does not, tap Done.",
            )
        }
    }
}
