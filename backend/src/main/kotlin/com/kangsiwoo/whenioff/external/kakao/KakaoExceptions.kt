package com.kangsiwoo.whenioff.external.kakao

sealed class KakaoException(
    message: String,
) : RuntimeException(message)

/**
 * 카카오가 오류 봉투로 답했다. 형식이 둘이다 — `{"code":-10,"msg":"API limit has been exceeded."}`(-401 잘못된 키,
 * -3 허용되지 않은 API …)와 `{"errorType":"NotAuthorizedError","message":"…"}`. 앞의 것은 [code]에 숫자 문자열,
 * 뒤의 것은 `errorType`이 들어간다.
 */
class KakaoApiException(
    val status: Int,
    val code: String,
    val msg: String,
) : KakaoException("Kakao $code (HTTP $status): $msg")

/** 오류 봉투조차 아닌 응답(평문 5xx, 비JSON) 또는 재시도를 다 쓴 실패. */
class KakaoGatewayException(
    val status: Int,
    val body: String,
) : KakaoException("Kakao gateway HTTP $status: ${body.take(200)}")

class KakaoNotConfiguredException : KakaoException("Kakao REST API key is not configured (KAKAO_REST_API_KEY)")
