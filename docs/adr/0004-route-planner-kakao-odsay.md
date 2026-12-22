# 0004. 주소로 경로 만들기 — 카카오 로컬 + ODsay, 외부 ID 네임스페이스

## 배경
경로를 만들려면 지금은 데스크톱에서 노선 검색·근처 정류장 검색·구간 편집을 손으로 해야 한다. 출발지와 도착지를
주소나 장소 이름으로 넣고, 대중교통 경로 후보 중 하나를 고르면 구간·노선·정류장이 한 번에 만들어지게 한다 (#105).
iOS 앱은 그 경로를 다른 경로와 똑같이 활성 경로로 본다.

필요한 외부 기능은 둘이다.

1. **주소·장소 → 좌표** (출발지·도착지 입력)
2. **좌표 두 개 → 대중교통 경로**: 구간마다 수단, 노선, 승하차 정류장의 **좌표와 ID**, 차내 시간

조건:
- 1인 사용이고 출퇴근 경로는 자주 만들지 않는다. 경로 하나를 만들 때 검색은 몇 번이면 된다
- 외부 키는 서버에만 둔다 (TAGO/KLID와 같다). 데스크톱은 backend API만 부른다
- 노선·정류장은 `(mode, stdg_cd, external_id)` UNIQUE로 upsert한다 (DATA_MODEL "외부 ID"). 이 키를 채울
  **안정적인 외부 ID**가 경로 결과에 있어야 한다

## 결정

### 1. 제공자
- 주소·장소 → 좌표: **카카오 로컬** `GET /v2/local/search/address.json`, 0건이면 `/v2/local/search/keyword.json`
  ("동탄역"처럼 주소가 아닌 입력은 주소 검색이 0건이다). 키는 `Authorization: KakaoAK {REST API 키}` 헤더로만 보낸다
- 좌표 → 경로 후보: **ODsay** `GET /v1/api/searchPubTransPathT`. 키는 `apiKey` 쿼리라 요청 URL을 로그에 남기지 않는다
  (`ExternalHttpExecutor`)

### 2. 후보는 저장하지 않는다 (stateless)
`GET /route-planner/candidates`는 ODsay를 한 번 부르고 결과를 구간 초안(`legs`)으로 바꿔 돌려줄 뿐 저장하지 않는다.
사용자가 고른 후보의 `legs`를 클라이언트가 `POST /route-planner/routes`의 `candidate.legs`로 그대로 돌려보내면 서버는
ODsay를 다시 부르지 않고 그 초안으로 경로를 만든다. ODsay Basic이 **일 30회**라 같은 검색을 다시 부르지 않기 위해서다.
같은 이유로 backend는 성공한 ODsay 결과를 **메모리에만** 24시간(최대 200건) 둔다(`OdsayResultCache`). 키는 출발·도착이 속한
100m 격자 칸이라 주소로 고르든 옆 건물을 고르든 같은 결과를 쓴다. 대신 첫·마지막 도보 거리는 칸 크기만큼 어긋날 수 있다 — 구간 편집에서 고친다.
DB에 두지 않는 것은 ODsay 약관이 결과 저장을 제한하고(4.5.10) 노선 개편으로 결과가 바뀌기 때문이다 — 재기동하면 비워져도 된다.

클라이언트가 보낸 초안은 믿지 않는다:
- 노선·정류장 키가 아래 네임스페이스 밖이면 400 (예: TAGO `cityCode`로 바꿔 보내 폴링 대상 노선을 만들거나 기존 TAGO
  행에 붙는 것을 막는다)
- 키가 같은 행이 이미 있으면 **그 행을 쓰고 고치지 않는다** (이름·좌표를 덮어쓰지 않는다 — 다른 경로가 그 정류장에
  geofence를 걸고 있을 수 있다)
- 구간 규칙·검증은 구간 교체(`RouteLegService.replaceLegs`)를 그대로 거친다. 노선·정류장 생성, 경로 생성, 구간 교체가
  한 트랜잭션이라 하나라도 실패하면 아무것도 남지 않는다

### 3. 외부 ID 네임스페이스 (`stdg_cd`)
`stdg_cd`는 이미 "이 ID가 유일한 범위"를 가리키는 네임스페이스로 쓰고 있다(GTX-A 시드). ODsay에서 온 행도 같은 방식이다.

| mode | 대상 | `stdg_cd` | `external_id` |
|---|---|---|---|
| BUS | 노선 | `ODSAY-P{busProviderCode}` | `busLocalBlID` (지역 BIS 노선 ID) |
| BUS | 정류장 | `ODSAY-P{stationProviderCode}` | `localStationID` (지역 BIS 정류장 ID) |
| BUS | 노선·정류장 (지역 ID가 없을 때) | `ODSAY` | ODsay `busID` / `stationID` |
| SUBWAY | 노선 | `ODSAY-SUBWAY` | `subwayCode` (2 = 수도권 2호선 …) |
| SUBWAY | 역 | `ODSAY-SUBWAY` | ODsay `stationID` |
| GTX | 노선 (GTX-A, `subwayCode` 91) | `GTX-A` | `L09` — 시드 노선에 붙는다 |
| GTX | 역 | `GTX-A` | `X108`~`X111` — 시드 역에 이름으로 맞춘다 |
| GTX | 승차·하차 중 하나라도 시드에 없는 GTX-A 구간의 두 역 | `ODSAY-SUBWAY` | ODsay `stationID` |

- 버스는 ODsay 자체 ID보다 **지역 BIS ID**를 우선한다. 나중에 실시간 도착(TAGO/GBIS)과 이을 때 다시 검색하지 않고
  쓸 수 있는 값이기 때문이다 (경기는 TAGO `routeId` = `GGB` + `busLocalBlID`로 보이지만 모든 지역에서 확인하지 않았다)
- BIS 제공 지역이 키에 들어가므로 **같은 물리 정류장이 제공 지역마다 따로 생길 수 있다**. 서울 정류장 하나를 서울
  버스(제공 지역 4)와 경기 버스(2)가 함께 지나면 `ODSAY-P4/…`와 `ODSAY-P2/…` 두 행이 된다. TAGO·수동 행과도 별개다.
  실시간 연결이 제공 지역 단위라 의도한 것이다. 비용은 근처 정류장 검색에서 같은 이름이 두 번 보이는 것뿐이다
- GTX-A 역은 공백·괄호·끝의 "역"을 뗀 이름으로 시드 역과 맞춘다 (`PlannerNamespaces.normalizeStationName`)

### 4. 새 노선은 `has_realtime_api=false`, `transit_line_stops`는 비운다
- ODsay 네임스페이스는 TAGO `cityCode`가 아니다. 폴링(`PollingCycleService`)은 `BUS && has_realtime_api && stdg_cd`인
  구간을 TAGO로 보내므로, 이 노선이 폴링에 들어가면 TAGO가 실패한다. 그래서 새 노선은 모두 `false`로 만든다
  (`RoutePlannerApiIT`가 플래너로 만든 활성 경로로 폴링 한 사이클을 돌려 대상이 0인지 확인한다)
- ODsay는 승차~하차 구간만 주고 노선 전체의 정류장 순서·방향은 주지 않는다. `transit_line_stops`에
  `(direction_code, seq_no)` 의미로 넣을 수 없어서 비워 둔다. 비어 있으면 `LegDirectionResolver`가 방향을 null로 돌려주고
  그 구간은 폴링·시간표 조회에서 빠진다. GTX-A는 두 역이 모두 시드에 있으면 시드 행으로 방향이 잡힌다. 한 역만 시드에
  있으면 하차 순서를 알 수 없어 틀린 방향이 나올 수 있으므로 두 역 모두 `ODSAY-SUBWAY`로 두고 방향 없이 남긴다
- TAGO와 잇는 것(`has_realtime_api=true`로 바꾸고 노선 정류장 순서를 동기화)은 아래 "후속"(#107). GBIS는 아직 없다

### 5. 값을 지어내지 않는다
ODsay 도보 구간에는 좌표가 없다. 도보 끝점은 이웃 대중교통 구간의 승하차 정류장 좌표(처음·끝은 요청한 출발·도착)에서
가져온다. 그 밖에 정류장 좌표, 노선·정류장 ID, 차내 시간, 총 소요시간 중 하나라도 없으면 **그 경로를 후보에서 빼고**
(`excludedCount`, 이유는 서버 로그) 다른 값으로 채우지 않는다. 시외 교통(열차·고속/시외버스·항공, `trafficType` 4~7)이
섞인 경로도 뺀다. 구간 규칙(WALK로 시작·끝, 번갈아)을 맞추려고 끼워 넣는 도보는 거리 없음(`null`)으로 둔다.

### 6. 오류
| 상황 | 응답 |
|---|---|
| 키 미설정 (`KAKAO_REST_API_KEY`, `ODSAY_API_KEY`) | 503 + `missingKey`. 그 API만 막히고 앱은 뜬다 |
| ODsay "그 두 지점으로는 경로가 없다" (-98 700m 이내, -99, 3/4/5 정류장 없음, 6 서비스 지역 아님), 도시 간 결과(`searchType≠0`) | 422 + 한국어 `detail` (화면에 그대로) |
| ODsay 그 밖의 오류 코드(500 인증 실패, -8/-9 파라미터), 카카오 오류 봉투, 비정상 응답 | 502 + `odsayErrorCode` / `kakaoErrorCode` |

ODsay 오류는 HTTP 200에 `{"error":{…}}` 또는 `{"error":[…]}`로 온다. 재시도는 TAGO/KLID와 같이 응답 없음·429·5xx만
한다 (ODsay 1회, 카카오 1회 — ODsay는 재시도도 일 30회를 쓴다).

## 대안
- **카카오 대중교통 경로 조회** (`/v2/routing/publictraffic`, 일 1,000건): 구간마다 정류장 **이름**과 차량 이름·유형만
  주고 노선·정류장 ID가 없다. upsert 키를 채울 수 없고, 양방향 정류장처럼 이름이 같은 정류장을 구분할 수도 없다.
  한도는 넉넉하지만 이 기능에는 쓸 수 없다
- **서버가 후보를 저장하고 id만 받기**: 만료·정리가 필요한 상태가 생긴다. 1인 사용에 과하고, 초안 검증(네임스페이스
  허용목록 + 기존 행 미수정)으로 같은 안전을 얻는다
- **ODsay 결과를 바로 TAGO 키(`cityCode`/`routeId`)로 저장**: 경기 외 지역의 대응 규칙을 확인하지 않았고, 틀리면 폴링이
  엉뚱한 노선을 부른다. 지역 BIS ID를 보관해 두고 잇는 것은 확인한 뒤 따로 한다

## 결과
- **한도**: ODsay Basic(개인·학생·5인 이하 스타트업) **일 30회**(2026-08 변경), 넘으면 Standard(일 10만, 유료)나
  종량제(건당 25원). 카카오 로컬은 주소 검색·키워드 검색 각각 **일 10만 건**이지만, 2026-07부터 개발자 계정에서
  **처음 카카오맵 API를 켠 앱에만** 무료 쿼터가 있다. 운영 조회(`/admin/ops/external-apis`)에 `kakao`·`odsay`가 나온다
  (`wio.kakao.daily-limit`, `wio.odsay.daily-limit` — 사용률 분모일 뿐 호출을 막지 않는다)
- 데스크톱은 후보 검색을 버튼으로만 부르고, 자동 재시도·포커스 재조회를 끈다
- **ODsay 서버 키는 호출하는 공인 IP를 ODsay 콘솔(애플리케이션 → 서비스 플랫폼 "서버")에 등록해야** 받아 준다(최대 5개).
  등록하지 않으면 `[ApiKeyAuthFailed]`로 502가 나고, `detail`에 IP를 확인하라는 문구가 붙는다. 서버 IP가 바뀌는 환경
  (가정용 회선, 클라우드 재배포)이면 다시 등록해야 한다. 카카오도 앱 설정에서 허용 IP를 걸 수 있다(걸었다면 같은 문제)
- ODsay 이용 약관에 따라 후보 목록 아래에 "powered by www.ODsay.com"을 표시한다
- 플래너로 만든 버스·지하철 구간은 실시간 도착 예측이 없다 (4절). 추천은 수동으로 만든 실시간 없는 노선과 같은 조건이다.
  버스는 TAGO 지역이면 경로 상세의 "실시간 연결"로 TAGO 노선에 옮길 수 있다 (아래 "후속")

### 테스트 fixture 출처
2026-12-09에 실 키로 받은 응답을 더했다(아래 **실측**). 나머지는 공개 샘플·문서 예제이고, 실 응답으로 만들기 어려운
경계 사례(뺄 경로, 시드에 없는 GTX 역, BIS ID 없는 버스)는 합성 fixture로 둔다.

| 파일 (`backend/src/test/resources/fixtures/`) | 출처 |
|---|---|
| `odsay/searchPubTransPathT_dongtan_coex.json` | **실측** (2026-12-09, 동탄역롯데캐슬 → 코엑스). 경로 18개 중 4개(0·1·4·7번)만 남겼다: GTX-A+수인분당선+9호선, GTX-A+강남06(제공지역 10), GTX-A+401(4), M4434(예약)+1700(2) |
| `kakao/keyword_dongtan.json`, `kakao/address_yeongdong513.json` | **실측** (2026-12-09). 키워드는 문서 5개만 남겼다 |
| `kakao/error_wrong_key_format.json` | 실측한 형식(401 `AccessDeniedError`, 메시지에 키를 그대로 돌려줌)에 테스트 키를 넣은 것 |
| `odsay/searchPubTransPathT_ok.json` | 공개 저장소 woowacourse-teams/2024-ody의 테스트 리소스 `successResponse.json`(선릉→잠실) 중 경로 4개(0·1·7·11번)만 남긴 것 |
| `odsay/error_auth_failed.json` | 같은 저장소의 `error500Response.json` (배열 봉투) |
| `odsay/error_no_destination_stop.json` | 같은 저장소의 `error4Response.json`에서 `code`를 숫자로 바꾼 것 (숫자 코드 처리 확인용) |
| `odsay/error_within_700m.json` | ODsay 오류 코드표의 -98 메시지로 만든 것 |
| `odsay/searchPubTransPathT_gtx_synthetic.json`, `odsay/intercity.json` | **합성** — 경계 사례용. 역 ID(9101~9104)·좌표·시간·요금과 버스 7000의 ID는 지어낸 값이다(실측 GTX-A 동탄 역 ID는 9121) |
| `kakao/address_ok.json`, `kakao/keyword_ok.json`, `kakao/error_limit_exceeded.json` | 카카오 개발자 문서의 예제 응답 |
| `kakao/address_empty.json` | 문서 스키마대로 만든 0건 응답 |
| `kakao/error_not_authorized.json` | **합성**. `errorType`/`message` 형식만 맞춘 것 |
| `kakao/coord2regioncode_*.json` (인천·대전·수원·서울·광주광역·경기 광주·세종·목포·계룡 시청, 횡성군청, 동탄역 근처) | **실측** (2026-12-09, #107). 공공기관·역 좌표라 개인 위치가 아니다. 목포는 `전남광주통합특별시 \| 목포시`로 온다 |
| `kakao/coord2regioncode_out_of_area.json` | 실측한 형식(서비스 지역 밖 좌표, `{"code":-2,…}`) |
| `tago/getCtyCodeList_ok.json` | **실측** (2026-12-09, #107). 138개 도시. `citycode`는 JSON 숫자, 두 지역을 묶은 이름(`대전광역시/계룡시`, `원주시/횡성군`)이 있고 강원 고성군은 없다 |

## 후속: 플래너 버스 구간을 TAGO에 잇기 (#107)

### 배경
플래너가 만든 버스 노선(`ODSAY-P{n}`)은 4절 때문에 실시간 도착 예측이 없다. 자주 타는 버스를 TAGO로 옮기면 폴링·도착
예측·추천이 수동 등록한 TAGO 노선과 같아진다. ODsay를 TAGO 키로 바로 바꾸는 표가 없어서(아래) 찾아서 잇는다.

### 결정
1. **사용자가 누르는 일회성 동작** — `POST /commute-routes/{id}/realtime-link`, 데스크톱 경로 상세의 "실시간 연결".
   경로를 만들 때 자동으로 하지 않는다. TAGO 키 상태·호출 수와 무관하게 경로 생성은 성공해야 하고, 잘못 이으면
   폴링이 엉뚱한 노선을 부르므로 사용자가 결과(구간별 상태, 고른 정류장과의 거리)를 보게 한다
2. **도시는 정류장 좌표 → 카카오 `coord2regioncode` → TAGO `getCtyCodeList` 이름 매칭.** ODsay `busCityCode`는
   ODsay 자체 체계(1000 서울 등)라 TAGO `cityCode`와 대응표가 없다. 카카오 법정동(`B`) 이름을 쓴다
   - 먼저 시·군: 시군구 첫 토막이 시·군이면 끝의 시/군을 뗀 이름(`화성시 동탄구` → `화성`)과 TAGO 시·군 이름을 맞춘다.
     시·도가 도가 아니어도 그렇다 — 전남·광주 통합 뒤 목포가 `전남광주통합특별시 목포시`로 오므로 시·도부터 보면 광주광역시로
     잘못 간다
   - 못 찾았고 도면 도 이름(`제주특별자치도` → `제주도`), 아니면 이름 핵심(`인천광역시` → `인천`)이 같은 TAGO 특별·광역시.
     없으면 포함 관계(2자 이상) — `전남광주통합특별시` ↔ `광주광역시`. 시·군 단계와 시·도 단계는 섞지 않는다(경기 광주시 ↔ 광주광역시)
   - TAGO는 두 지역을 한 도시로 묶기도 한다(`대전광역시/계룡시`, `원주시/횡성군`). `/`로 나눈 이름마다 맞춘다
   - 같은 이름이 여럿이면 모두 후보. TAGO에 없는 강원 고성군은 경남 고성군으로 잡히지만 정류장 매칭(120m)이 거른다.
     서울은 TAGO에 없어서 `NOT_COVERED`
3. **노선은 번호가 정확히 같은 것.** TAGO 검색이 부분 일치라 코드에서 거른다(관리 동기화와 같다). 없으면 끝의 괄호
   (`4108(출근)`)를 뗀 번호로 한 번 더
4. **정류장은 좌표·방향·순서.** 경유 정류장 중 구간 좌표에서 120m 안, 같은 `updowncd`, 하차 순번 > 승차 순번, 미정차
   (통과) 지점 제외. ODsay와 TAGO 좌표는 수십 m 어긋난다(실측 20~30m)
   - 경기 TAGO ID(`GGB` + 9자리)와 ODsay 지역 ID는 같은 GBIS 형식(`233…`, `122…`, `101…`)이라 TAGO ID 끝이 ODsay ID(6자 이상)와
     같으면 500m까지 받고 먼저 고른다. **같은 노선을 양쪽에서 받아 대조하지는 않았다** — 틀려도 좌표 매칭이 주된 경로라
     결과가 나빠지지 않는다
   - 고르는 순서: ID가 맞은 쪽의 수(2 → 1 → 0) → 정류장 수 → 거리 합. 정류장 수는 반대 방향이나 한 바퀴 돈 쌍을 거르는
     데만 쓴다. 가장 적은 쌍과 승차·하차가 각각 한 정류장까지만 다른 쌍은 비슷하다고 보고 거리로 가린다 — 정류장 수를
     그대로 따르면 120m 안의 안쪽 이웃이 정확한 정류장을 이겨 구간이 양 끝에서 줄어든다 (#120)
5. **고른 노선 하나만 저장한다.** 관리 동기화(`TagoMasterSyncService`)의 저장을 나눠 써서 노선·정류장·경유 순서를 같은
   방식으로 upsert하고(`has_realtime_api=true`), 구간의 노선·승차·하차를 바꾼다. 구간마다 트랜잭션이 따로라 한 구간이
   실패해도 앞 구간은 남는다. 플래너 노선·정류장 행은 지우지 않는다(다른 경로가 쓸 수 있다)

### 결과
- 호출 수(버스 구간 하나): 카카오 1~2, TAGO 도시 목록 하루 1, 노선 검색 도시 후보 × 1~2, 경유 정류장 번호 일치 노선 수.
  이미 이은 구간은 외부 호출이 없다
- 키가 틀리면(예: `.env`에 자리표시 값) TAGO가 `SERVICE_KEY_IS_NOT_REGISTERED_ERROR`(30)로 거절하고 `502` +
  `tagoResultCode: "30"`이 화면에 그대로 나온다
- 서울 버스는 여전히 실시간이 없다(#90)
