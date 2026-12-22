package com.kangsiwoo.whenioff.route.domain

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Query
import org.springframework.data.repository.query.Param

interface RouteLegRepository : JpaRepository<RouteLeg, Long> {
    fun findByCommuteRouteOrderBySeqOrderAsc(commuteRoute: CommuteRoute): List<RouteLeg>

    /** 잠그고 지금 값을 읽는다. 다른 트랜잭션이 고치는 중이면 끝날 때까지 기다리고, 지워졌으면 null이다. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select l from RouteLeg l where l.id = :id")
    fun findByIdForUpdate(
        @Param("id") id: Long,
    ): RouteLeg?

    /**
     * 경로 상세용. TRANSIT 구간의 노선·정류장을 함께 읽는다 — 응답에 이름·좌표를 넣으므로(#36) 따로 읽으면
     * 구간 수만큼 쿼리가 늘어난다(N+1).
     */
    @Query(
        """
        select l from RouteLeg l
        left join fetch l.transitLine
        left join fetch l.boardStop
        left join fetch l.alightStop
        where l.commuteRoute = :route
        order by l.seqOrder asc
        """,
    )
    fun findWithTransitByCommuteRoute(
        @Param("route") route: CommuteRoute,
    ): List<RouteLeg>

    /** 구간 하나를 노선·정류장과 함께. 그 사용자의 경로에 속한 구간이 아니면 null — 없는 구간과 구분하지 않는다. */
    @Query(
        """
        select l from RouteLeg l
        left join fetch l.transitLine
        left join fetch l.boardStop
        left join fetch l.alightStop
        where l.id = :id and l.commuteRoute.user.id = :userId
        """,
    )
    fun findWithTransitByIdAndUserId(
        @Param("id") id: Long,
        @Param("userId") userId: Long,
    ): RouteLeg?

    @Query(
        """
        select l from RouteLeg l
        join fetch l.commuteRoute r
        left join fetch l.transitLine
        left join fetch l.boardStop
        left join fetch l.alightStop
        where r.isActive = true and l.legType = :legType
        """,
    )
    fun findActiveByLegType(
        @Param("legType") legType: LegType,
    ): List<RouteLeg>

    @Query(
        """
        select l.id from route_legs l
        where l.id in (:ids)
          and (exists (select 1 from boarding_attempts b where b.route_leg_id = l.id)
            or exists (select 1 from walking_segments w where w.route_leg_id = l.id)
            or exists (select 1 from user_walking_profile p where p.route_leg_id = l.id))
        """,
        nativeQuery = true,
    )
    fun findIdsWithMeasurements(
        @Param("ids") ids: Collection<Long>,
    ): List<Long>
}
