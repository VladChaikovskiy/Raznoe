package com.raznoe.katana.ble

import android.media.midi.MidiDevice
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiOutputPort
import android.media.midi.MidiReceiver
import android.os.Handler
import android.util.Log
import com.raznoe.katana.usb.MidiLink
import com.raznoe.katana.usb.UsbMidiPacketizer

/**
 * MIDI to the amp through the BOSS BT-DUAL, over Bluetooth LE MIDI.
 *
 * This is what lets the USB cable carry the music: with the amp switched on
 * holding [MOD] its USB port is a plain sound card for the phone, and the
 * control (presets, channels, tone capture) travels over Bluetooth as small
 * MIDI messages instead. Android's MIDI service does the BLE-MIDI framing.
 */
class BleMidiLink private constructor(
    private val manager: MidiManager,
    private val device: MidiDevice,
    private val input: MidiInputPort,    // we write to the amp through this
    private val output: MidiOutputPort,  // the amp's replies arrive here
    handler: Handler,
) : MidiLink {

    override var onDisconnect: (() -> Unit)? = null

    @Volatile private var closed = false
    private var assembler: UsbMidiPacketizer.RawSysExAssembler? = null
    private val receiver = object : MidiReceiver() {
        override fun onSend(msg: ByteArray, offset: Int, count: Int, timestamp: Long) {
            runCatching { assembler?.push(msg, offset, count) }
        }
    }
    private val deviceCallback = object : MidiManager.DeviceCallback() {
        override fun onDeviceRemoved(info: android.media.midi.MidiDeviceInfo) {
            if (info.id == device.info.id && !closed) onDisconnect?.invoke()
        }
    }

    init {
        runCatching { manager.registerDeviceCallback(deviceCallback, handler) }
    }

    fun start(onSysEx: (ByteArray) -> Unit) {
        assembler = UsbMidiPacketizer.RawSysExAssembler(onSysEx)
        output.connect(receiver)
    }

    override fun sendPackets(packets: ByteArray): Boolean {
        if (closed) return false
        val raw = UsbMidiPacketizer.unpack(packets)
        if (raw.isEmpty()) return true
        return try {
            var off = 0
            while (off < raw.size) {
                val n = minOf(MAX_WRITE, raw.size - off)
                input.send(raw, off, n)
                off += n
            }
            true
        } catch (t: Throwable) {
            Log.w(TAG, "BLE send failed: ${t.message}")
            false
        }
    }

    // BLE-MIDI packs ~20 bytes per connection event (7.5–15 ms). Leave room
    // for the amp's reply on the same link: about 0.8 ms per byte plus a
    // fixed 15 ms, so a 2-byte channel change still goes out almost at once
    // while a 78-byte tone block waits ~80 ms.
    override fun minGapMs(midiBytes: Int): Long = 15L + (midiBytes * 0.8).toLong()

    override fun close() {
        if (closed) return
        closed = true
        runCatching { manager.unregisterDeviceCallback(deviceCallback) }
        runCatching { output.disconnect(receiver) }
        runCatching { output.close() }
        runCatching { input.close() }
        runCatching { device.close() }
    }

    companion object {
        private const val TAG = "BleMidiLink"
        // MidiInputPort accepts at most ~1 KB per call; stay well under it.
        private const val MAX_WRITE = 512

        /** Wrap an opened Bluetooth MIDI device, or explain why it cannot be used. */
        fun from(manager: MidiManager, device: MidiDevice, handler: Handler): Pair<BleMidiLink?, String?> {
            val input = runCatching { device.openInputPort(0) }.getOrNull()
            val output = runCatching { device.openOutputPort(0) }.getOrNull()
            if (input == null || output == null) {
                runCatching { input?.close() }; runCatching { output?.close() }
                runCatching { device.close() }
                return null to "у BT-DUAL не открылся MIDI-порт (закрой BOSS Tone Studio — " +
                    "Bluetooth-MIDI может держать только одно приложение)"
            }
            return BleMidiLink(manager, device, input, output, handler) to null
        }
    }
}
