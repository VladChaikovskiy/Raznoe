package com.raznoe.katana.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid

/**
 * Finds the BT-DUAL (or any Bluetooth LE MIDI device) nearby.
 *
 * A device counts if it advertises the standard BLE-MIDI service, or if its
 * name looks like BOSS/Katana gear — some adapters do not put the service in
 * their advertisement. Callers must hold the Bluetooth permissions.
 */
class BleMidiScanner(context: Context) {

    data class Found(val device: BluetoothDevice, val name: String, val midiService: Boolean)

    private val adapter: BluetoothAdapter? =
        (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
    private var callback: ScanCallback? = null

    val available: Boolean get() = adapter != null
    val enabled: Boolean get() = runCatching { adapter?.isEnabled == true }.getOrDefault(false)

    @SuppressLint("MissingPermission")
    fun start(onFound: (Found) -> Unit): String? {
        val scanner = adapter?.bluetoothLeScanner ?: return "Bluetooth выключен"
        stop()
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val uuids = r.scanRecord?.serviceUuids.orEmpty()
                val midi = MIDI_SERVICE in uuids
                val name = runCatching { r.device.name }.getOrNull()
                    ?: r.scanRecord?.deviceName ?: ""
                if (midi || looksLikeBoss(name)) {
                    onFound(Found(r.device, name.ifBlank { r.device.address }, midi))
                }
            }
        }
        callback = cb
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        return runCatching { scanner.startScan(null, settings, cb); null }
            .getOrElse { "не удалось начать поиск: ${it.message}" }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        val cb = callback ?: return
        callback = null
        runCatching { adapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    companion object {
        /** The BLE-MIDI service UUID from the MIDI Association spec. */
        val MIDI_SERVICE: ParcelUuid = ParcelUuid.fromString("03B80E5A-EDE8-4B33-A751-6CE34EC4C700")

        fun looksLikeBoss(name: String): Boolean =
            Regex("BT-?DUAL|KATANA|BOSS|ROLAND", RegexOption.IGNORE_CASE).containsMatchIn(name)
    }
}
