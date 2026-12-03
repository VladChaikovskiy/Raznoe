package com.raznoe.katana

import com.raznoe.katana.model.TslImporter
import com.raznoe.katana.protocol.Gen3Sections
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * .tsl import: section bytes are kept exactly, known params decode for the UI,
 * and the write plan targets the right Gen 3 addresses with the same bytes.
 */
class TslImportTest {

    private fun hex(vararg b: Int) = b.joinToString(",") { "\"%02X\"".format(it) }

    private val gen3Tsl = """
        {"name":"Gig","formatRev":"0001","device":"KATANA Gen 3",
         "data":[[
           {"memo":{"memo":""},"paramSet":{
             "UserPatch%PatchName":[${hex(0x52, 0x69, 0x66, 0x66, 0x20, 0x20)}],
             "UserPatch%Color":[${hex(1, 0, 0, 2, 0)}],
             "UserPatch%Amp":[${hex(70, 45, 55, 60, 65, 50, 0, 4)}],
             "UserPatch%Sw":[${hex(1, 0, 0, 1, 0, 1)}],
             "UserPatch%Booster(2)":[${hex(12, 66, 50, 48, 0, 50, 72, 0)}],
             "UserPatch%Delay(3)":[${hex(7, 3, 0x20, 0, 0, 30, 14, 40, 100)}],
             "UserPatch%Reverb(1)":[${hex(3, 0, 50, 0, 20, 0, 0, 0, 14, 0, 35, 100)}],
             "UserPatch%Ns":[${hex(1, 40, 30)}],
             "UserPatch%Mystery":[${hex(9, 9)}]
           }},
           {"paramSet":{
             "UserPatch%Amp":[${hex(10, 80, 50, 50, 50, 50, 0, 1)}],
             "UserPatch%Sw":[${hex(0, 0, 0, 0, 0, 0)}]
           }}
         ]]}
    """.trimIndent()

    @Test fun parsesAllPatches_keepsBytesExactly() {
        val r = TslImporter.parse(gen3Tsl)
        assertEquals(TslImporter.Format.GEN3, r.format)
        assertEquals(2, r.patches.size)
        val p = r.patches[0]
        assertEquals("Riff", p.name)
        assertEquals("Gig 2", r.patches[1].name) // no name section -> liveset + index
        assertEquals(listOf(70, 45, 55, 60, 65, 50, 0, 4), p.raw["AMP"])
        assertEquals(listOf(12, 66, 50, 48, 0, 50, 72, 0), p.raw["BOOSTER(2)"])
        assertTrue(TslImporter.isExactGen3(p))
        assertTrue("MYSTERY" in r.skippedSections)
    }

    @Test fun decodesKnownParams_followingSlotSelectors() {
        val v = TslImporter.parse(gen3Tsl).patches[0].values
        assertEquals(70, v["gain"]); assertEquals(45, v["volume"]); assertEquals(4, v["amp_type"])
        assertEquals(1, v["boost_sw"]); assertEquals(1, v["delay_sw"]); assertEquals(1, v["reverb_sw"])
        // COLOR[0]=1 -> booster lives in BOOSTER(2)
        assertEquals(12, v["boost_type"]); assertEquals(66, v["boost_drive"]); assertEquals(72, v["boost_level"])
        // COLOR[3]=2 -> delay lives in DELAY(3); time is a 2-byte word 03 20 = 416 ms
        assertEquals(7, v["delay_type"]); assertEquals(416, v["delay_time"]); assertEquals(30, v["delay_fb"])
        assertEquals(40, v["ns_thr"])
    }

    @Test fun writePlan_hitsGen3AddressesWithSameBytes() {
        val p = TslImporter.parse(gen3Tsl).patches[0]
        val plan = Gen3Sections.writePlan(p.raw)
        val amp = plan.first { it.first.contentEquals(intArrayOf(0x20, 0x00, 0x06, 0x00)) }
        assertArrayEquals(intArrayOf(70, 45, 55, 60, 65, 50, 0, 4), amp.second)
        assertTrue(plan.any { it.first.contentEquals(intArrayOf(0x20, 0x00, 0x0C, 0x00)) }) // BOOSTER(2)
        assertTrue(plan.any { it.first.contentEquals(intArrayOf(0x20, 0x00, 0x58, 0x00)) }) // NS
        // COLOR and SW go last; unknown sections are never written
        assertTrue(plan.takeLast(2).all { it.first[2] == 0x04 || it.first[2] == 0x08 })
        assertEquals(8 + 6 + 5 + 8 + 9 + 12 + 3, plan.sumOf { it.second.size })
    }

    @Test fun longSection_isChunkedWithoutLosingBytes() {
        val big = (0 until 100).map { it }
        val plan = Gen3Sections.writePlan(mapOf("FX(1)" to big))
        assertEquals(4, plan.size)
        assertEquals(big, plan.flatMap { it.second.toList() })
        assertArrayEquals(intArrayOf(0x20, 0x00, 0x10, 0x20), plan[1].first)
    }

    @Test fun olderKatanaFile_isRecognisedAndNotFaked() {
        val mk2 = """{"name":"Old","device":"KATANA MkII","data":[[{"paramSet":{
            "UserPatch%PatchName":[${hex(0x41, 0x42)}],"UserPatch%Patch_0":[${hex(1, 2, 3)}]}}]]}"""
        val r = TslImporter.parse(mk2)
        assertEquals(TslImporter.Format.OLDER, r.format)
        assertEquals("AB", r.patches[0].name)
        assertTrue(r.patches[0].values.isEmpty())
        assertTrue(!TslImporter.isExactGen3(r.patches[0]))
    }
}
