package com.raznoe.katana.usb

/**
 * A pipe to the amp that carries MIDI: the USB cable, or the BT-DUAL over
 * Bluetooth. [KatanaController] only ever talks through this, so presets,
 * channels and tone capture work the same way over either.
 *
 * Writes are USB-MIDI packets (4 bytes each), because that is what the
 * controller already builds; a non-USB link unpacks them.
 */
interface MidiLink {
    /** Invoked if the link drops on its own (cable pulled, Bluetooth lost). */
    var onDisconnect: (() -> Unit)?

    fun sendPackets(packets: ByteArray): Boolean

    fun close()
}
