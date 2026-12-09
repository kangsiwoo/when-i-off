package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.config.WioProperties
import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.odsay.OdsayApiException
import com.kangsiwoo.whenioff.external.odsay.OdsaySearchResult
import com.kangsiwoo.whenioff.support.MutableClock
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.time.Duration
import java.time.Instant
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertSame

class OdsayResultCacheTest {
    private val clock = MutableClock(Instant.parse("2026-12-09T00:00:00Z"))

    private fun cache(
        ttl: Duration = Duration.ofHours(24),
        maxEntries: Int = 200,
        cellM: Double = 100.0,
    ) = OdsayResultCache(
        WioProperties(
            apiToken = "t",
            odsay = WioProperties.Odsay(cacheTtl = ttl, cacheMaxEntries = maxEntries, cacheCellM = cellM),
        ),
        clock,
    )

    private var calls = 0

    private fun fetch(): OdsaySearchResult {
        calls++
        return OdsaySearchResult(0, emptyList())
    }

    @Test
    fun `the same origin and destination within the TTL calls ODsay once`() {
        val cache = cache()

        val first = cache.getOrFetch(A, B, ::fetch)
        clock.advance(Duration.ofHours(23))
        // 카카오에서 같은 장소를 다시 고르면 좌표가 같다
        val second = cache.getOrFetch(LatLng(A.lat + 0.000001, A.lng), B, ::fetch)

        assertSame(first, second)
        assertEquals(1, calls)
    }

    @Test
    fun `an entry older than the TTL is fetched again`() {
        val cache = cache()
        cache.getOrFetch(A, B, ::fetch)

        clock.advance(Duration.ofHours(24))
        cache.getOrFetch(A, B, ::fetch)

        assertEquals(2, calls)
    }

    @Test
    fun `direction and distinct points are different keys`() {
        val cache = cache()

        cache.getOrFetch(A, B, ::fetch)
        cache.getOrFetch(B, A, ::fetch)
        cache.getOrFetch(A, LatLng(B.lat + 0.005, B.lng), ::fetch) // 약 550m 북쪽

        assertEquals(3, calls)
        assertEquals(3, cache.size())
    }

    @Test
    fun `nearby points in the same zone share a result`() {
        val cache = cache()
        // 100m 칸 한가운데와 거기서 북동쪽으로 약 25m (주소로 고른 점과 건물 이름으로 고른 점 정도)
        val center = LatLng(37.566026, 126.977689)
        val nearby = LatLng(37.566226, 126.977889)
        assertEquals(cache.cellOf(center), cache.cellOf(nearby))

        val first = cache.getOrFetch(center, B, ::fetch)
        val second = cache.getOrFetch(nearby, B, ::fetch)

        assertSame(first, second)
        assertEquals(1, calls)
    }

    @Test
    fun `a point about 300m away is another zone`() {
        val cache = cache()
        val center = LatLng(37.566026, 126.977689)

        cache.getOrFetch(center, B, ::fetch)
        cache.getOrFetch(LatLng(center.lat + 0.0027, center.lng), B, ::fetch)

        assertEquals(2, calls)
    }

    @Test
    fun `points on either side of a zone edge are different zones even when close`() {
        val cache = cache()
        // 위도 37.566475 근처가 칸 경계다. 양쪽으로 약 1m씩
        val south = LatLng(37.566465, 126.977689)
        val north = LatLng(37.566485, 126.977689)
        assertNotEquals(cache.cellOf(south), cache.cellOf(north))

        cache.getOrFetch(south, B, ::fetch)
        cache.getOrFetch(north, B, ::fetch)

        assertEquals(2, calls)
    }

    @Test
    fun `failures are not cached`() {
        val cache = cache()

        assertThrows<OdsayApiException> {
            cache.getOrFetch(
                A,
                B,
            ) { throw OdsayApiException("500", "ApiKeyAuthFailed") }
        }
        cache.getOrFetch(A, B, ::fetch)

        assertEquals(1, calls)
        assertEquals(1, cache.size())
    }

    @Test
    fun `the least recently used entry is dropped past the limit`() {
        val cache = cache(maxEntries = 2)
        val c = LatLng(37.5045, 127.0490) // 선릉역

        cache.getOrFetch(A, B, ::fetch)
        cache.getOrFetch(A, c, ::fetch)
        cache.getOrFetch(A, B, ::fetch) // A→B를 최근에 씀
        cache.getOrFetch(B, c, ::fetch) // A→c가 빠진다
        cache.getOrFetch(A, B, ::fetch)
        cache.getOrFetch(A, c, ::fetch)

        assertEquals(4, calls)
        assertEquals(2, cache.size())
    }

    @Test
    fun `a zero TTL or zero cell size turns the cache off`() {
        for (cache in listOf(cache(ttl = Duration.ZERO), cache(cellM = 0.0))) {
            calls = 0
            cache.getOrFetch(A, B, ::fetch)
            cache.getOrFetch(A, B, ::fetch)

            assertEquals(2, calls)
            assertEquals(0, cache.size())
        }
    }

    companion object {
        // 서울시청, 잠실역
        private val A = LatLng(37.5663, 126.9779)
        private val B = LatLng(37.5133, 127.1001)
    }
}
