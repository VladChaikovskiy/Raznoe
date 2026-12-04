package com.raznoe.katana

import com.raznoe.katana.model.RawPatch
import com.raznoe.katana.model.TslImporter
import com.raznoe.katana.protocol.Gen3Sections
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * .tsl import: every Gen 3 section lands at its own amp address with the
 * file's bytes untouched; older-format files are refused, not approximated.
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
             "UserPatch%Ns":[${hex(1, 40, 30)}],
             "UserPatch%Mystery":[${hex(9, 9)}]
           }},
           {"paramSet":{
             "UserPatch%Amp":[${hex(10, 80, 50, 50, 50, 50, 0, 1)}],
             "UserPatch%Sw":[${hex(0, 0, 0, 0, 0, 0)}]
           }}
         ]]}
    """.trimIndent()

    @Test fun gen3File_becomesExactRawTones() {
        val r = TslImporter.parse(gen3Tsl)
        assertEquals(TslImporter.Format.GEN3, r.format)
        assertEquals(2, r.patches.size)
        val p = r.patches[0]
        assertEquals("Riff", p.name)
        assertEquals("Gig 2", r.patches[1].name)
        assertEquals(listOf(70, 45, 55, 60, 65, 50, 0, 4), p.blocks["20 00 06 00"])  // AMP
        assertEquals(listOf(1, 0, 0, 2, 0), p.blocks["20 00 04 00"])                // COLOR
        assertEquals(listOf(12, 66, 50, 48, 0, 50, 72, 0), p.blocks["20 00 0C 00"])  // BOOSTER(2)
        assertEquals(listOf(1, 40, 30), p.blocks["20 00 58 00"])                     // NS
        assertEquals(5 + 8 + 6 + 8 + 3, p.byteCount) // unknown/name sections never written
        assertTrue("MYSTERY" in r.skippedSections)
    }

    @Test fun importedTone_survivesTheRawWritePath() {
        val p = TslImporter.parse(gen3Tsl).patches[0]
        // Same filter and order the app uses for "Вернуть".
        assertEquals(p.blocks, RawPatch.liveAreaOnly(p.blocks))
        assertEquals("20 00 04 00", RawPatch.writeOrder(p.blocks).first().first) // selectors first
    }

    @Test fun longSection_isSplitWithoutLosingBytes() {
        val big = (0 until 100).toList()
        val blocks = Gen3Sections.toBlocks(mapOf("FX(1)" to big))
        assertEquals(listOf("20 00 10 00", "20 00 10 20", "20 00 10 40", "20 00 10 60"), blocks.keys.toList())
        assertEquals(big, blocks.values.flatten())
    }

    @Test fun olderKatanaFile_isRefusedNotFaked() {
        val mk2 = """{"name":"Old","device":"KATANA MkII","data":[[{"paramSet":{
            "UserPatch%PatchName":[${hex(0x41, 0x42)}],"UserPatch%Patch_0":[${hex(1, 2, 3)}]}}]]}"""
        val r = TslImporter.parse(mk2)
        assertEquals(TslImporter.Format.OLDER, r.format)
        assertTrue(r.patches.isEmpty())
    }

    // ---- BOSS Tone Studio for Katana MkI/MkII: named parameters --------------

    @Test fun namedFile_becomesAppPresetsLikeTheStarOnes() {
        val tsl = """{"version":"1.0.0","device":"GT","liveSetData":{"name":"vse"},
          "patchList":[{"name":"JNs ACDC","params":{"preamp_a_type":11,"preamp_a_gain":65,
          "preamp_a_level":21,"preamp_a_bass":30,"preamp_a_middle":85,"preamp_a_treble":80,
          "preamp_a_presence":76,"od_ds_on_off":1,"od_ds_type":1,"od_ds_drive":5,
          "reverb_on_off":1,"reverb_type":4,"ns1_on_off":1,"ns1_threshold":52}},
          {"name":"JNs ACDC","params":{"preamp_a_type":23}}]}"""
        val r = TslImporter.parse(tsl)
        assertEquals(TslImporter.Format.NAMED, r.format)
        assertEquals("vse", r.liveset)
        assertEquals(listOf("JNs ACDC", "JNs ACDC (2)"), r.appPatches.map { it.name })
        val v = r.appPatches[0].values
        assertEquals(2, v["amp_type"])   // MkII 11 -> Crunch, as in ★ ACDC
        assertEquals(65, v["gain"]); assertEquals(85, v["middle"])
        // Level goes through the same ★ pipeline (a too-quiet 21 is raised), so
        // it must match what the built-in ★ ACDC ends up with.
        val star = com.raznoe.katana.model.FactoryPresets.ALL.first { it.name == "★ ACDC" }
        assertEquals(star.values["volume"], v["volume"])
        assertEquals(1, v["boost_sw"]); assertEquals(5, v["boost_drive"])
        assertEquals(4, r.appPatches[1].values["amp_type"]) // 23 -> Brown
    }
}
