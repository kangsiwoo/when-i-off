package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.common.config.WioProperties
import com.kangsiwoo.whenioff.common.geo.LatLng
import com.kangsiwoo.whenioff.external.odsay.OdsaySearchResult
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.stereotype.Component
import java.time.Clock
import java.time.Duration
import java.time.Instant
import kotlin.math.cos
import kotlin.math.floor

private val log = KotlinLogging.logger {}

/**
 * ODsay 경로 검색 결과 캐시 (#105). Basic은 일 30회라, 같은 출발·도착을 다시 찾을 때(새로고침, 후보를 다시 보러 옴)
 * 한도를 쓰지 않게 한다.
 *
 *  - 메모리에만 둔다. backend를 다시 띄우면 비워진다 — ODsay 약관이 결과 저장을 제한하고(4.5.10), 노선 개편으로
 *    결과가 바뀌기도 하니 짧고 휘발성으로 둔다. 기본 24시간, 최대 200건(오래 안 쓴 것부터 뺀다)
 *  - 키는 출발·도착이 속한 **구역**이다. 위경도를 `cache-cell-m`(기본 100m) 격자로 나눠, 같은 칸끼리는 같은 결과를 쓴다
 *    (주소로 고르든 건물 이름으로 고르든, 옆 건물이든). 경계 양쪽은 가까워도 다른 칸이다
 *  - 다른 점의 결과를 빌려 쓰므로 첫·마지막 도보의 거리·시간은 처음 찾은 점 기준이라 칸 크기만큼 어긋날 수 있다.
 *    도보 시작·끝 좌표는 변환기가 이번 요청의 좌표로 채운다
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
    private val latStep: Double = properties.odsay.cacheCellM / METERS_PER_DEGREE

    private val entries =
        object : LinkedHashMap<Key, Entry>(16, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Key, Entry>): Boolean = size > maxEntries
        }

    private data class Key(
        val origin: Cell,
        val destination: Cell,
    )

    internal data class Cell(
        val lat: Long,
        val lng: Long,
    )

    private class Entry(
        val result: OdsaySearchResult,
        val storedAt: Instant,
    )

    private val enabled: Boolean get() = !ttl.isZero && !ttl.isNegative && maxEntries > 0 && latStep > 0

    /** 캐시에 살아 있는 결과가 있으면 그것을, 없으면 [fetch]를 불러 담고 돌려준다. */
    fun getOrFetch(
        origin: LatLng,
        destination: LatLng,
        fetch: () -> OdsaySearchResult,
    ): OdsaySearchResult {
        if (!enabled) return fetch()
        val key = Key(cellOf(origin), cellOf(destination))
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

    /**
     * 점이 속한 격자 칸. 위도는 `cache-cell-m` 간격으로 자르고, 경도 간격은 그 위도 줄의 가운데에서 같은 거리가 되게
     * 넓힌다(위도 37°에서 경도 1°는 약 89km). 같은 위도 줄 안에서는 경도 간격이 같아야 하므로 점이 아니라 줄 가운데 위도를 쓴다.
     */
    internal fun cellOf(point: LatLng): Cell {
        val latIndex = floor(point.lat / latStep).toLong()
        val rowCenterLat = (latIndex + 0.5) * latStep
        val lngStep = latStep / cos(Math.toRadians(rowCenterLat))
        return Cell(latIndex, floor(point.lng / lngStep).toLong())
    }

    companion object {
        // 위도 1°의 길이(평균). 격자 칸 크기를 도 단위로 바꿀 때만 쓰므로 이 정도 정밀도면 된다
        private const val METERS_PER_DEGREE = 111_320.0
    }
}
