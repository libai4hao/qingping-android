package com.qingping.guard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SkipCandidatePolicyTest {

    @Test
    fun rankPrefersExplicitThenPositionThenAdMarker() {
        assertEquals(SkipCandidatePolicy.RANK_EXPLICIT, SkipCandidatePolicy.rank(true, true, true))
        assertEquals(SkipCandidatePolicy.RANK_EXPLICIT, SkipCandidatePolicy.rank(true, false, null))
        assertEquals(SkipCandidatePolicy.RANK_POSITION, SkipCandidatePolicy.rank(false, true, null))
        assertEquals(SkipCandidatePolicy.RANK_POSITION, SkipCandidatePolicy.rank(false, true, true))
        assertEquals(SkipCandidatePolicy.RANK_AD_MARKER, SkipCandidatePolicy.rank(false, false, true))
        assertEquals(SkipCandidatePolicy.RANK_NONE, SkipCandidatePolicy.rank(false, false, false))
        assertEquals(SkipCandidatePolicy.RANK_NONE, SkipCandidatePolicy.rank(false, false, null))
    }

    @Test
    fun textLookupWithoutFullScanDoesNotAcceptByAdMarkerAlone() {
        // hasAdMarkerOnScreen = null（仅文本查找）时，不凭广告标记接受
        assertFalse(SkipCandidatePolicy.accepted(false, false, null))
        assertFalse(SkipCandidatePolicy.accepted(false, false, false))
        assertTrue(SkipCandidatePolicy.accepted(false, false, true))
        assertTrue(SkipCandidatePolicy.accepted(false, true, null))
        assertTrue(SkipCandidatePolicy.accepted(true, false, null))
    }

    @Test
    fun candidatesCanBeOrderedSoFallbackIsTried() {
        data class C(val name: String, val explicit: Boolean, val pos: Boolean, val marker: Boolean)
        val list = listOf(
            C("plain-first", false, false, false),
            C("position", false, true, false),
            C("explicit", true, false, false),
            C("marker", false, false, true)
        )
        // 全树扫描（有广告标记）：显式 > 位置 > 广告标记 > 不接受
        val ordered = list.sortedByDescending { SkipCandidatePolicy.rank(it.explicit, it.pos, it.marker) }
        assertEquals(listOf("explicit", "position", "marker", "plain-first"), ordered.map { it.name })
        assertFalse(SkipCandidatePolicy.accepted(false, false, false))
    }
}