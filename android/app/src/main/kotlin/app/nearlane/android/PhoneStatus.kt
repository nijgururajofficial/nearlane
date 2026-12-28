package app.nearlane.android

import android.app.usage.StorageStatsManager
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.os.storage.StorageManager
import android.provider.Settings
import android.telephony.TelephonyManager
import app.nearlane.core.DeviceStatus
import java.io.IOException

/** Reports battery, Bluetooth and airplane mode changes as Android announces them. The rest is read again on each report. */
class PhoneStatus(private val context: Context, private val network: LocalNetwork, private val report: (DeviceStatus) -> Unit) {
    private var battery: Intent? = null
    private val bluetooth: BluetoothManager? = context.getSystemService(BluetoothManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val telephony = context.getSystemService(TelephonyManager::class.java)
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (intent.action == Intent.ACTION_BATTERY_CHANGED) battery = intent
            refresh()
        }
    }

    fun start() {
        // Sticky, so the current state arrives straight away.
        battery = context.registerReceiver(receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        context.registerReceiver(receiver, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED).apply { addAction(Intent.ACTION_AIRPLANE_MODE_CHANGED) })
        refresh()
    }

    fun stop() = context.unregisterReceiver(receiver)

    @Synchronized fun refresh() {
        val battery = battery ?: return
        val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        if (level < 0 || scale <= 0) return
        val state = battery.getIntExtra(BatteryManager.EXTRA_STATUS, 0)
        val pluggedIn = battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val storage = storage()
        val mobile = mobile()
        report(
            DeviceStatus(
                batteryPercent = level * 100 / scale,
                charging = pluggedIn && (state == BatteryManager.BATTERY_STATUS_CHARGING || state == BatteryManager.BATTERY_STATUS_FULL),
                pluggedIn = pluggedIn, model = Build.MODEL, osVersion = Build.VERSION.RELEASE,
                network = network.kind, signalDbm = network.signalDbm,
                storageFreeBytes = storage?.first, storageTotalBytes = storage?.second,
                bluetooth = bluetooth?.adapter?.isEnabled ?: false, mobile = mobile,
                carrier = telephony.networkOperatorName.takeIf { mobile == "on" && it.isNotBlank() }?.take(40),
                idle = !power.isInteractive,
                mobileBars = if (mobile == "on") telephony.signalStrength?.level?.coerceIn(0, 4) else null,
            ),
        )
    }

    /** What Android tells every app. The generation, such as 5G, is left out: without a permission it is often wrong. */
    private fun mobile(): String = when {
        !context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY) || telephony.simState == TelephonyManager.SIM_STATE_ABSENT -> "none"
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) != 0 -> "airplane"
        else -> "on"
    }

    private fun storage(): Pair<Long, Long>? = try {
        val stats = context.getSystemService(StorageStatsManager::class.java)
        val step = 100_000_000L
        stats.getFreeBytes(StorageManager.UUID_DEFAULT) / step * step to stats.getTotalBytes(StorageManager.UUID_DEFAULT)
    } catch (_: IOException) { null }
}
