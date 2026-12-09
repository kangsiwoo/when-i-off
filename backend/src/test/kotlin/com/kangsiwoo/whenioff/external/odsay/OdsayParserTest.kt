package com.kangsiwoo.whenioff.external.odsay

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.kangsiwoo.whenioff.support.Fixtures
import org.junit.jupiter.api.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class OdsayParserTest {
    private val mapper = jacksonObjectMapper()

    private fun parse(name: String) = OdsayParser.parse(mapper.readTree(Fixtures.read(name)).path("result"))

    @Test
    fun `parses paths, info and mixed string or number fields from the sample response`() {
        val result = parse("odsay/searchPubTransPathT_ok.json")

        assertEquals(0, result.searchType)
        assertEquals(4, result.paths.size)

        val subway = result.paths[0]
        assertEquals(15, subway.info.totalTime)
        assertEquals(486, subway.info.totalWalk)
        assertEquals(1400, subway.info.payment)
        assertEquals(listOf(3, 1, 3), subway.subPaths.map { it.trafficType })
        val line2 = subway.subPaths[1]
        assertEquals("수도권 2호선", line2.lanes.single().name)
        assertEquals(2, line2.lanes.single().subwayCode)
        // startID는 숫자로 오지만 문자열로 읽는다
        assertEquals("220", line2.startId)
        assertEquals(37.504577, line2.startY)
        // passStopList의 좌표는 문자열로 오고, 구간의 startX와 조금 다를 수 있다
        assertEquals(127.049281, line2.stations.first().x)

        val bus = result.paths[2].subPaths[1]
        assertEquals(listOf("2000", "1700", "7007"), bus.lanes.map { it.busNo })
        assertEquals("222000075", bus.lanes.first().busLocalBlId)
        assertEquals(2, bus.lanes.first().busProviderCode)
        assertEquals("122000156", bus.startLocalStationId)
        assertEquals(2, bus.startStationProviderCode)
        // 도보 구간에는 좌표·ID가 없다
        val walk = result.paths[2].subPaths[0]
        assertNull(walk.startX)
        assertNull(walk.startId)
        assertEquals(98.0, walk.distance)
    }

    @Test
    fun `lenient readers treat ODsay null strings, blanks and out-of-range numbers as missing`() {
        val node =
            mapper.readTree(
                """{"a":"null","b":"  ","c":12,"d":"7","e":"x","f":1.5,"g":99999999999,"h":"37.5","i":{}}""",
            )

        assertNull(OdsayParser.text(node, "a"))
        assertNull(OdsayParser.text(node, "b"))
        assertEquals("12", OdsayParser.text(node, "c"))
        assertNull(OdsayParser.text(node, "i"))
        assertEquals(7, OdsayParser.int(node, "d"))
        assertNull(OdsayParser.int(node, "e"))
        assertNull(OdsayParser.int(node, "f"))
        assertNull(OdsayParser.int(node, "g"))
        assertEquals(37.5, OdsayParser.double(node, "h"))
        assertNull(OdsayParser.double(node, "missing"))
    }

    @Test
    fun `an intercity result keeps its searchType`() {
        assertEquals(1, parse("odsay/intercity.json").searchType)
    }
}
