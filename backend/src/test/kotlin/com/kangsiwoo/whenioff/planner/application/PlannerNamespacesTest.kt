package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.transit.domain.TransitMode
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlannerNamespacesTest {
    @Test
    fun `bus keys must be in an ODsay namespace, never a TAGO cityCode`() {
        assertTrue(PlannerNamespaces.lineAllowed(TransitMode.BUS, "ODSAY-P4", "100100056"))
        assertTrue(PlannerNamespaces.lineAllowed(TransitMode.BUS, "ODSAY", "1435"))
        assertTrue(PlannerNamespaces.stopAllowed(TransitMode.BUS, "ODSAY-P2"))
        assertFalse(PlannerNamespaces.lineAllowed(TransitMode.BUS, "31240", "GGB233000270"))
        assertFalse(PlannerNamespaces.stopAllowed(TransitMode.BUS, "31240"))
        assertFalse(PlannerNamespaces.lineAllowed(TransitMode.BUS, "ODSAY-SUBWAY", "2"))
        assertFalse(PlannerNamespaces.lineAllowed(TransitMode.BUS, "ODSAY-PX", "1"))
    }

    @Test
    fun `subway keys only use ODSAY-SUBWAY`() {
        assertTrue(PlannerNamespaces.lineAllowed(TransitMode.SUBWAY, "ODSAY-SUBWAY", "2"))
        assertTrue(PlannerNamespaces.stopAllowed(TransitMode.SUBWAY, "ODSAY-SUBWAY"))
        assertFalse(PlannerNamespaces.lineAllowed(TransitMode.SUBWAY, "ODSAY-P4", "2"))
        assertFalse(PlannerNamespaces.stopAllowed(TransitMode.SUBWAY, "GTX-A"))
    }

    @Test
    fun `GTX lines may only attach to the seeded GTX-A line, stations to the seed or ODsay ids`() {
        assertTrue(PlannerNamespaces.lineAllowed(TransitMode.GTX, "GTX-A", "L09"))
        assertFalse(PlannerNamespaces.lineAllowed(TransitMode.GTX, "GTX-A", "L10"))
        assertFalse(PlannerNamespaces.lineAllowed(TransitMode.GTX, "ODSAY-SUBWAY", "91"))
        assertTrue(PlannerNamespaces.stopAllowed(TransitMode.GTX, "GTX-A"))
        assertTrue(PlannerNamespaces.stopAllowed(TransitMode.GTX, "ODSAY-SUBWAY"))
        assertFalse(PlannerNamespaces.stopAllowed(TransitMode.GTX, "ODSAY"))
    }

    @Test
    fun `station names compare without spaces, parenthesised notes or a trailing 역`() {
        assertEquals("동탄", PlannerNamespaces.normalizeStationName("동탄역"))
        assertEquals("구성", PlannerNamespaces.normalizeStationName("구성(용인)"))
        assertEquals("서울", PlannerNamespaces.normalizeStationName(" 서울 역 "))
        assertEquals("수서", PlannerNamespaces.normalizeStationName("수서"))
    }
}
