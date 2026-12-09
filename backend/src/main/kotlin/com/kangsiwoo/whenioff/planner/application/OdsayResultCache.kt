package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.config.WioProperties
import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.odsay.OdsaySearchResult
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.math.roundToLong

private val log = KotlinLogging.logger {}

/**
 * ODsay 경로 검색 결과 캐시 (#105). Basic은 일 30회라, 같은 출발·도착을 다시 찾을 때(새로고침, 후보를 다시 보러 옴)
 * 한도를 쓰지 않게 한다.
 *
 *  - 메모리에만 둔다. backend를 다시 띄우면 비워진다 — ODsay 약관이 결과 저장을 제한하고(4.5.10), 노선 개편으로
 *    결과가 바뀌기도 하니 짧고 휘발성으로 둔다. 기본 24시간, 최대 200건(오래 안 쓴 것부터 뺀다)
 *  - 키는 좌표를 소수 5자리(약 1m)로 맞춘 값이다. 카카오에서 같은 장소를 고르면 좌표가 똑같이 오므로 충분하다
 *  - 성공한 응답만 담는다. 오류(키·IP 문제, 경로 없음)는 담지 않는다 — 설정을 고친 뒤 바로 다시 부를 수 있어야 한다
 *  - ODsay 호출은 잠금 밖에서 한다. 같은 키를 동시에 찾으면 둘 다 부를 수 있지만, 데스크톱은 찾는 동안 버튼을 막는다
 */
@Component
class OdsayResultCache(
    properties: WioProperties,
    private val clock: Clock,
) {
    private val ttl: Duration = properties.odsay.cacheTtl
    private val maxEntries: Int = properties.odsay.cacheMaxEntries

    private val entries =
        object : LinkedHashMap<Key, Entry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>): Boolean = size > maxEntries
        }

    private data class Key(
        val originLat: Long,
        val originLng: Long,
        val destinationLat: Long,
        val destinationLng: Long,
    )

    private class Entry(
        val result: OdsaySearchResult,
        val storedAt: Instant,
    )

    private val enabled: Boolean get() = !ttl.isZero && !ttl.isNegative && maxEntries > 0

    /** 캐시에 살아 있는 결과가 있으면 그것을, 없으면 [fetch]를 불러 담고 돌려준다. */
    fun getOrFetch(
        origin: LatLng,
        destination: LatLng,
        fetch: () -> OdsaySearchResult,
    ): OdsaySearchResult {
        if (!enabled) return fetch()
        val key = Key(round(origin.lat), round(origin.lng), round(destination.lat), round(destination.lng))
        val now = clock.instant()
        synchronized(entries) {
            val hit = entries[key]
            if (hit != null) {
                val age = Duration.between(hit.storedAt, now)
                if (age < ttl) {
                    log.info { "ODsay route served from cache (age ${age.toMinutes()}m)" }
                    return hit.result
                }
                entries.remove(key)
            }
        }
        val result = fetch()
        synchronized(entries) { entries[key] = Entry(result, clock.instant()) }
        return result
    }

    fun size(): Int = synchronized(entries) { entries.size }

    fun clear() = synchronized(entries) { entries.clear() }

    private fun round(degrees: Double): Long = (degrees * SCALE).roundToLong()

    companion object {
        // 소수 5자리 ≈ 1.1m (위도 기준)
        private const val SCALE = 100_000.0
    }
}
