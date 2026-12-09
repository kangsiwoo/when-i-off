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
import kotlin.test.assertSame

class OdsayResultCacheTest {
    private val clock = MutableClock(Instant.parse("2026-12-09T00:00:00Z"))

    private fun cache(
        ttl: Duration = Duration.ofHours(24),
        maxEntries: Int = 200,
    ) = OdsayResultCache(
        WioProperties(apiToken = "t", odsay = WioProperties.Odsay(cacheTtl = ttl, cacheMaxEntries = maxEntries)),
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
        // 카카오에서 같은 장소를 다시 고르면 좌표가 같다. 1m 안쪽 차이도 같은 키로 본다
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
        cache.getOrFetch(A, LatLng(B.lat + 0.0001, B.lng), ::fetch)

        assertEquals(3, calls)
        assertEquals(3, cache.size())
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
    fun `a zero TTL turns the cache off`() {
        val cache = cache(ttl = Duration.ZERO)

        cache.getOrFetch(A, B, ::fetch)
        cache.getOrFetch(A, B, ::fetch)

        assertEquals(2, calls)
        assertEquals(0, cache.size())
    }

    companion object {
        // 서울시청, 잠실역
        private val A = LatLng(37.5663, 126.9779)
        private val B = LatLng(37.5133, 127.1001)
    }
}
