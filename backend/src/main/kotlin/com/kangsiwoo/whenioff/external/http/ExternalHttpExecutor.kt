package com.kangsiwoo.whenioff.external.http

import com.kangsiwoo.whenioff.external.metrics.CallOutcome
import com.kangsiwoo.whenioff.external.metrics.ExternalCallLog
import com.kangsiwoo.whenioff.external.metrics.ExternalCallMetrics
import com.kangsiwoo.whenioff.external.metrics.ExternalSource
import io.github.oshai.kotlinlogging.KotlinLogging
import org.springframework.boot.http.client.ClientHttpRequestFactoryBuilder
import org.springframework.boot.http.client.ClientHttpRequestFactorySettings
import org.springframework.http.MediaType
import org.springframework.web.client.ResourceAccessException
import org.springframework.web.client.RestClient
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.Duration

private val log = KotlinLogging.logger {}

/** 응답 하나. `status == 0`이면 응답을 받지 못했다(연결 실패·타임아웃). */
data class ExternalResponse(
    val status: Int,
    val body: String,
    val elapsed: Duration = Duration.ZERO,
)

/**
 * 카카오 로컬·ODsay(#105)가 같이 쓰는 GET 실행기. TAGO/KLID 클라이언트의 재시도·기록 규칙을 그대로 따른다:
 *
 *  - 시도마다 시간을 재고, 응답 본문을 해석하지 않고도 실패로 정해지는 시도(응답 없음, 429/5xx)는 여기서 기록하고
 *    `maxRetries`까지 다시 부른다. 그 밖의 4xx는 다시 불러도 같으므로 바로 돌려준다
 *  - 마지막 응답은 봉투를 읽어야 성공/실패가 정해지므로 호출한 쪽이 [record]로 기록한다
 *  - 요청 URL은 로그에 남기지 않는다 — ODsay는 키가 쿼리에 들어간다
 *  - 응답 본문에서 [secrets](API 키)를 받는 즉시 가린다. 카카오는 키 형식이 틀리면 오류 메시지에 키를 그대로 돌려준다
 *    (`wrong appKey(…) format`, 2026-12 실측). 본문은 로그·예외 메시지·502 `detail`로 퍼지므로 맨 앞에서 막는다
 */
class ExternalHttpExecutor(
    private val restClient: RestClient,
    private val metrics: ExternalCallMetrics,
    private val source: ExternalSource,
    private val maxRetries: Int,
    private val retryBackoff: Duration,
    secrets: List<String> = emptyList(),
    private val sleeper: (Duration) -> Unit = { Thread.sleep(it.toMillis()) },
    private val nanoTime: () -> Long = System::nanoTime,
) {
    // 원래 값과 URL 인코딩/디코딩한 값을 모두 가린다 (키를 어느 형태로 넣었든, 상대가 어느 형태로 돌려주든).
    private val secretForms: List<String> =
        secrets
            .filter { it.isNotBlank() }
            .flatMap { s ->
                listOfNotNull(
                    s,
                    URLEncoder.encode(s, StandardCharsets.UTF_8),
                    runCatching { URLDecoder.decode(s, StandardCharsets.UTF_8) }.getOrNull(),
                )
            }.filter { it.length >= MIN_SECRET_LENGTH }
            .distinct()
            .sortedByDescending { it.length }

    /** [secrets]를 `[REDACTED]`로 바꾼다. */
    fun redact(text: String): String = secretForms.fold(text) { acc, s -> acc.replace(s, REDACTED) }

    /**
     * 재시도할 만한 실패가 [maxRetries]번 넘게 이어지면 [giveUp]이 만든 예외를 던진다. 그렇지 않으면 마지막 응답을
     * 돌려준다(2xx가 아닐 수도 있다 — 4xx 봉투에 오류 코드가 오는 API가 있어서 해석은 호출한 쪽이 한다).
     */
    fun get(
        op: String,
        uri: URI,
        headers: Map<String, String> = emptyMap(),
        giveUp: (ExternalResponse) -> RuntimeException,
    ): ExternalResponse {
        var attempt = 0
        while (true) {
            val started = nanoTime()
            var ioOutcome = CallOutcome.IO_ERROR
            val response =
                try {
                    execute(uri, headers)
                } catch (e: ResourceAccessException) {
                    ioOutcome = CallOutcome.of(e)
                    ExternalResponse(0, CallOutcome.describe(e))
                }.let { it.copy(body = redact(it.body), elapsed = Duration.ofNanos(nanoTime() - started)) }
            val retryable = response.status == 0 || response.status == 429 || response.status >= 500
            if (!retryable) return response
            val failure = if (response.status == 0) ioOutcome else CallOutcome.HTTP_ERROR
            metrics.record(source, op, response.elapsed, failure)
            if (attempt >= maxRetries) {
                ExternalCallLog.warn(
                    log,
                    source,
                    op,
                    failure,
                    "status=${response.status} gave up after ${attempt + 1} attempt(s): ${response.body.take(200)}",
                )
                throw giveUp(response)
            }
            attempt++
            val backoff = retryBackoff.multipliedBy(attempt.toLong())
            ExternalCallLog.warn(
                log,
                source,
                op,
                failure,
                "status=${response.status}; retry $attempt/$maxRetries after ${backoff.toMillis()}ms: " +
                    response.body.take(200),
            )
            sleeper(backoff)
        }
    }

    /** 봉투를 해석한 결과로 마지막 시도를 기록한다. 실패면 경고 로그도 남긴다. */
    fun record(
        op: String,
        response: ExternalResponse,
        outcome: CallOutcome,
        message: String = "",
    ) {
        metrics.record(source, op, response.elapsed, outcome)
        if (outcome.failure) {
            ExternalCallLog.warn(log, source, op, outcome, "status=${response.status} $message".trimEnd())
        }
    }

    private fun execute(
        uri: URI,
        headers: Map<String, String>,
    ): ExternalResponse =
        restClient
            .get()
            .uri(uri)
            .accept(MediaType.APPLICATION_JSON)
            .headers { h -> headers.forEach { (k, v) -> h.set(k, v) } }
            .exchange { _, response ->
                ExternalResponse(
                    status = response.statusCode.value(),
                    body = response.body.readAllBytes().toString(StandardCharsets.UTF_8),
                )
            } ?: ExternalResponse(0, "no response")

    companion object {
        const val REDACTED = "[REDACTED]"

        // 이보다 짧은 값은 키로 보지 않는다 (테스트용 짧은 값이 본문의 평범한 단어를 지우지 않게).
        private const val MIN_SECRET_LENGTH = 8

        /** TAGO/KLID 설정과 같은 방식으로 타임아웃이 걸린 RestClient를 만든다. */
        fun restClient(
            connectTimeout: Duration,
            readTimeout: Duration,
        ): RestClient {
            val settings =
                ClientHttpRequestFactorySettings
                    .defaults()
                    .withConnectTimeout(connectTimeout)
                    .withReadTimeout(readTimeout)
            return RestClient
                .builder()
                .requestFactory(ClientHttpRequestFactoryBuilder.detect().build(settings))
                .build()
        }
    }
}
