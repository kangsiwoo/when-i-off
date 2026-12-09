package com.kangsiwoo.whenioff.external.odsay

sealed class OdsayException(
    message: String,
) : RuntimeException(message)

/**
 * ODsay가 오류 봉투로 답했다 (HTTP는 보통 200). 두 형식이 있다 —
 * `{"error":{"code":"-98","msg":"출, 도착지가 700m이내입니다."}}`와
 * `{"error":[{"code":"500","message":"[ApiKeyAuthFailed] ApiKey authentication failed."}]}`.
 * `code`는 문자열이나 숫자로 오므로 문자열로 읽는다.
 */
class OdsayApiException(
    val code: String,
    val msg: String,
) : OdsayException("ODsay $code: $msg") {
    /** 요청은 맞는데 그 두 지점으로는 경로를 만들 수 없다는 뜻의 코드 (사용자에게 그대로 알릴 것). */
    val isNoRoute: Boolean get() = code in NO_ROUTE_CODES

    companion object {
        /** -98 700m 이내, -99 결과 없음, 3/4/5 출발·도착 정류장 없음, 6 서비스 지역 아님. */
        val NO_ROUTE_CODES = setOf("-98", "-99", "3", "4", "5", "6")
    }
}

/** 오류 봉투조차 아닌 응답(평문, 비JSON, `result` 없음) 또는 재시도를 다 쓴 실패. */
class OdsayGatewayException(
    val status: Int,
    val body: String,
) : OdsayException("ODsay gateway HTTP $status: ${body.take(200)}")

class OdsayNotConfiguredException : OdsayException("ODsay API key is not configured (ODSAY_API_KEY)")
