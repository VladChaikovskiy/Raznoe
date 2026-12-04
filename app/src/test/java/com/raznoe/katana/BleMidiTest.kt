package com.raznoe.katana

import com.raznoe.katana.protocol.KatanaSysEx
import com.raznoe.katana.usb.UsbMidiPacketizer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Bluetooth carries plain MIDI bytes; the controller builds USB-MIDI packets.
 * These check the two conversions that make the same controller work over both.
 */
class BleMidiTest {

    private fun bytes(vararg b: Int) = ByteArray(b.size) { b[it].toByte() }

    @Test fun unpack_restoresEverySysExLength() {
        // Lengths that end the frame on each of the three final-packet kinds.
        for (len in 2..40) {
            val sysex = ByteArray(len) { i -> if (i == 0) 0xF0.toByte() else if (i == len - 1) 0xF7.toByte() else (i % 0x7F).toByte() }
            assertArrayEquals("len $len", sysex, UsbMidiPacketizer.unpack(UsbMidiPacketizer.encodeSysEx(sysex)))
        }
    }

    @Test fun unpack_programAndControlChange() {
        assertArrayEquals(bytes(0xC0, 2), UsbMidiPacketizer.unpack(UsbMidiPacketizer.encodeProgramChange(0, 2)))
        assertArrayEquals(bytes(0xB0, 16, 127), UsbMidiPacketizer.unpack(UsbMidiPacketizer.encodeControlChange(0, 16, 127)))
    }

    @Test fun realKatanaWrite_survivesTheRoundTrip() {
        val frame = KatanaSysEx.buildSet(intArrayOf(0x20, 0x00, 0x06, 0x00), IntArray(64) { it })
        assertArrayEquals(frame, UsbMidiPacketizer.unpack(UsbMidiPacketizer.encodeSysEx(frame)))
    }

    @Test fun assembler_joinsPiecesAndSkipsRealtime() {
        val got = ArrayList<ByteArray>()
        val a = UsbMidiPacketizer.RawSysExAssembler { got += it }
        a.push(bytes(0xF0, 0x41, 0x10))
        a.push(bytes(0xF8, 0x00, 0x33))      // clock byte in the middle
        a.push(bytes(0x12, 0xF7, 0xF0, 0x7E)) // end + start of the next
        a.push(bytes(0x01, 0xF7))
        assertEquals(2, got.size)
        assertArrayEquals(bytes(0xF0, 0x41, 0x10, 0x00, 0x33, 0x12, 0xF7), got[0])
        assertArrayEquals(bytes(0xF0, 0x7E, 0x01, 0xF7), got[1])
    }

    @Test fun assembler_dropsBrokenFrame() {
        val got = ArrayList<ByteArray>()
        val a = UsbMidiPacketizer.RawSysExAssembler { got += it }
        a.push(bytes(0xF0, 0x41, 0x90, 0x40, 0x7F, 0xF7)) // note-on aborts the frame
        a.push(bytes(0xF0, 0x01, 0xF7))
        assertEquals(1, got.size)
        assertArrayEquals(bytes(0xF0, 0x01, 0xF7), got[0])
    }

    @Test fun assembler_respectsOffsetAndCount() {
        val got = ArrayList<ByteArray>()
        val a = UsbMidiPacketizer.RawSysExAssembler { got += it }
        a.push(bytes(0x99, 0xF0, 0x05, 0xF7, 0x99), offset = 1, count = 3)
        assertArrayEquals(bytes(0xF0, 0x05, 0xF7), got.single())
    }
}
