# backend

Kotlin + Spring Boot 3.5, JDK 21, PostgreSQL 16, Flyway. 설계는 [`docs/`](../docs) 참고
(특히 [API.md](../docs/API.md), [DATA_MODEL.md](../docs/DATA_MODEL.md), [ARCHITECTURE.md](../docs/ARCHITECTURE.md)).

## 로컬 실행

두 가지 방법이 있다. **그냥 돌려보고 싶으면 A**, 코드를 고쳐가며 개발하려면 B.

### A. compose로 통째로 (Postgres + backend)

```bash
# 1. 환경변수. 루트의 .env.example을 복사해서 채운다
cp .env.example .env          # WIO_API_TOKEN·WIO_DB_PASSWORD는 아무 문자열, TAGO/KLID 키는 있으면 그대로 넣는다

# 2. 빌드 + 기동 (Flyway가 V1 스키마 + V2 기본 사용자를 적용)
docker compose up -d --build

docker compose ps             # backend가 healthy가 될 때까지 기다린다 (첫 빌드는 몇 분)
docker compose logs -f backend
```

`WIO_API_TOKEN`이나 `WIO_DB_PASSWORD`가 비어 있으면 compose가 바로 실패한다 (앱이 뜬 뒤 401·인증 실패로 헤매지 않게).
Postgres 계정은 `.env`의 `WIO_DB_USER`/`WIO_DB_PASSWORD`로 **최초 기동 때만** 만들어진다. 볼륨이 이미 있으면 비밀번호를
바꿔도 반영되지 않으니 `ALTER USER`로 맞추거나 `docker compose down -v`로 볼륨을 지운다(데이터도 지워진다).
5432·8080은 `127.0.0.1`에만 바인딩된다. 폰 등 다른 기기에서 붙이려면 TLS 리버스 프록시를 앞에 둔다.
TAGO/KLID 키는 없어도 뜨고, 관리 동기화 API만 `503`이 된다.

### B. DB만 컨테이너로, 앱은 로컬에서 (개발용)

```bash
docker compose up -d postgres
cp .env.example .env
set -a; . ./.env; set +a      # 또는 IDE 실행 설정에 넣는다
cd backend
./gradlew bootRun --args='--spring.profiles.active=local'
```

정지는 `docker compose down`, 데이터까지 지우려면 `docker compose down -v`.

Docker 없이 항상 켜 두는 서버에 올리려면 [`ops/homeserver`](../ops/homeserver/README.md).

- Health: `http://localhost:8080/actuator/health` (인증 없음)
- Swagger UI: `http://localhost:8080/swagger-ui.html` (OpenAPI JSON `/v3/api-docs`)
- API를 바꾸면 `./gradlew exportOpenApi`로 `desktop/openapi.json`을 다시 쓰고 desktop 타입도 재생성한다
  ([desktop/README.md](../desktop/README.md#api-타입-재생성)). 낡은 스펙은 backend-ci가 잡는다.
- API 호출은 전부 `X-Api-Token: $WIO_API_TOKEN` 헤더 필요:
  ```bash
  curl -s -H "X-Api-Token: $WIO_API_TOKEN" localhost:8080/api/v1/commute-routes
  ```

설정 키(`src/main/resources/application.yml`):

| 키 | 환경변수 | 기본값 | 의미 |
|---|---|---|---|
| `spring.datasource.*` | `WIO_DB_URL`, `WIO_DB_USER`, `WIO_DB_PASSWORD` | `jdbc:postgresql://localhost:5432/when_i_off`, `wio`/`wio` | DB. compose의 Postgres 비밀번호는 `.env`의 값이라 bootRun 때도 `.env`를 읽어 맞춘다 |
| `spring.datasource.url` (`test` 프로필) | `WIO_TEST_DB_URL` | `jdbc:postgresql://localhost:5432/when_i_off_test` | 테스트 DB. 이름이 `_test`로 끝나야 한다 |
| `wio.api-token` | `WIO_API_TOKEN` | (필수) | 고정 API 토큰 |
| `wio.tago.service-key` | `TAGO_BUS_API` | 빈 문자열 | TAGO 버스노선정보/버스도착정보 공용 서비스 키 (Decoding/Encoding 둘 다 가능) |
| `wio.tago.connect-timeout` / `read-timeout` / `max-retries` / `retry-backoff` | | 5s / 20s / 2 / 500ms | TAGO 클라이언트 |
| `wio.klid.signal.service-key` | `REALTIME_TREFFIC_LIGHT_API` | 빈 문자열 | KLID 신호등 `rti` 서비스 키 (Decoding/Encoding 둘 다 가능) |
| `wio.klid.connect-timeout` / `read-timeout` / `max-retries` / `retry-backoff` | | 5s / 20s / 2 / 500ms | KLID 클라이언트 |
| `wio.tago.daily-limit` / `wio.klid.daily-limit` | `WIO_TAGO_DAILY_LIMIT` / `WIO_KLID_DAILY_LIMIT` | 1000 / 5000 | 오퍼레이션마다의 일 호출 한도. 운영 조회의 사용률 분모일 뿐 호출을 막지 않는다 (아래 "운영 메트릭") |
| `wio.tago.daily-limit-overrides.<op>` / `wio.klid.daily-limit-overrides.<op>` | | 없음 | 일부 op만 한도가 다를 때 |
| `wio.kakao.rest-api-key` | `KAKAO_REST_API_KEY` | 빈 문자열 | 카카오 로컬(주소·장소 검색, #105) REST API 키. 비면 `GET /places`만 503 |
| `wio.kakao.connect-timeout` / `read-timeout` / `max-retries` / `retry-backoff` | | 3s / 5s / 1 / 300ms | 카카오 클라이언트 |
| `wio.odsay.api-key` | `ODSAY_API_KEY` | 빈 문자열 | ODsay 대중교통 길찾기(경로 후보, #105) **서버** 키. 비면 `GET /route-planner/candidates`만 503. 호출하는 공인 IP를 ODsay 콘솔에 등록해야 한다 |
| `wio.odsay.connect-timeout` / `read-timeout` / `max-retries` / `retry-backoff` | | 5s / 10s / 1 / 500ms | ODsay 클라이언트 |
| `wio.odsay.cache-ttl` / `cache-max-entries` / `cache-cell-m` | `WIO_ODSAY_CACHE_TTL` / / `WIO_ODSAY_CACHE_CELL_M` | 24h / 200 / 100 | 경로 결과를 메모리에 두는 시간·최대 건수와 키 격자 칸 크기(m) — 출발·도착이 각각 같은 칸이면 같은 결과를 쓴다(한도 절약, `OdsayResultCache`). 시간이나 칸 크기를 0으로 두면 끈다 |
| `wio.kakao.daily-limit` / `wio.odsay.daily-limit` | `WIO_KAKAO_DAILY_LIMIT` / `WIO_ODSAY_DAILY_LIMIT` | 100000 / 30 | 무료 일 한도(카카오는 API마다, ODsay Basic은 30회). 운영 조회의 사용률 분모일 뿐 호출을 막지 않는다 |
| `logging.structured.format.console` | `WIO_LOG_FORMAT=json` | 텍스트 | `json`이면 ECS JSON 한 줄 로그 (아래 "운영 메트릭") |
| `wio.polling.enabled` | | `false` | 실시간 폴링 스케줄러 on/off |
| `wio.polling.interval-ms` | | 60000 | 폴링 간격 |
| `wio.polling.windows` | | `06:30-09:30,17:30-20:30` | 폴링하는 시간대 (KST) |
| `wio.retention.enabled` | `WIO_RETENTION_ENABLED` | `false` | 보관 정책 정리 스케줄 on/off (아래 "보관 정책과 백업") |
| `wio.retention.cron` | `WIO_RETENTION_CRON` | `0 30 4 * * *` | 정리 시각 (Spring 6필드 cron, KST). analytics 03:00 배치 뒤 |
| `wio.retention.dry-run` | `WIO_RETENTION_DRY_RUN` | `false` | 지울 행 수만 로그로 남기고 지우지 않는다 |
| `wio.retention.gps-days` | | 90 | 도보 구간이 파생된 trip의 GPS, trip 없는 상시 수집분 |
| `wio.retention.gps-underived-days` | | 365 | 도보 구간이 하나도 파생되지 않은 trip의 GPS 상한 (`gps-days` 이상) |
| `wio.retention.observation-days` | | 365 | `transit_arrival_observations`, `transit_arrival_polls` |
| `wio.retention.signal-state-days` | | 30 | `traffic_signal_states` |
| `wio.retention.batch-size` | | 5000 | DELETE 한 문(=한 커밋)이 지우는 최대 행 수 |

키는 환경변수로만 받는다. 값은 커밋·로그·채팅에 남기지 않는다.

## 운영 메트릭 (#76)

외부 API(TAGO/KLID) HTTP **시도마다**(재시도 포함) 하나씩 기록한다:

- Micrometer Timer `wio.external.calls{source=tago|klid, op, outcome}` — `outcome`은 `success`(KLID `K3` NODATA 포함),
  `http_error`(2xx가 아니고 결과 코드를 못 읽음: 평문 403, 429/5xx), `api_error`(결과 코드가 비정상 — 미등록 키
  `30`처럼 HTTP 403에 결과 코드 JSON이 와도 여기, 2xx인데 봉투를 못 읽어도 여기), `timeout`, `io_error`.
  재시도는 시도마다 따로 세고 `attempt` 태그는 없다(재시도도 한도를 쓰므로 한도와 같은 기준). 키가 없어 부르지 않은
  것은 세지 않는다. 예전의 `wio.tago.calls`/`wio.klid.calls` 카운터는 이것으로 대체했다
- 메모리 집계(`ExternalCallStore`): (소스, op)마다 **오늘(KST 자정부터)** 과 **최근 1시간(분 단위 60칸)** 의 호출·실패·
  결과별 수와 p50/p95 지연(로그 눈금 히스토그램, 상대 오차 9% 안). 폴링 결과의 `tagoCallsToday`/`klidCallsToday`도
  여기서 온다. **재시작하면 비어 시작한다**

Actuator 메트릭 엔드포인트는 인증 없이 열리므로 노출하지 않는다(`health,info`만). 대신 토큰이 필요한 조회 API가 있다:

```bash
curl -s -H "X-Api-Token: $WIO_API_TOKEN" localhost:8080/api/v1/admin/ops/external-apis | jq
```

소스·op별 오늘/최근 1시간의 `calls`, `failures`, `failureRate`, `p50Ms`/`p95Ms`, `outcomes`와 일 한도 사용률
(`quota.used / quota.dailyLimit`), 폴링(켜짐, 창, 마지막 사이클 시각·결과·실패 코드)과 보관 정리(켜짐, dry-run, cron,
다음 실행, 마지막 실행의 테이블별 행 수) 상태. desktop "운영" 화면이 이것을 그린다. Redis 도입 여부를 다시 판단하는
기준이 이 값들이다 ([ADR 0002](../docs/adr/0002-redis-not-yet.md)).

**구조화 로그**: `WIO_LOG_FORMAT=json`이면 콘솔 로그가 Spring Boot 기본 지원 ECS JSON 한 줄이 된다(기본은 지금 텍스트,
그 밖의 값이면 시작이 멈춘다). 외부 호출 실패·재시도 로그는 `source`/`op`/`outcome`을 MDC 필드로 싣고 텍스트 로그에서도
보이게 메시지에 `key=value`로 쓴다. 로그에는 요청 URL(= `serviceKey`)을 남기지 않는다.

```bash
WIO_LOG_FORMAT=json ./gradlew bootRun
# {"@timestamp":"…","log":{"level":"WARN","logger":"…TagoHttpClient"},"source":"tago","op":"getRouteNoList",
#  "outcome":"api_error","message":"external call failed: source=tago op=getRouteNoList outcome=api_error status=403 …",…}
```

## 보관 정책과 백업

폴링·GPS 원본은 매일 쌓인다. 기본으로는 아무것도 지우지 않고, 켜면 매일 04:30(KST)에 오래된 행을 지운다.
무엇을 언제 지우는지는 [DATA_MODEL.md "보관 정책"](../docs/DATA_MODEL.md#보관-정책)이 진실이다.

```bash
# 처음엔 dry-run으로 지울 양만 본다 (시작 로그에 설정, 실행 때 규칙별 건수)
WIO_RETENTION_ENABLED=true WIO_RETENTION_DRY_RUN=true docker compose up -d backend
docker compose logs backend | grep retention
#   retention scheduled: cron '0 30 4 * * *' (KST), dry-run true, gps 90d (underived trips 365d), ...
#   retention dry-run gps_traces[derived-trip] older than 90d (< 2026-07-03T19:30:00Z): would delete 1234
# 확인했으면 .env에 WIO_RETENTION_ENABLED=true만 두고 다시 올린다
```

- 규칙마다 `deleted N in k batch(es)` 로그, 끝에 테이블별 합계 한 줄. Micrometer 카운터
  `wio.retention.deleted{table,rule}`도 올린다 (`/actuator/metrics`는 인증 없이 열리므로 기본 노출하지 않는다.
  보려면 `MANAGEMENT_ENDPOINTS_WEB_EXPOSURE_INCLUDE=health,info,metrics`로 잠깐 연다)
- 지금 바로 한 번 돌려 보려면 관리 API 대신 cron을 당긴다: `WIO_RETENTION_CRON='0 */1 * * * *'`(매분) — 확인 뒤 되돌린다
- 중간에 실패해도 배치마다 커밋하므로 그때까지 지운 행은 남고, 다음 실행이 이어서 지운다

**백업**: [`ops/backup/pg_dump.sh`](../ops/backup/pg_dump.sh)가 `pg_dump -Fc` 한 파일을 만들고 최신 N개만 남긴다.
설정은 전부 환경변수(`WIO_BACKUP_DIR`, `WIO_BACKUP_KEEP`=14, `WIO_BACKUP_MODE`=`compose`|`host` 등, 스크립트 머리말)다.
비밀번호는 스크립트·cron에 쓰지 않는다 — compose 모드는 컨테이너 안 로컬 소켓이라 필요 없고, host 모드는
`PGPASSWORD`/`~/.pgpass`를 읽는다. cron 예시는 [`ops/backup/cron.example`](../ops/backup/cron.example)(04:00, 정리 전).

```bash
WIO_BACKUP_DIR=/var/backups/when-i-off ops/backup/pg_dump.sh            # compose의 postgres 컨테이너에서 덤프
PGHOST=localhost WIO_BACKUP_MODE=host WIO_BACKUP_DIR=~/wio-backups ops/backup/pg_dump.sh

pg_restore --list /var/backups/when-i-off/when_i_off-20261001T190000Z.dump | head   # 덤프 확인
# 복구 (빈 DB 또는 덮어쓰기). compose면: docker compose exec -T postgres pg_restore -U wio -d when_i_off --clean --if-exists < 파일
pg_restore -h localhost -U wio -d when_i_off --clean --if-exists --no-owner /var/backups/when-i-off/<파일>.dump
```

## 테스트

`./gradlew check`가 CI 게이트다 (ktlint + 테스트). 커밋 전에 `./gradlew ktlintFormat`을 먼저 돌린다.

통합 테스트는 **Testcontainers를 쓰지 않고** 실제 로컬 PostgreSQL에 붙는다 (`test` 프로필,
Docker가 없는 환경에서도 돌게). 테스트는 각 테스트 전에 테이블을 `TRUNCATE ... CASCADE`로 비우므로
**개발용 DB와 다른 DB**를 쓴다. `test` 프로필은 `WIO_DB_URL`이 아니라 `WIO_TEST_DB_URL`을 읽고,
기본값은 `jdbc:postgresql://localhost:5432/when_i_off_test`다. 붙은 DB의 `current_database()`가
`_test`로 끝나지 않으면 테스트 컨텍스트가 Flyway보다 먼저 실패한다(`support/TestDatabaseGuard`).

```bash
# compose를 쓰면 when_i_off_test는 최초 기동 때 자동으로 만들어진다
# (docker/postgres-init/01-create-test-db.sh). 이미 볼륨이 있던 환경이라 없다면 직접:
docker compose exec postgres sh -c 'psql -U "$POSTGRES_USER" -d when_i_off -c "CREATE DATABASE when_i_off_test OWNER \"$POSTGRES_USER\";"'

# Docker가 없으면 (예: 리눅스에 postgresql 패키지 설치)
service postgresql start
su postgres -c "psql -c \"CREATE USER wio WITH PASSWORD 'wio' CREATEDB;\""
su postgres -c "psql -c \"CREATE DATABASE when_i_off_test OWNER wio;\""

# 실행. 비밀번호는 compose면 .env의 WIO_DB_PASSWORD, 위 패키지 설치면 'wio'
cd backend
WIO_TEST_DB_URL=jdbc:postgresql://localhost:5432/when_i_off_test WIO_DB_USER=wio WIO_DB_PASSWORD="$WIO_DB_PASSWORD" \
  ./gradlew ktlintFormat check
```

- 외부 API(TAGO/KLID)는 테스트에서 절대 호출하지 않는다. 응답 fixture + okhttp `MockWebServer`로 대체
- 테스트 리포트: `build/reports/tests/test/index.html`

## TAGO(버스)/KLID(신호등) 동기화 — 마스터 + 폴링 how-to

버스는 TAGO, 신호등은 KLID를 쓴다 (왜 나뉘었는지는 [ADR 0001](../docs/adr/0001-tago-bus-arrival-prediction.md)).
공공데이터포털에서 각각 활용신청:
- 버스: 국토교통부 (TAGO) 버스도착정보(`15098530`) + 버스노선정보(`15098529`, 같은 계정 키로
  같이 쓸 수 있는 경우가 많다) → `TAGO_BUS_API`
- 신호등: KLID 교통안전 신호등 실시간 정보 (`apis.data.go.kr/B551982/rti`) → `REALTIME_TREFFIC_LIGHT_API`

TAGO는 노선번호(`routeNo`)+도시코드(`cityCode`)로 노선 하나를 검색해서 등록하는 방식이고,
KLID 신호등은 `stdgCd`(법정동 시도코드 10자리) 단위로 그 지자체 전체를 받는다. 자주 쓰는
KLID `stdgCd`: 서울 `1100000000`, 성남 `4113000000`, 화성 `4159000000`. TAGO `cityCode`는
`getCtyCodeList`로 조회한다(코드 체계가 KLID `stdgCd`와 다르다) — 화성 `31240`, 성남 `31020`,
수원 `31010`, 용인 `31190`. 서울은 TAGO에 없다.

```bash
T="X-Api-Token: $WIO_API_TOKEN"; B=localhost:8080/api/v1/admin/sync

# 1. 버스 노선 등록: 도시코드 + 노선번호로 검색해 노선/정류장/경유순서를 upsert
curl -s -X POST -H "$T" "$B/tago/bus-route?cityCode=<TAGO cityCode>&routeNo=<노선번호>"
# 2. 신호등 마스터: 교차로 (crsrd_map_info) → traffic_signals
curl -s -X POST -H "$T" "$B/klid/intersections?stdgCd=1100000000"
# 3. 데스크탑/curl로 경로를 등록한다 (노선·정류장·교차로 ID는 위 결과에서 검색)
# 4. 폴링 1회 수동 실행 (활성 구간/지자체만 대상). 응답의 fetched/upserted/skipped로 동작 확인
curl -s -X POST -H "$T" "$B/tago/bus-arrivals"
curl -s -X POST -H "$T" "$B/klid/signal-states"
# 5. 상시 폴링은 설정으로 켠다 (출퇴근 창 안에서만 돈다)
#    WIO_POLLING_ENABLED=true  또는 application.yml의 wio.polling.enabled: true
curl -s -H "$T" localhost:8080/api/v1/admin/sync/status
```

관리 API는 아직 계약 단계인 것이 있다. 현재 구현 여부는 Swagger UI가 진실 ([API.md](../docs/API.md)의 상태 열 참고).

KLID 호출 한도(개발계정 일 5,000회 수준) 안에 있으려면 활성 경로가 없는 지자체는 폴링하지
않고, 창 밖에서는 스케줄러가 쉰다. 지자체의 `totalCount`가 1,000을 넘으면 페이지 수만큼
호출이 늘어난다. TAGO는 지자체가 아니라 등록한 노선/정류장 수만큼 호출하므로 이 문제가 없다.

## 실제 키를 받은 첫 세션의 확인 체크리스트

### TAGO(버스) — #17에서 확인 완료 (2026-10)
처음엔 포털 Swagger 설명만으로 작성했던 어댑터를 실 키로 대조해 고쳤다. 결과와 응답 규약은
[ARCHITECTURE.md](../docs/ARCHITECTURE.md) "TAGO 응답 규약"·"커버리지", 결론은
[ADR 0001](../docs/adr/0001-tago-bus-arrival-prediction.md) "실 키 검증 결과".

1. ✔ `cityCode`(`getCtyCodeList`): 화성 `31240`, 성남 `31020`, 수원 `31010`, 용인 `31190`.
   **서울은 목록에 없다.** (KLID `stdgCd`와 다른 체계)
2. ✔ `_type=json`이 맞고 `response` 래퍼가 있다. 0건은 `"items":""`, 1건은 `item`이 배열이 아니라 객체
3. ✔ `getRouteNoList`는 부분일치(포함) 검색 — 동기화는 번호가 정확히 같은 것만 등록하고, 없으면
   404에 후보 번호를 나열한다. `routeNo`를 빼면 그 도시 노선 전체가 온다
4. ✔ 도착예측 오퍼레이션 이름은 `getSttnAcctoSpcifyRouteBusArvlPrearngeInfoList`(**`Spcify`**).
   `Specify`로 보내면 `400 NO_OPENAPI_SERVICE_ERROR`(12)
5. ✔ 화성/동탄·성남 정류장 도착예측은 채워진다. **경기 광역버스의 서울 구간 정류장은 항상 0건** —
   서울 승차 구간은 GBIS 병행 검토가 남아 있다 (ADR 0001 "후속")
6. ✔ fixture(`src/test/resources/fixtures/tago/`)는 실 응답으로 교체했다(키 없음, 공개 정류장 이름뿐,
   정류소 목록만 일부 잘라내고 `totalCount`를 맞춤)
7. 키 인코딩은 KLID와 같은 규칙(Decoding/Encoding 아무거나, `%` 있으면 그대로 전송). `.env`의
   `TAGO_BUS_API`는 계정 인증키라 `PRECISE_BUS_API`와 같은 값이어도 된다

다시 확인할 때(커버리지가 바뀌었는지 등)는 키를 출력하지 않게 아래처럼 부른다. 게이트웨이가 가끔
연결을 끊으므로(curl exit 35 / HTTP 000) 실패하면 잠시 뒤 다시 부른다.

```bash
K="$TAGO_BUS_API"; B=https://apis.data.go.kr/1613000
# 노선 검색 → routeId
curl -sG "$B/BusRouteInfoInqireService/getRouteNoList" --data-urlencode "serviceKey=$K" \
  -d cityCode=31240 -d routeNo=4108 -d _type=json -d numOfRows=1000
# 노선 경유 정류소 → nodeId (경기 노선은 updowncd 없음, (미정차) 통과 지점 섞임)
curl -sG "$B/BusRouteInfoInqireService/getRouteAcctoThrghSttnList" --data-urlencode "serviceKey=$K" \
  -d cityCode=31240 -d routeId=GGB233000270 -d _type=json -d numOfRows=1000
# 정류장 하나 + 노선 하나 도착예측 (cityCode는 노선을 찾은 도시)
curl -sG "$B/ArvlInfoInqireService/getSttnAcctoSpcifyRouteBusArvlPrearngeInfoList" --data-urlencode "serviceKey=$K" \
  -d cityCode=31240 -d nodeId=GGB233001282 -d routeId=GGB233000270 -d _type=json -d numOfRows=1000
# 그 정류장에 오는 모든 노선 (어떤 노선이 지금 다가오는지 볼 때)
curl -sG "$B/ArvlInfoInqireService/getSttnAcctoArvlPrearngeInfoList" --data-urlencode "serviceKey=$K" \
  -d cityCode=31240 -d nodeId=GGB233001282 -d _type=json -d numOfRows=1000
```

### 카카오 로컬·ODsay (주소로 경로 만들기, #105) — 2026-12-09 실 키로 확인
결정과 ID 네임스페이스는 [ADR 0004](../docs/adr/0004-route-planner-kakao-odsay.md). fixture 출처는 ADR 0004 "테스트 fixture 출처".

실측 결과 (동탄역롯데캐슬 → 코엑스, 영동대로 513, 동탄역):
- GTX-A는 `trafficType` 1 + `subwayCode` 91, 노선 이름 `수도권 GTX-A`, 역 이름 `동탄`·`수서`(역 ID 9121·9118) — 시드 역과 정규화로 맞는다
- 버스 `busProviderCode`/`stationProviderCode`: 경기 2(GBIS ID, 노선 `233…`·`234…`·`222…`), 서울 4(`100100…`), 강남 마을버스 10.
  경기 버스가 서울 안에서 서는 정류장도 제공지역 2와 `121…`·`122…` 지역 ID로 온다 — 같은 정류장이 서울 버스로 오면 `ODSAY-P4`
  행이 따로 생긴다
- ODsay 오류는 HTTP 200 + `{"error":{"code":"-98","msg":…}}`(객체). 카카오 키 형식 오류는 401 `AccessDeniedError`이고
  **메시지에 키를 그대로 돌려준다** — `ExternalHttpExecutor`가 응답 본문에서 키를 `[REDACTED]`로 가린다
- 아직 확인하지 않은 것: 경기 버스 지역 ID가 TAGO `GGB` 뒤 값과 같은지(형식은 같다 — 아래 "실시간 연결"), 카카오 쿼터 초과(-10) 실제 상태

1. 키 발급
   - 카카오: [Kakao Developers](https://developers.kakao.com) 앱 → **REST API 키** → `KAKAO_REST_API_KEY`.
     앱 관리에서 "카카오맵" 사용 설정을 켜야 로컬 API가 열린다(안 켜면 `NotAuthorizedError`로 502).
     2026-07부터 무료 쿼터는 계정에서 **처음 카카오맵을 켠 앱**에만 있다
   - ODsay: [ODsay LAB](https://lab.odsay.com) 애플리케이션 등록(Basic, 일 30회) → 서비스 플랫폼 **"서버"** 키 →
     `ODSAY_API_KEY`. **backend가 나가는 공인 IP를 그 플랫폼에 등록한다**(최대 5개). 등록하지 않았거나 IP가 바뀌면
     `[ApiKeyAuthFailed]`로 502가 난다. 집 회선처럼 IP가 바뀌는 곳에서 돌리면 다시 등록해야 한다
2. 키를 출력하지 않고 한 번씩 불러 본다 (ODsay는 일 30회이니 아껴 쓴다)

   ```bash
   curl -sG "https://dapi.kakao.com/v2/local/search/keyword.json" -H "Authorization: KakaoAK $KAKAO_REST_API_KEY" \
     --data-urlencode "query=동탄역" -d size=3 | python3 -m json.tool | head -40
   curl -sG "https://api.odsay.com/v1/api/searchPubTransPathT" --data-urlencode "apiKey=$ODSAY_API_KEY" \
     -d SX=127.0955 -d SY=37.2003 -d EX=127.1018 -d EY=37.4876 > /tmp/odsay.json; head -c 600 /tmp/odsay.json
   ```
3. ✔ 실 응답 fixture를 더했다 (위 실측 결과). 다시 확인할 때 볼 것:
   - GTX-A가 `trafficType` 1 + `subwayCode` 91로 오는지, 역 이름이 시드(`동탄`·`구성`·`성남`·`수서`)와 정규화로 맞는지
   - 경기 버스의 `busLocalBlID`·`localStationID`가 TAGO `routeId`/`nodeId`의 `GGB` 뒤 값과 같은지(실시간 연결 후속 작업의 근거)
   - 오류 코드(-98 700m 이내, 3/4/5 정류장 없음)의 실제 HTTP 상태·봉투 모양
   - 카카오 오류(키 틀림 -401, 쿼터 -10, 카카오맵 미사용 `NotAuthorizedError`)의 실제 상태 코드
4. 데스크톱 "주소로 경로 만들기"로 실제 경로 하나를 만들고, iOS 앱에서 활성 경로로 보이는지 확인한다

### 실시간 연결 (플래너 버스 → TAGO, #107) — 2026-12-09 실 키로 확인
설계는 [ADR 0004 "후속"](../docs/adr/0004-route-planner-kakao-odsay.md), API는 [API.md](../docs/API.md) "플래너 버스 구간을 TAGO에 잇기".

- 카카오 `coord2regioncode`: 법정동 `B`/행정동 `H`. 구가 있는 시는 `화성시 동탄구`처럼 한 이름, 세종은 시군구가 빈 문자열,
  서비스 지역 밖은 `{"code":-2,…}`. **전남·광주는 `전남광주통합특별시`로 온다** — 목포도 `전남광주통합특별시 | 목포시`
- TAGO `getCtyCodeList`: 138개, `citycode`는 숫자. `대전광역시/계룡시`·`원주시/횡성군`처럼 묶인 이름이 있고 서울·강원 고성군은 없다
- `.env`의 `TAGO_BUS_API`가 자리표시 값(`.env.example` 그대로)이면 TAGO가 `SERVICE_KEY_IS_NOT_REGISTERED_ERROR`(30)로
  거절한다. 키는 공공데이터포털 마이페이지 → 활용신청 현황 → 승인된 TAGO 항목의 일반 인증키(계정 키라 KLID와 같은 값)

다시 확인할 때(도시 목록이 바뀌었는지):

```bash
curl -sG https://apis.data.go.kr/1613000/BusRouteInfoInqireService/getCtyCodeList \
  --data-urlencode "serviceKey=$TAGO_BUS_API" -d _type=json -d numOfRows=1000 > /tmp/tago-cities.json
python3 -c 'import json;d=json.load(open("/tmp/tago-cities.json"));print(d["response"]["header"])'
```

### KLID(신호등)
1. 키 인코딩: `.env`에는 포털의 **Decoding**/**Encoding** 키 중 아무거나 넣어도 된다. 클라이언트가
   값에 `%`가 있으면 이미 인코딩된 키로 보고 그대로 보내고, 없으면 한 번만 인코딩한다.
   `Unauthorized`/`K30`이 오면 대부분 미승인 상태. (공공데이터포털 활용신청 참고사항: "API 환경
   또는 API 호출 조건에 따라 인증키가 적용되는 방식이 다를 수 있다" — 포털도 두 형태 중 실제로
   구동되는 키를 쓰라고 안내한다)
2. **커버리지 `totalCount` 확인 — 두 오퍼레이션을 반드시 따로 본다.** 같은 `rti` 서비스라도
   제공 지자체가 다르다. 예전에 이 항목이 "신호는 서울 `K0`/2779건으로 확인됨"이라고만 적혀
   있었는데, 그 2779는 `crsrd_map_info`(교차로 정적) 건수였고 실시간(`tl_drct_info`) 서울
   커버리지는 0건이었다. 한동안 아무도 실시간 쪽을 확인하지 않은 원인이었다 (#30):

   ```bash
   # 아래 --data-urlencode는 Decoding 키 기준. Encoding 키(값에 `%` 포함)라면
   # 이중 인코딩되므로 `-d "serviceKey=$K"`로 바꿔 그대로 실어 보낸다
   K="$REALTIME_TREFFIC_LIGHT_API"
   for op in crsrd_map_info tl_drct_info; do
     for cd in 4159000000 4113000000 1100000000; do
       printf "%-16s %s -> " "$op" "$cd"
       curl -sG "https://apis.data.go.kr/B551982/rti/$op" \
         --data-urlencode "serviceKey=$K" -d "stdgCd=$cd" -d "numOfRows=1" -d "pageNo=1" -d "type=json" \
         | python3 -c 'import sys,json; d=json.load(sys.stdin); print(d["header"]["resultCode"], (d.get("body") or {}).get("totalCount"))'
     done
   done

   # 전국에 실시간이 어디까지 있는지 (stdgCd 없이 = 전체 스냅샷)
   curl -sG "https://apis.data.go.kr/B551982/rti/tl_drct_info" \
     --data-urlencode "serviceKey=$K" -d "numOfRows=1000" -d "pageNo=1" -d "type=json" \
     | python3 -c 'import sys,json,collections; d=json.load(sys.stdin); print(collections.Counter(i["stdgCd"] for i in d["body"]["items"]["item"]))'
   ```

   `K3`(NODATA)는 "그 지자체는 제공 안 함"이다. 오류가 아니다.

   2026-09 기준 확인값: `crsrd_map_info`는 서울 2,779 / 성남·화성 0, `tl_drct_info`는
   **세 지자체 모두 0이고 전국 스냅샷이 울산(`3100000000`) 398건뿐**이다. 즉 실시간 신호는
   현재 우리 경로에서 쓸 수 없다 ([ARCHITECTURE.md](../docs/ARCHITECTURE.md) "신호등 커버리지").
   커버리지가 늘었는지 보려면 위 두 번째 명령을 다시 돌린다.
   (버스 `rte`/`rtm_loc_info`는 세 지자체 모두 `K3`/0으로 이미 확인되어 TAGO로 교체됨 —
   ADR 0001, 다시 확인할 필요 없음)
3. 페이지 크기: `totalCount`가 1,000을 넘는 지자체는 폴링 1회에 여러 호출이 들어간다.
   한도 계산을 다시 한다
4. 실제 응답 하나를 `src/test/resources/fixtures/klid/`에 저장해 fixture를 갱신한다
   (키·개인정보 없음 확인). 특히 `tl_drct_info`의 96개 필드 전부
