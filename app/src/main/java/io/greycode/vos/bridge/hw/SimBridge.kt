package io.greycode.vos.bridge.hw

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import androidx.core.content.ContextCompat
import io.greycode.vos.bridge.Spoof
import io.greycode.vos.host.HostInfo
import io.greycode.vos.vm.HardwareProfile
import io.greycode.vos.vm.SpoofProfile
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Provides SIM, operator, and cell registration state for NB_CH_SIM.
 * Supports:
 * - "simulated": full synthetic SIM (MCC/MNC, carrier, ICCID, IMSI, IMEI, MSISDN, signal)
 * - "host_share": mirrors the host phone's active SIM/subscription metadata when permitted
 * - "off": reports ABSENT
 */
class SimBridge(private val context: Context, private val host: HostInfo) {

    fun stateJson(spoof: SpoofProfile, hw: HardwareProfile): String {
        if (hw.simMode == "off" || !spoof.simulateSim) {
            return buildJsonObject {
                put("state", "ABSENT")
                put("mode", "off")
            }.toString()
        }
        val hostSim = host.hostSim()
        val sim = Spoof.resolvedSim(spoof, hostSim) ?: Spoof.SimInfo("Carrier", "405", "872", "in")
        val shared = if (hw.simMode == "host_share") readHostSharedDetails() else null
        return buildJsonObject {
            put("state", "READY")
            put("mode", hw.simMode)
            put("carrier", shared?.carrier ?: sim.carrier)
            put("mcc", shared?.mcc ?: sim.mcc)
            put("mnc", shared?.mnc ?: sim.mnc)
            put("country", shared?.country ?: sim.country)
            put("phoneNumber", shared?.phoneNumber ?: hw.simPhoneNumber)
            put("iccid", shared?.iccid ?: hw.simIccid)
            put("imsi", hw.simImsi)
            put("imei", hw.simImei)
            put("networkType", shared?.networkType ?: hw.simNetworkType)
            put("signalDbm", shared?.signalDbm ?: hw.simSignalDbm)
        }.toString()
    }

    private data class SharedSim(
        val carrier: String,
        val mcc: String,
        val mnc: String,
        val country: String,
        val phoneNumber: String?,
        val iccid: String?,
        val networkType: String,
        val signalDbm: Int?,
    )

    @SuppressLint("MissingPermission", "HardwareIds")
    private fun readHostSharedDetails(): SharedSim? = runCatching {
        val tm = context.getSystemService(TelephonyManager::class.java) ?: return@runCatching null
        val op = tm.simOperator.ifBlank { tm.networkOperator }.filter(Char::isDigit)
        if (op.length < 5) return@runCatching null
        val hasPhoneState = has(Manifest.permission.READ_PHONE_STATE)
        val hasPhoneNum = if (Build.VERSION.SDK_INT >= 33) {
            has(Manifest.permission.READ_PHONE_NUMBERS) || hasPhoneState
        } else hasPhoneState

        var number: String? = null
        var iccid: String? = null
        if (hasPhoneNum) {
            val sm = context.getSystemService(SubscriptionManager::class.java)
            val subId = SubscriptionManager.getDefaultDataSubscriptionId()
            @Suppress("DEPRECATION")
            val info = sm?.getActiveSubscriptionInfo(subId) ?: sm?.activeSubscriptionInfoList?.firstOrNull()
            number = if (Build.VERSION.SDK_INT >= 33 && sm != null && info != null) {
                runCatching { sm.getPhoneNumber(info.subscriptionId) }.getOrNull()?.takeIf { it.isNotBlank() }
            } else {
                @Suppress("DEPRECATION")
                tm.line1Number?.takeIf { it.isNotBlank() }
            }
            @Suppress("DEPRECATION")
            iccid = info?.iccId?.takeIf { it.isNotBlank() }
        }
        val netType = if (hasPhoneState) {
            when (tm.dataNetworkType) {
                TelephonyManager.NETWORK_TYPE_NR -> "NR"
                TelephonyManager.NETWORK_TYPE_LTE -> "LTE"
                TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA -> "HSPA"
                else -> "LTE"
            }
        } else "LTE"

        val signalDbm = if (Build.VERSION.SDK_INT >= 28 && hasPhoneState) {
            runCatching {
                tm.signalStrength?.cellSignalStrengths
                    ?.firstOrNull { it.dbm in -140..-44 }
                    ?.dbm
            }.getOrNull()
        } else null

        SharedSim(
            carrier = tm.simOperatorName.ifBlank { tm.networkOperatorName }.ifBlank { "Carrier" },
            mcc = op.substring(0, 3),
            mnc = op.substring(3),
            country = tm.simCountryIso.ifBlank { tm.networkCountryIso }.ifBlank { "in" }.lowercase(),
            phoneNumber = number,
            iccid = iccid,
            networkType = netType,
            signalDbm = signalDbm,
        )
    }.getOrNull()

    private fun has(perm: String): Boolean =
        ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
}
