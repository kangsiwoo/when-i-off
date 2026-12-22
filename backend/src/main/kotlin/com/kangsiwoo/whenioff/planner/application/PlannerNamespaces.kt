package com.kangsiwoo.whenioff.planner.application

import com.kangsiwoo.whenioff.transit.domain.TransitMode

/**
 * 경로 후보(#105)로 만드는 노선·정류장의 외부 ID 네임스페이스 (`stdg_cd` 값, DATA_MODEL "외부 ID", ADR 0004).
 *
 *  - BUS: `ODSAY-P{BIS 제공지역 코드}` + 지역 ID(노선 `busLocalBlID`, 정류장 `localStationID`). 지역 ID를 그대로
 *    보관해야 나중에 TAGO(경기는 `GGB` + 그 값)·GBIS와 다시 검색하지 않고 이을 수 있다. 지역 ID가 없으면 `ODSAY` +
 *    ODsay 자체 ID(노선 `busID`, 정류장 `stationID`)
 *  - SUBWAY: `ODSAY-SUBWAY` + 노선은 `subwayCode`, 역은 ODsay `stationID`
 *  - GTX: GTX-A(`subwayCode` 91)는 시드 노선 `GTX-A`/`L09`와 시드 역(`GTX-A`/`X108`~`X111`, 이름으로 맞춘다)에 붙이고,
 *    한쪽이라도 시드에 없는 구간은 두 역 모두 `ODSAY-SUBWAY` + ODsay `stationID`로 만든다
 *
 * 경로 생성 요청은 클라이언트가 초안을 돌려보내는 것이라, 이 네임스페이스 밖의 키(예: TAGO `cityCode`)로는 만들거나
 * 붙이지 못하게 막는다.
 */
object PlannerNamespaces {
    const val ODSAY = "ODSAY"
    const val ODSAY_SUBWAY = "ODSAY-SUBWAY"
    const val GTX_A = "GTX-A"
    const val GTX_A_LINE_ID = "L09"

    /** ODsay `subwayCode`의 GTX-A. */
    const val GTX_A_SUBWAY_CODE = 91

    private val BUS = Regex("^ODSAY(-P\\d{1,4})?$")

    fun busProvider(providerCode: Int): String = "ODSAY-P$providerCode"

    /** 경로 플래너가 만든 버스 노선·정류장인가 (아직 TAGO에 잇지 않은 것, #107). */
    fun isPlannerBus(stdgCd: String?): Boolean = stdgCd != null && BUS.matches(stdgCd)

    fun lineAllowed(
        mode: TransitMode,
        stdgCd: String,
        externalId: String,
    ): Boolean =
        when (mode) {
            TransitMode.BUS -> BUS.matches(stdgCd)
            TransitMode.SUBWAY -> stdgCd == ODSAY_SUBWAY
            TransitMode.GTX -> stdgCd == GTX_A && externalId == GTX_A_LINE_ID
        }

    fun stopAllowed(
        mode: TransitMode,
        stdgCd: String,
    ): Boolean =
        when (mode) {
            TransitMode.BUS -> BUS.matches(stdgCd)
            TransitMode.SUBWAY -> stdgCd == ODSAY_SUBWAY
            TransitMode.GTX -> stdgCd == GTX_A || stdgCd == ODSAY_SUBWAY
        }

    /** 역 이름 비교용: 공백·괄호 설명·끝의 "역"을 뗀다 (`동탄역` = `동탄`, `구성(용인)` = `구성`). */
    fun normalizeStationName(name: String): String =
        name
            .replace(Regex("\\(.*?\\)"), "")
            .replace(Regex("\\s+"), "")
            .removeSuffix("역")
}
