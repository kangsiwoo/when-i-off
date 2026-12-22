package com.kangsiwoo.whenioff.route.application

import com.kangsiwoo.whenioff.common.api.BadRequestException
import com.kangsiwoo.whenioff.common.api.NotFoundException
import com.kangsiwoo.whenioff.common.auth.DefaultUser
import com.kangsiwoo.whenioff.route.api.InferredArrivalResponse
import com.kangsiwoo.whenioff.route.api.LeadTimeCalibrationRowResponse
import com.kangsiwoo.whenioff.route.api.LegArrivalAccuracyResponse
import com.kangsiwoo.whenioff.route.domain.LegType
import com.kangsiwoo.whenioff.route.domain.RouteLegRepository
import com.kangsiwoo.whenioff.transit.domain.TransitArrivalPollRepository
import com.kangsiwoo.whenioff.transit.domain.TransitInferredArrivalRepository
import com.kangsiwoo.whenioff.transit.domain.TransitLeadTimeCalibrationRepository
import com.kangsiwoo.whenioff.transit.domain.TransitLine
import com.kangsiwoo.whenioff.transit.domain.TransitMode
import com.kangsiwoo.whenioff.transit.domain.TransitStop
import org.springframework.data.domain.Limit
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration

/**
 * TRANSIT 구간의 도착 수집 상태와 예측 정확도 (#118). 조회 기록은 폴러가, 추정 도착과 남은 시간별 보정은 analytics가
 * 쓰고 여기서는 읽기만 한다. 구간이 몇 개든, 쌓인 행이 몇이든 쿼리는 구간 하나에 다섯 개다.
 */
@Service
@Transactional(readOnly = true)
class LegArrivalAccuracyService(
    private val routeLegRepository: RouteLegRepository,
    private val pollRepository: TransitArrivalPollRepository,
    private val inferredArrivalRepository: TransitInferredArrivalRepository,
    private val leadTimeRepository: TransitLeadTimeCalibrationRepository,
    private val clock: Clock,
) {
    fun accuracy(legId: Long): LegArrivalAccuracyResponse {
        val leg =
            routeLegRepository.findWithTransitByIdAndUserId(legId, DefaultUser.ID)
                ?: throw NotFoundException("route leg $legId not found")
        if (leg.legType != LegType.TRANSIT) {
            throw BadRequestException("arrival accuracy is only available for a TRANSIT leg")
        }
        // TRANSIT 구간의 노선·승차 정류장은 route_legs의 CHECK 제약이 보장한다.
        val line = leg.transitLine!!
        val board = leg.boardStop!!
        val lineId = line.id!!
        val stopId = board.id!!

        val now = clock.instant()
        val lastPoll = pollRepository.findFirstByTransitLineIdAndStopIdOrderByPolledAtDesc(lineId, stopId)
        val polls =
            pollRepository.countByTransitLineIdAndStopIdAndPolledAtGreaterThanEqual(
                lineId,
                stopId,
                now.minus(POLL_COUNT_WINDOW),
            )
        return LegArrivalAccuracyResponse(
            routeLegId = leg.id!!,
            generatedAt = now,
            realtime = isPollable(line, board),
            lastPolledAt = lastPoll?.polledAt,
            lastPollVehicleCount = lastPoll?.vehicleCount,
            pollsLast24h = polls.toInt(),
            recentArrivals =
                inferredArrivalRepository
                    .findByTransitLineIdAndStopIdOrderByArrivedAtDescSeqDesc(
                        lineId,
                        stopId,
                        Limit.of(RECENT_ARRIVALS),
                    ).map(InferredArrivalResponse::from),
            leadTimeRows =
                leadTimeRepository
                    .findByTransitLineIdAndStopIdOrderByLeadStartSecAsc(lineId, stopId)
                    .map(LeadTimeCalibrationRowResponse::from),
        )
    }

    /** `PollingCycleService`·`TagoArrivalPredictionProvider`가 조회 대상을 고르는 조건과 같다. 바꿀 때는 같이 바꾼다. */
    private fun isPollable(
        line: TransitLine,
        board: TransitStop,
    ): Boolean =
        line.mode == TransitMode.BUS &&
            line.hasRealtimeApi &&
            line.stdgCd != null &&
            line.externalId != null &&
            board.externalId != null

    companion object {
        const val RECENT_ARRIVALS = 20
        private val POLL_COUNT_WINDOW: Duration = Duration.ofHours(24)
    }
}
