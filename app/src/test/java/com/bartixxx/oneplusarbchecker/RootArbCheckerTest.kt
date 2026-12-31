package com.bartixxx.oneplusarbchecker

import com.bartixxx.oneplusarbchecker.utils.RootArbChecker
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootArbCheckerTest {

    @Test
    fun `dead models check xbl_config only`() {
        assertTrue(RootArbChecker.isXblOnly("IN2015"))
        assertTrue(RootArbChecker.isXblOnly("IN2025"))
        assertTrue(RootArbChecker.isXblOnly("KB2005"))
        assertTrue(RootArbChecker.isXblOnly("IN2015_15.0.0.1100(EX01)"))
        assertEquals(listOf("xbl_config"), RootArbChecker.candidatesFor("IN2025"))
        assertEquals(listOf("xbl_config"), RootArbChecker.candidatesFor(null, "KB2005_14"))
    }

    @Test
    fun `other models check all signed candidate partitions`() {
        assertFalse(RootArbChecker.isXblOnly("CPH2747"))
        assertEquals(
            listOf(
                "xbl_config", "tz", "xbl", "abl", "uefi", "hyp",
                "keymaster", "xbl_ramdump"
            ),
            RootArbChecker.candidatesFor("CPH2747", "CPH2747_17.0.2.301(EX01)")
        )
    }
}
