package com.kangsiwoo.whenioff.planner.api

import com.kangsiwoo.whenioff.planner.application.UnplannableRouteException
import org.springframework.core.Ordered
import org.springframework.core.annotation.Order
import org.springframework.http.HttpStatus
import org.springframework.http.ProblemDetail
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

@RestControllerAdvice
@Order(Ordered.HIGHEST_PRECEDENCE)
class PlannerExceptionAdvice {
    @ExceptionHandler(UnplannableRouteException::class)
    fun handleUnplannable(e: UnplannableRouteException): ProblemDetail =
        ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, e.message ?: "unplannable route").apply {
            title = "Unprocessable Entity"
        }
}
