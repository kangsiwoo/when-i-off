package com.kangsiwoo.whenioff.planner.application

/** 요청은 맞지만 경로 후보를 만들 수 없다 (도시 간 이동 등, #105). `message`는 사용자에게 그대로 보일 한국어 문장. → 422 */
class UnplannableRouteException(
    message: String,
) : RuntimeException(message)
