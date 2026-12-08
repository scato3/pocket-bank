# 레슨 16 · 서비스 분리 C 물리 분리 (서비스 3개 · DB 분리 · 서비스 간 HTTP · 보류 무효 기록)

- 범위: 앱 하나를 Gradle 서비스 3개(channel·account·interbank)와 공통 라이브러리(common-web)로 나눈다. 대외계는 자기 database를 갖고, 서비스끼리는 HTTP로만 부른다. HTTP로 나뉘며 생기는 "늦게 도착한 보류"를 무효 기록으로 막고, 두 DB를 잇는 교차 대사를 둔다. 장애 전파 재현 테스트를 실제 프로세스로 켠다
- 상태: 푸시
- 사용자 결정(16, 이번): 기존 로컬 DB의 송금 건은 옮기지 않는다. 대외계 DB는 V1부터 새로 만들고 계정계 V26에서 송금 건 테이블을 지운다(올리기 전 확인 SQL은 아래 실행 방법)
- 직접 정한 것
  - 서비스 간 응답은 셋으로 나눈다. 2xx는 반영됨, 우리 규격의 4xx(`ApiResponse.code`와 HTTP 상태가 `ErrorCode`와 같을 때만)는 반영 안 됨(`BusinessException`), 그 밖(타임아웃·끊김·5xx·모르는 본문)은 결과 모름(`RestClientException`)
  - 채널계는 내부 서비스가 답하지 않으면 503 `SERVICE_BUSY`로 답한다. 돈이 움직이는 요청은 멱등키가 있어 같은 키로 다시 보내면 된다
  - 보류 무효 기록은 별도 테이블이 아니라 `payment_holds`의 `VOIDED` 행으로 둔다. 보류 번호 유니크 제약 하나가 "무효 기록 vs 늦은 묶기" 순서를 정한다
  - 보류가 락 충돌(409 `CONCURRENT_TRANSACTION`)로 거절되면 다른 업무 거절처럼 송금 건을 지운다. B 리뷰의 DEFER("같은 키로 다시 보내도 처리되지 않음")가 여기서 풀린다
  - 확정·해제의 반대 전이(해제된 보류 확정 등)는 409로 바꾸지 않고 500으로 둔다. 일어나면 버그라 Sentry로 가야 한다(B의 DEFER 항목 → KEEP)
  - Sentry 개인정보 설정(Breadcrumb 끄기·send-default-pii)은 서비스마다 yml에 복사하지 않고 common-web이 강제한다. 하나라도 빠지면 요청 URI(계좌번호)가 쌓인다

---

## 구조

```
settings.gradle.kts
  buildSrc            컨벤션 플러그인 2개: java-conventions(Java 25·spotless·jacoco 80%·-parameters), spring-service(Boot·Modulith·common-web)
  common-web          ApiResponse·ErrorCode·BusinessException·GlobalExceptionHandler·TraceIdFilter·ErrorReporter·Sentry·ServiceClients·ValidAccountNumber
  account-service     :8081  com.pocketbank.account  계좌·원장·보류·멱등 기록·영업일·마감·대사   DB pocketbank(기존)
  interbank-service   :8082  com.pocketbank.transfer + external  송금 건·흐름·복구·교차 대사   DB pocketbank_interbank(새로)
  channel-service     :8080  com.pocketbank.channel  공개 API, 커서 암호화                     DB 없음
  system-test         세 서비스 jar 를 실제 프로세스로 띄우는 테스트
  fake-bank           (그대로)
```

```
고객 ──/api/accounts/**──▶ channel ──/internal/accounts/**──────────────▶ account
                              └────/internal/accounts/{no}/interbank-transfers──▶ interbank ──/internal/holds/**──▶ account
                                                                                    └──/transfers──▶ 상대 은행
```

패키지 이름(`com.pocketbank.account` 등)은 그대로 두고 각 서비스의 `@SpringBootApplication`을 `com.pocketbank`에 둔다. 서비스 jar에는 자기 패키지와 common-web만 들어 있어 스캔 범위가 저절로 나뉜다. 대부분의 파일은 경로만 옮겼다(내용 그대로).

| 옮긴 곳 | 파일 |
|---|---|
| common-web | `shared/*`(ApiResponse, BusinessException, ErrorCode, ErrorReporter, GlobalExceptionHandler, TraceIdFilter, SentryEventScrubber, StrictJsonConfig, ClockConfig, SchedulingConfig), `health/api/HealthController`, `ValidAccountNumber`(channel.api → shared) |
| account-service | `account/**`, V1~V25, `PocketBankApplication` → `AccountServiceApplication` |
| interbank-service | `transfer/**`, `external/**` |
| channel-service | `channel/**` |

## 운영 코드

### 마이그레이션

계정계 `V26__drop_interbank_transfers.sql`
```sql
-- 함정: 송금 건 데이터는 옮기지 않는다. 끝나지 않은 송금이 남은 채 지우면 그 보류(HELD)를 닫을 쪽이 없어진다. 남아 있으면 멈춘다
DO $$
BEGIN
    IF EXISTS (SELECT 1 FROM interbank_transfers WHERE status NOT IN ('SUCCEEDED', 'FAILED')) THEN
        RAISE EXCEPTION 'open interbank transfers remain; close them before splitting the database';
    END IF;
END $$;

DROP TABLE interbank_transfers;
```
- 임시 PostgreSQL에서 확인: UNKNOWN 1건이 있으면 `RAISE`로 멈추고 테이블이 남는다. 모두 닫힌 뒤에는 지워진다

계정계 `V27__void_payment_holds.sql`
```sql
ALTER TABLE payment_holds
    ALTER COLUMN account_id DROP NOT NULL,
    ALTER COLUMN amount DROP NOT NULL,
    ALTER COLUMN held_at DROP NOT NULL,
    DROP CONSTRAINT ck_payment_holds_status,
    ADD CONSTRAINT ck_payment_holds_status CHECK (status IN ('HELD', 'SETTLED', 'RELEASED', 'VOIDED')),
    ADD CONSTRAINT ck_payment_holds_voided CHECK (
        (status = 'VOIDED') = (account_id IS NULL)
        AND (status = 'VOIDED') = (amount IS NULL)
        AND (status = 'VOIDED') = (held_at IS NULL));
```
- 무효 기록은 묶은 적이 없어 계좌·금액이 없다. 한도 집계(`account_id = ?`)와 보류 대사(계좌 LEFT JOIN)에 저절로 빠진다

대외계 `V1__create_interbank_transfers.sql`: 계정계 V23~V25를 거친 최종 모양을 한 번에 만든다(멱등키 UNIQUE, 해시 형식 CHECK, 상태 6개, 보류 뒤 금액, 열린 송금 부분 인덱스). 앱 계정 `pocketbank_interbank_app`에 SELECT·INSERT·DELETE와 `status, completed_at, amount` UPDATE만 준다.

`docker/postgres/initdb/02-create-interbank-db.sh`
```sh
CREATE ROLE pocketbank_interbank LOGIN PASSWORD :'owner_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
CREATE ROLE pocketbank_interbank_app LOGIN PASSWORD :'app_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
CREATE DATABASE pocketbank_interbank OWNER pocketbank_interbank;
-- 기본값은 모든 계정(PUBLIC)이 어느 database 에나 접속할 수 있다. 서비스 계정끼리 서로의 database 에 들어가지 못하게 한다
REVOKE CONNECT ON DATABASE pocketbank_interbank FROM PUBLIC;
GRANT CONNECT ON DATABASE pocketbank_interbank TO pocketbank_interbank_app;
REVOKE CONNECT ON DATABASE :"account_db" FROM PUBLIC;
GRANT CONNECT ON DATABASE :"account_db" TO pocketbank_app;
```
- 안 하면: PostgreSQL 기본값으로 계정계 앱 계정이 대외계 database에 접속할 수 있다. 테이블 권한은 없어도 "DB는 서비스가 소유한다"는 경계가 계정 수준에서 지켜지지 않는다

### 계정계: 보류 무효 기록 (`HoldService`)

```diff
     // 지급 가능 잔액을 확인하고 묶는다. 타행 송금은 일일 이체 한도에 들어간다
     // 계좌를 먼저 잠근 뒤 같은 번호의 보류를 찾는다. 같은 번호가 동시에 와도 계좌 잠금에서 줄을 서 한 번만 묶는다
+    // 함정: 무효 기록(voidHold)은 계좌를 잠그지 않는다. 그 사이에 끼면 보류 번호 유니크 제약이 막아 HOLD_VOIDED 로 거절한다
     @Transactional
     public HoldResult place(UUID holdId, String accountNumber, BigDecimal amount) {
         …
         if (existing.isPresent()) {
+            if (existing.get().getStatus() == HoldStatus.VOIDED) {
+                throw new BusinessException(ErrorCode.HOLD_VOIDED);
+            }
         …
-        PaymentHoldEntity hold = paymentHoldRepository.save(PaymentHoldEntity.hold(holdId, account.getId(), won, now));
-        return toResult(hold);
+        try {
+            return toResult(
+                    paymentHoldRepository.saveAndFlush(PaymentHoldEntity.hold(holdId, account.getId(), won, now)));
+        } catch (DataIntegrityViolationException e) {
+            if (isHoldIdConflict(e)) {
+                throw new BusinessException(ErrorCode.HOLD_VOIDED);
+            }
+            throw e;
+        }
+    }
+
+    // 묶기 전에 그 보류 번호를 무효로 남긴다. 이미 있으면 그대로 돌려준다(묶였으면 HELD 등, 이미 무효면 VOIDED)
+    // 부르는 쪽(복구 작업)은 VOIDED 를 받아야 "돈이 묶이지 않았고 앞으로도 묶이지 않는다"고 확정할 수 있다
+    // JdbcClient 인 이유: INSERT … ON CONFLICT DO NOTHING 은 JPQL 로 못 쓴다. 묶기가 먼저 INSERT 했으면 그 커밋을 기다렸다 그 행을 읽는다
+    @Transactional
+    public HoldResult voidHold(UUID holdId) {
+        jdbcClient
+                .sql("INSERT INTO payment_holds (hold_id, status, completed_at) VALUES (:holdId, 'VOIDED', :now)"
+                        + " ON CONFLICT (hold_id) DO NOTHING")
+                …
+        return paymentHoldRepository.findByHoldId(holdId).map(HoldService::toResult)…;
     }
@@ settle
         PaymentHoldEntity hold = lockHold(holdId);
-        AccountEntity account = lockAccount(hold.getAccountId());
         switch (hold.getStatus()) {
             case SETTLED -> {}
-            case RELEASED -> throw new IllegalStateException(…);
+            case RELEASED, VOIDED -> throw new IllegalStateException(…);
             case HELD -> {
+                AccountEntity account = lockAccount(hold.getAccountId());
@@ release
+    // 무효 기록은 묶은 돈이 없어 풀 것도 없다
-            case RELEASED -> {}
+            case RELEASED, VOIDED -> {}
@@
-    public Optional<HoldResult> find(UUID holdId) { … }
+    // 오래 묶여 있는 보류 번호. 대외계가 자기 송금 건과 맞춰 본다(교차 대사)
+    public List<UUID> findHeldBefore(Instant heldBefore) { … findTop1000ByStatusAndHeldAtBeforeOrderByHeldAt(HELD, …) }
```

두 순서가 모두 안전해야 한다. 무효 기록은 계좌를 잠그지 않아 묶기와 겹칠 수 있다.

```
① 무효가 먼저 INSERT(커밋 전) → 묶기: 계좌 잠금 → "같은 번호 없음"(커밋 전이라 안 보임) → INSERT 가 무효 커밋을 기다림
   → 유니크 위반 → HOLD_VOIDED. 묶기 트랜잭션이 통째로 롤백돼 held_amount 도 그대로
② 묶기가 먼저 INSERT(커밋 전) → 무효: ON CONFLICT 가 묶기 커밋을 기다림 → DO NOTHING → 새 문장이라 커밋된 HELD 를 읽어 돌려줌
```
- 안 하면(B까지의 `findHold`): 복구가 "보류 없음"을 보고 실패로 닫은 직후 늦은 묶기가 도착하면 HELD가 생긴다. 송금 건은 이미 닫혀 아무도 풀지 않는다. HTTP로 나뉘면 묶기 요청이 계정계 앞에서 오래 머물 수 있어 실제로 생긴다
- `settle`·`release`가 계좌를 상태 확인 뒤에 잠그는 이유: 무효 기록은 계좌가 없다. 잠금 순서(보류 → 계좌 → 영업일)는 그대로다

계정계 내부 API(`account.api`)
- `AccountController` `/internal/accounts/**`: 채널계가 쓰던 공개 API와 같은 모양. 커서는 원장 줄 id(Long) 그대로 주고 받는다(암호화는 채널계). 같은 입력 검증(`@ValidAccountNumber`·멱등키 형식)을 다시 한다. 멱등키가 컬럼 길이를 넘으면 DB 오류(500)가 나기 때문이다
- `HoldController` `/internal/holds/**`: `PUT /{holdId}` 묶기(부르는 쪽이 번호를 정하고 여러 번 보내도 같아서 PUT), `POST /{holdId}/settle|release|void`, `GET ?heldBefore=` 오래 묶인 보류 번호
- `AccountAlerts`: 대사·마감 알림(건수만)을 `ErrorReporter.reportAlert` 위에 둔다. 공통 라이브러리에 계정계 업무 알림을 두지 않는다

### common-web

`ServiceClients` (새)
```java
// 다른 우리 서비스(계정계·대외계)를 부르는 RestClient. 받는 쪽도 이 라이브러리의 ApiResponse·ErrorCode 로 답한다
// 결과는 셋이다: 2xx 성공 / 4xx 업무 오류 → BusinessException(처리 안 됨이 확실) / 그 밖(타임아웃·끊김·5xx) → RestClientException(결과 모름)
// 함정: 결과 모름을 실패로 다루지 않는다. 받는 쪽이 처리했을 수 있다. 같은 멱등키·보류 번호로 다시 묻는다
public static RestClient create(String baseUrl, Duration connectTimeout, Duration readTimeout) {
    … JDK HttpClient(HTTP/1.1, 연결 상한) + 읽기 상한
    .requestInterceptor(… MDC 의 traceId 를 X-Trace-Id 로 싣는다)
    .defaultStatusHandler(HttpStatusCode::is4xxClientError, ServiceClients::rejectOrFail)
}

// 함정: 예외 메시지에 응답 본문(계좌번호 등)을 싣지 않는다. 로그·Sentry 로 그대로 나간다
private static void rejectOrFail(HttpRequest request, ClientHttpResponse response) throws IOException {
    … code 가 ErrorCode 이름이고 그 상태와 HTTP 상태가 같으면 BusinessException
    // 경로·설정 오류나 게이트웨이도 4xx 를 준다. 우리 규격 본문이 아니면 업무 거절로 보지 않는다
    throw new HttpClientErrorException(status, "unrecognized client error");
}

// 함정: NOT_FOUND·METHOD_NOT_ALLOWED 는 프레임워크가 "경로 없음"에 붙이는 코드다. 받는 쪽 주소·버전이 어긋난 것이지 업무 거절이 아니다
private static Optional<ErrorCode> businessCode(…) {
    … .filter(c -> c != ErrorCode.NOT_FOUND && c != ErrorCode.METHOD_NOT_ALLOWED)

// 2xx 인데 본문이 비었으면 반영됐는지 알 수 없다. 결과 모름으로 던진다
public static <T> T data(ApiResponse<T> response) { … }
```
- 안 하면: 게이트웨이의 404 HTML이나 경로 오타 404를 "계좌 없음"으로 읽는다. 대외계라면 처리됐을지 모르는 보류를 "거절"로 보고 송금 건을 지운다
- 프레임워크 코드를 빼지 않으면: 채널계 주소 설정이 틀리거나 서비스 버전이 어긋나 내부 경로가 없을 때, 받는 쪽도 우리 규격으로 `{code: NOT_FOUND}` 404를 준다. 고객은 정상 경로에서 "요청한 API 가 없습니다"를 받고 알림도 없다
- `data()`: 채널계 `DownstreamClient`와 대외계 `AccountHoldsClient`에 똑같이 있던 것을 여기 한 곳으로

`GlobalExceptionHandler`
```diff
+    // 다른 우리 서비스가 답하지 않았다(타임아웃·끊김·5xx). 처리됐는지 모르지만 돈이 움직이는 요청은 멱등키가 있어 다시 보내도 된다
+    // 받는 쪽 5xx 는 그 서비스가 이미 Sentry 로 보냈다. 끊김·시간 초과·읽지 못한 응답은 받는 쪽에 기록이 없어 여기서 보낸다
+    // 예외 메시지에는 주소(계좌번호)가 있어 로그에는 클래스 이름만 남긴다. Sentry 쪽은 SentryEventScrubber 가 메시지를 지운다
+    @ExceptionHandler(RestClientException.class)
+    ResponseEntity<Object> handleServiceUnavailable(RestClientException e) {
+        log.warn("downstream service failed: {}", e.getClass().getSimpleName());
+        if (!(e instanceof HttpServerErrorException)) {
+            errorReporter.reportHttpUnexpected(e, MDC.get(TraceIdFilter.MDC_KEY));
+        }
+        return failure(ErrorCode.SERVICE_BUSY);
+    }
```
- Sentry로 안 보내면: 연결 끊김·시간 초과, 배포 버전 차이로 새 enum을 못 읽는 경우, 규격 밖 4xx는 받는 쪽에 아무 기록이 없다. 모든 요청이 503이 돼도 WARN 로그뿐이라 아무도 모른다

`TraceIdFilter`
```diff
-// 클라이언트가 보낸 추적 ID 는 받지 않는다. 남이 정한 값이 섞이면 다른 요청 로그와 겹칠 수 있다
+// 공개 API(채널계)는 클라이언트가 보낸 추적 ID 를 받지 않는다. 남이 정한 값이 섞이면 다른 요청 로그와 겹칠 수 있다
+// 내부 서비스는 부른 서비스가 넘긴 ID(UUID 형식만)를 이어 써서 서비스를 넘어 한 요청의 로그를 찾는다
+    TraceIdFilter(@Value("${pocketbank.trace-id.trust-incoming:false}") boolean trustIncoming) { … }
-        String traceId = UUID.randomUUID().toString();
+        String incoming = request.getHeader(HEADER);
+        String traceId = trustIncoming && incoming != null && UUID_FORMAT.matcher(incoming).matches()
+                ? incoming
+                : UUID.randomUUID().toString();
```
- 계정계·대외계 yml만 `trust-incoming: true`. 형식 검사가 없으면 줄바꿈을 넣은 값으로 가짜 로그 줄을 만들 수 있다

`SentrySafetySettings` (새, `META-INF/spring.factories`의 `EnvironmentPostProcessor`)
```java
// 모든 서비스에 Sentry 개인정보 설정을 강제한다. yml·환경변수(SENTRY_*)보다 앞에 두어 어느 서비스도 켜지 못한다
environment.getPropertySources().addFirst(new MapPropertySource("pocketbankSentrySafety",
        Map.of("sentry.send-default-pii", "false", "sentry.max-breadcrumbs", "0")));
```
- 세 서비스 yml에서 같은 두 줄을 지웠다. `SentryReportingTest`가 `sentry.max-breadcrumbs=100`을 줘도 이벤트에 Breadcrumb(계좌번호 URI)이 없는지 본다

`ErrorReporter`: 계정계·송금 전용 알림 메서드 7개를 빼고 `reportAlert(message, level, fingerprint, tags)` 하나로 바꿨다. 업무 알림은 서비스의 `AccountAlerts`·`InterbankAlerts`에 있다.

`ErrorCode`
```diff
-    // DB 시간 상한(문장·트랜잭션)을 넘겼다. 트랜잭션이 통째로 롤백돼 다시 보내도 된다
+    // DB 시간 상한(문장·트랜잭션)을 넘겼거나(통째로 롤백) 다른 우리 서비스가 답하지 않았다(멱등키로 다시 보내면 첫 결과를 받는다)
     SERVICE_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "지금은 처리할 수 없습니다. 잠시 후 다시 시도해 주세요"),
+    // 내부 API 전용(대외계 ↔ 계정계). 대외계 복구 작업이 "보류 없음"을 확인하며 무효로 표시한 보류 번호로 늦게 묶으려 했다
+    HOLD_VOIDED(HttpStatus.CONFLICT, "취소된 보류 번호입니다"),
```

`IdempotencyKeyHeader`(헤더 이름·형식 상수), `ValidAccountNumber`(public으로) — 세 서비스의 웹 입구가 같은 규칙을 쓴다.

### 대외계: 흐름 (`InterbankTransferFlow`)

계정계 보류는 인터페이스 `AccountHolds`(place·settle·release·voidHold·heldBefore)로 부르고, HTTP 구현은 `AccountHoldsClient`다. 테스트는 메모리 가짜로 바꿔 끼운다.

```diff
         try {
-            hold = accountApi.placeHold(id, fromAccountNumber, amount);
+            hold = accountHolds.place(id, fromAccountNumber, amount);
         } catch (BusinessException rejected) {
+            // 복구 작업이 먼저 "보류 없음"으로 무효를 남겼다. 송금 건은 그쪽이 닫는다
+            if (rejected.errorCode() == ErrorCode.HOLD_VOIDED) {
+                return store.get(id);
+            }
             store.deleteRequested(id);
             throw rejected;
+        } catch (RestClientException unknown) {
+            // 묶였는지 모른다. 송금 건을 REQUESTED 로 두면 복구 작업이 무효 기록으로 확정한다(묶였으면 이어서 닫는다)
+            log.warn("hold outcome unknown requestId={} error={}", id, unknown.getClass().getSimpleName());
+            return claim.transfer();
         }
-        InterbankTransferResult pending = store.markPending(id, hold.amount());
-        // 함정: 보류가 늦어 복구 작업이 "보류 없음"으로 먼저 실패로 닫았을 수 있다. …
-        if (pending.status() != InterbankTransferStatus.PENDING) {
-            accountApi.releaseHold(id);
-            return pending;
+        // 함정: 묶은 뒤 이 스레드가 멈춘 사이 복구 작업이 송금 건을 먼저 옮겼을 수 있다. 그쪽이 "보내지 않음"으로 닫으니 여기서 보내면 돈이 나가고 고객은 실패로 받는다
+        if (!store.markPending(id, hold.amount())) {
+            return closeOrLeave(id, () -> accountHolds.release(id));
         }
         return switch (externalBankApi.send(…)) {
-            case COMPLETED -> succeed(id);
-            case REJECTED, NOT_DELIVERED -> fail(id);
+            case COMPLETED -> closeOrLeave(id, () -> succeed(id));
+            case REJECTED, NOT_DELIVERED -> closeOrLeave(id, () -> fail(id));
@@ resolve
         if (status == InterbankTransferStatus.REQUESTED) {
-            // 보류 단계에서 멈췄다. 보류가 없으면 돈도 안 묶였고 보내지도 않았다
-            Optional<HoldResult> hold = accountApi.findHold(id);
-            if (hold.isEmpty()) {
+            // 보류 단계에서 멈췄다. 무효로 남기면 늦게 오는 묶기도 막혀 "돈이 안 묶였다"가 확정된다
+            Hold hold = accountHolds.voidHold(id);
+            if (hold.status() == AccountHolds.Status.VOIDED) {
                 store.complete(id, Outcome.FAILED);
                 return;
             }
-            store.markPending(id, hold.get().amount());
-            status = InterbankTransferStatus.PENDING;
+            // 묶였다. 이 작업이 송금 건을 옮기면 요청 경로는 보내지 않으니 바로 풀고 실패로 닫는다
+            if (store.markPending(id, hold.amount())) {
+                fail(id);
+                return;
+            }
+            // 요청 경로가 먼저 옮겼다. 상대 은행에 보냈을 수 있으니 조회로 닫는다
+            InterbankTransferResult current = store.get(id);
+            if (current.status() == SUCCEEDED || current.status() == FAILED) {
+                return;
+            }
+            status = current.status();
+    // 요청 경로에서 계정계 반영이 끝나지 않으면(응답 없음·락 충돌 등) 송금 건을 열린 채 두고 지금 상태를 돌려준다. 복구 작업이 같은 보류 번호로 마저 닫는다
+    // 함정: 업무 오류(409 다시 시도 등)를 고객에게 넘기지 않는다. 상대 은행에는 이미 보냈다. 새 키로 다시 보내면 두 번 나간다
+    private InterbankTransferResult closeOrLeave(UUID id, Runnable close) {
+        try { close.run(); } catch (BusinessException | RestClientException notApplied) { log.warn(…); }
+        return store.get(id);
+    }
```

| 계정계 응답 | 묶기(요청 경로) | 확정·해제(요청 경로) | 무효(복구) |
|---|---|---|---|
| 2xx | 다음 단계 | 송금 건 닫기 | VOIDED면 실패로 닫기. 묶였으면 REQUESTED→PENDING을 옮긴 쪽이 정한다: 복구가 옮겼으면 아무도 안 보냈으니 바로 해제·실패, 요청이 먼저 옮겼으면 조회 |
| 업무 4xx(락 충돌 등) | (아래 두 줄) | 송금 건 열어 두고 202, 복구가 다시 반영(고객에게 409를 넘기지 않는다) | 이번 회차 실패, 다음 분에 다시 |
| `HOLD_VOIDED` | 지우지 않고 지금 상태(복구가 닫는다) | — | — |
| 그 밖의 업무 4xx(잔액 부족·락 충돌 등) | 송금 건 삭제 후 그 오류(같은 키로 다시) | — | — |
| 모름(타임아웃·5xx) | REQUESTED로 두고 202, 복구가 무효로 확정 | 송금 건 열어 두고 202, 복구가 다시 반영 | 이번 회차 실패, 다음 분에 다시 |

- 안 하면(모름을 실패로): 묶기 응답만 잃었는데 송금 건을 지우면, 고객이 같은 키로 다시 보낼 때 새 송금 번호로 또 묶인다. 첫 보류는 아무도 풀지 않는다

`InterbankTransferStore`: 멱등키를 `String`으로(계정계 `IdempotencyKey` 타입을 더는 못 쓴다), `get(id)`, `findClosedOrMissing(ids)` 추가.

`InterbankTransferStore.markPending`·`InterbankTransferEntity.markPending`: 결과 대신 "REQUESTED에서 옮겼나"(boolean)를 돌려준다.
```diff
-    InterbankTransferResult markPending(UUID publicId, BigDecimal heldAmount) {
-        InterbankTransferEntity transfer = lock(publicId);
-        transfer.markPending(heldAmount);
-        return transfer.toResult();
+    // REQUESTED 에서 옮긴 쪽만 true. 요청 경로는 true 일 때만 상대 은행에 보내고, 복구 작업은 true 면 아무도 보내지 않았다고 확정한다
+    boolean markPending(UUID publicId, BigDecimal heldAmount) {
+        return lock(publicId).markPending(heldAmount);
```
- 안 하면: 요청 스레드가 묶은 뒤 멈춘 사이 복구가 REQUESTED→PENDING으로 옮기고 상대 은행에 조회하는 중이면, 요청 스레드의 `markPending`도 PENDING을 돌려받아 "내가 옮겼다"로 읽고 보낸다. 복구가 그 전에 받은 "요청 없음"으로 11분 뒤 실패·해제하면, 늦게 간 송금을 상대가 처리했을 때 돈은 나가고 보류는 풀린다. 지금은 상대 은행 처리 마감(10분)이 막을 뿐 우리 코드로는 못 막았다
- 그리고 보낸 적 없는 송금도 복구가 PENDING→UNKNOWN으로 두어 최대 11분 돈을 묶었다. 이제 복구가 옮겼으면 바로 푼다

`HoldReconciliationJob`(새, 매일 03:30 KST)
```java
// 교차 대사: 계정계에 오래 묶인 보류 가운데 이 서비스의 송금 건이 없거나 이미 끝난 것을 찾아 알린다
// 송금 흐름은 계정계 반영 뒤에 송금 건을 닫아서 정상이면 0건이다. 나오면 아무도 풀지 않는 돈이라 사람이 확인한다
// 두 서비스의 DB 가 달라 SQL 조인으로 맞춰 보지 못한다. 계정계 API 로 보류 번호를 받아 이쪽 DB 와 비교한다
// 함정: 방금 묶인 보류는 송금 건이 아직 REQUESTED 라 열린 것으로 보인다. 오래된 것만 본다(minAge)
```

`transfer/api/InterbankTransferController` `/internal/accounts/{no}/interbank-transfers`: 끝난 상태(FAILED 포함)도 200으로 준다. 고객에게 줄 HTTP 상태(200·202·422)는 채널계가 정한다.

### 채널계

`AccountController`는 공개 경로·검증·응답 모양을 그대로 두고 내부 API로 넘긴다.
- 응답은 채널계 응답 타입으로 받아 다시 내보낸다. 내부 API가 모르는 enum 값(새 상태)을 보내면 읽지 못해 503이다. 새 값이 고객에게 그대로 새지 않는다
- 거래 내역: 받은 커서를 풀어 `cursor=<줄 id>`로 넘기고, 받은 `nextCursor`(Long)를 암호화해 내보낸다
- 타행 송금: 대외계 결과가 FAILED면 422 `INTERBANK_TRANSFER_REJECTED`, SUCCEEDED면 200, 그 밖 202(그대로)
- `DownstreamClient`(계정계·대외계 각각 `AccountServiceClient`·`InterbankServiceClient`): 시간 상한을 따로 둔다. 계정계 읽기 12초(계정계 트랜잭션 상한 10초보다 길게), 대외계 20초(보류 5초 + 상대 은행 4초 + 확정 5초)

### 설정·빌드

- `buildSrc`: 서비스 4개에 같은 Java 25·포맷·커버리지·테스트 JVM 설정을 한 곳에. 함정: Boot 플러그인이 없는 모듈(common-web)은 `-parameters`가 꺼져 `@PathVariable` 이름을 못 읽는다(500). 컨벤션에서 켠다
- 서비스별 `application.yml`: 포트(8080·8081·8082), 계정계·대외계는 `server.address` 기본 127.0.0.1(인증 없는 내부 API를 bootRun 때 같은 네트워크에 열지 않는다. compose 컨테이너만 `*_SERVICE_BIND=0.0.0.0`), 계정계·대외계 `trust-incoming`, 대외계는 자기 DB 계정·`pocketbank.account-service`·`hold-reconciliation`
- `compose.yaml`: postgres에 대외계 비밀번호 2개, `profiles: ['apps']`로 세 서비스 컨테이너(계정계·대외계 포트는 열지 않음, 채널계만 127.0.0.1:8080). 기본 `docker compose up`·bootRun은 전처럼 DB·가짜 은행만 띄운다
- `.env.example`: `POSTGRES_INTERBANK_PASSWORD`, `POSTGRES_INTERBANK_APP_PASSWORD`
- `compose.yaml` 세 서비스에 `SENTRY_ENVIRONMENT`도 넘긴다(없으면 컨테이너는 늘 `local`)
- 계정계·대외계 테스트를 저장소 루트가 아닌 모듈 폴더에서 돌린다. 루트에서 돌면 `optional:file:.env`가 개발자의 `.env`(상대 은행 주소·Sentry 환경 등)를 테스트 설정으로 읽는다. 초기화 스크립트 폴더는 시스템 속성 `pocketbank.initdb`로 넘긴다(시스템 테스트와 같은 방식). `bootRun`은 그대로 루트(.env·compose)
- 주석 정리: `settings.gradle.kts`의 문서 경로, 세 서비스 yml에 반복된 Sentry 설명, 채널계 컨트롤러에서 계정계·대외계와 같은 설명, `AccountHolds`에서 `ServiceClients`와 같은 결과 3분류 설명을 지웠다
- 실행 jar 이름을 `<서비스>.jar`로 고정(compose·시스템 테스트가 찾는다)

### 계좌 개설 멱등키 (다중 에이전트 검증 뒤 사용자 결정)

서비스를 나눈 뒤로는 채널계가 계정계 응답을 못 받으면 503 "잠시 후 다시 시도"를 준다. 돈이 움직이는 요청은 멱등키가 있어 다시 보내도 안전하지만, 개설과 상태 변경은 아니었다.

**공개 API 변경: `POST /api/accounts`에 `Idempotency-Key` 헤더가 필수다.** 없으면 400.

`V28__idempotent_account_open.sql` (새)
```sql
-- 계좌 개설도 멱등키로 받는다. 개설 결과에는 전표가 없어 계좌 칸만 채운다
ALTER TABLE idempotency_records
    DROP CONSTRAINT ck_idempotency_records_scope,
    ADD CONSTRAINT ck_idempotency_records_scope
        CHECK (scope IN ('OPEN', 'DEPOSIT', 'WITHDRAWAL', 'TRANSFER', 'CANCEL')),
    DROP CONSTRAINT ck_idempotency_records_result_state,
    ADD CONSTRAINT ck_idempotency_records_result_state CHECK (
        (… 결과 칸이 모두 비었다 = 선점만 됨 …)
        OR
        (account_number IS NOT NULL AND owner_name IS NOT NULL AND balance_after IS NOT NULL
            AND account_status IS NOT NULL AND account_opened_at IS NOT NULL
            AND (scope = 'OPEN') = (transaction_id IS NULL)
            AND (scope = 'OPEN') = (posted_at IS NULL)
            AND (scope = 'CANCEL') = (original_transaction_id IS NOT NULL))
    );
```
- 새 테이블 대신 기존 멱등 기록을 쓴 이유: 같은 키가 동시에 오면 INSERT가 앞 트랜잭션을 기다렸다 결과를 읽는 동작이 이미 동시성 테스트로 검증돼 있다. 앱 계정 권한(선점 INSERT, 결과 칸 UPDATE)도 그대로 맞는다

`IdempotencyStore`
```diff
-// 멱등 기록. 돈 거래가 두 번 실행되지 않게 막는다. …
+// 멱등 기록. 쓰기 요청(돈 거래·계좌 개설)이 두 번 실행되지 않게 막는다. …
+    // 계좌 개설. 결과에 전표가 없어 계좌만 남긴다
+    Optional<AccountResult> claimOpen(String key, Record request) {
+        return claimStored(Scope.OPEN, key, request).map(Stored::account);
+    }
+    void completeOpen(String key, AccountResult account) {
+        … UPDATE … WHERE scope = 'OPEN' AND idempotency_key = :key AND account_number IS NULL
+    }
     enum Scope {
+        OPEN,
```
- 돈 거래의 `claim`은 같은 `claimStored`(선점 → 기다림 → 같은 요청인지 해시 비교)를 쓰고 결과를 `TransactionResult`로 바꾼다

`AccountService.open`
```diff
+    // 같은 키로 다시 오면 계좌를 새로 만들지 않고 첫 결과를 돌려준다
     @Transactional
-    public AccountResult open(String ownerName) {
+    public AccountResult open(IdempotencyKey key, String ownerName) {
+        OpenRequest request = new OpenRequest(ownerName);
+        Optional<AccountResult> replay = idempotencyStore.claimOpen(key.value(), request);
+        if (replay.isPresent()) {
+            return replay.get();
+        }
         … 계좌 번호 발급·저장
+        idempotencyStore.completeOpen(key.value(), result);
```
- 이름 검증 실패 등으로 롤백되면 선점도 함께 롤백돼 같은 키로 고쳐 보낼 수 있다(돈 거래와 같다)

`AccountEntity`
```diff
+    // 상태 변경 셋 모두 이미 그 상태면 그대로 둔다. 응답을 못 받고 다시 보낸 요청이 실패로 보이지 않게 한다
     void suspend() {
+        if (status == AccountStatus.SUSPENDED) {
+            return;
+        }
         requireStatus(AccountStatus.ACTIVE);
```
- `reactivate`(이미 ACTIVE), `close`(이미 CLOSED)도 같다. 다른 상태에서 오는 잘못된 전이(정지 계좌 해지, 해지 계좌 정지·재개)는 여전히 422
- 상태 변경에 멱등키를 두지 않은 이유: 결과가 "그 상태가 됐다" 하나뿐이라 같은 요청을 다시 해도 결과가 같다. 계좌 행 락 안에서 확인하므로 동시 요청도 한쪽만 바꾼다

계정계 `AccountController.open`·`AccountApi.open`·채널계 `AccountController.open`: `Idempotency-Key` 헤더를 받아 넘긴다(형식은 다른 쓰기 요청과 같은 `IdempotencyKeyHeader.FORMAT`).

## 실행 방법

```
# 1) 끝나지 않은 송금이 없는지 확인(계정계 V26 이 송금 건 테이블을 지운다). 0건이어야 한다
docker compose exec postgres psql -U pocketbank -d pocketbank \
  -c "SELECT status, count(*) FROM interbank_transfers WHERE status NOT IN ('SUCCEEDED','FAILED') GROUP BY status"
# 2) .env 에 POSTGRES_INTERBANK_PASSWORD, POSTGRES_INTERBANK_APP_PASSWORD 추가(.env.example)
# 3) 이미 있는 볼륨이면 대외계 DB·계정을 만든다(새 볼륨은 자동)
docker compose up -d postgres
docker compose exec postgres sh /docker-entrypoint-initdb.d/02-create-interbank-db.sh
# 4) 서비스 셋(터미널 셋) 또는 컨테이너로
./gradlew :account-service:bootRun   ./gradlew :interbank-service:bootRun   ./gradlew :channel-service:bootRun
./gradlew bootJar && docker compose --profile apps up
# 계좌 개설에도 멱등키가 필요하다
curl -X POST localhost:8080/api/accounts -H 'Content-Type: application/json' \
  -H "Idempotency-Key: $(uuidgen)" -d '{"ownerName":"홍길동"}'
```

## 테스트 변경

| 모듈 | 파일 | 변경 |
|---|---|---|
| common-web | `ServiceClientsTest` (새) | 우리 규격 4xx → 같은 코드의 업무 오류 / 코드·상태가 어긋나거나 규격 본문이 없는 4xx → 업무 거절 아님 / 5xx·읽기 초과 → 모름 / 추적 ID 헤더 전달 / 예외 메시지에 응답 본문 없음 |
| common-web | `GlobalExceptionHandlerTest` | 다른 서비스 무응답 → 503 `SERVICE_BUSY`, 주소 안 실음 / 받는 쪽 5xx는 Sentry 안 보냄 / 끊김·규격 밖 4xx는 Sentry로 보냄 |
| common-web | `ServiceClientsTest` (추가) | 우리 규격이어도 `NOT_FOUND`·`METHOD_NOT_ALLOWED`는 업무 거절 아님 / 받는 쪽이 필드를 더해도 읽음 |
| common-web | `TraceIdFilterTest` | 공개 API는 들어온 ID 무시 / 내부는 이어 쓰고 형식이 틀리면 새로 |
| common-web | `SentryReportingTest` | DB 없이. `max-breadcrumbs=100`을 줘도 Breadcrumb 없음(강제 설정). 업무 알림 4건 → `reportAlert` 1건 |
| common-web | `HealthControllerTest`, `ValidAccountNumberTest`, `TestWebApplication`(새) | 옮김(DB 없이 뜨는 테스트 앱) |
| account | `HoldVoidRaceTest` (새) | 무효가 커밋 전일 때 묶기 → 기다렸다 `HOLD_VOIDED`, 보류 0 / 묶기가 커밋 전일 때 무효 → 기다렸다 HELD 반환(한쪽 트랜잭션을 열어 둔 채 다른 스레드로 재현) |
| account | `HoldServiceTest` | 무효 뒤 묶기 거절·재무효 멱등 / 묶인 보류는 무효로 안 바뀜 / 무효 해제는 그대로·확정은 거부 / 오래 묶인 번호만(확정·무효 제외). `find` 테스트 삭제 |
| account | `HoldControllerTest` (새) | 같은 번호 재묶기 1회·확정 / 잔액 부족 422 / 무효 뒤 묶기 409 `HOLD_VOIDED` / 오래 묶인 번호 |
| account | `AccountControllerTest` | 공개 API 테스트를 내부 API(`/internal/accounts`)로. 커서는 줄 id 그대로. 커서 위조·다른 계좌 커서 테스트는 채널계로 |
| account | `AccountControllerTest` (추가) | 같은 키로 개설 두 번 → 같은 계좌 / 같은 키에 다른 이름 → 422 `IDEMPOTENCY_KEY_REUSED` / 개설에 키 없음 → 400 / 같은 정지·해지 다시 → 200. 422 기대 목록에서 "정상 계좌 재개", "정지 계좌 다시 정지"를 빼고 "해지 계좌 정지"를 더함 |
| account | `AccountEntityTest` | 이미 그 상태로 바꾸는 요청은 그대로 / 잘못된 전이 검사에서 같은 상태 경우를 뺌 |
| account | `AccountServiceTest`, `AccountApiTest`, `AccountFixtures`, `HoldControllerTest` | 개설에 멱등키 |
| account | `AccountResponseMappingTest` | 채널계에서 옮김(내부 API enum 매핑) |
| account | `ReconciliationJobTest`, `BusinessDaySwitchJobTest`, `BusinessDaySwitchJobCommitTest` | `ErrorReporter` 업무 알림 → `AccountAlerts` |
| account | `ModularityTest`, `TestcontainersConfiguration`, `TestAccounts`, `TestAccountServiceApplication`, `application.properties` | 서비스 하나 기준으로. 초기화 스크립트 폴더 전체를 컨테이너에 |
| interbank | `InterbankTransferFlowTest` | 계정계를 `FakeAccountHolds`(메모리)로. 추가: 상대 완료 뒤 확정이 락 충돌(409)로 거절 → 예외 없이 PENDING(리뷰 MUST FIX 재현) / 락 충돌 거절 뒤 같은 키 재처리 / 묶기 응답 없음 → REQUESTED·안 보냄 → 복구가 무효로 실패 확정, 늦은 묶기 거절 / 복구가 먼저 무효 → 안 보내고 송금 건 유지 / 상대 완료 뒤 확정 응답 없음 → PENDING, 복구가 확정 / 보류 전 멈춘 송금은 무효로 남기고 실패 |
| interbank | `InterbankTransferFlowTest` (추가) | 묶은 뒤 멈춘 사이 복구가 끝까지 처리 → 요청은 안 보내고 FAILED·보류 0 / 복구가 송금 건을 옮기고 처리 중 → 요청은 안 보냄 / 요청이 먼저 옮겼으면 복구는 풀지 않고 조회. "복구가 먼저 실패로 닫았으면"(실제로 생길 수 없는 출발 상태) 테스트는 위 둘로 바꿈. "보류 직후 멈춘 송금"은 조회 없이 해제·FAILED로 기대값 변경 |
| interbank | `FakeAccountHolds` | `afterNextPlace` 훅(묶은 직후 끼어들기) |
| interbank | `AppDbRolePrivilegeTest` (새) | 앱 계정은 송금 번호·멱등키·받는 계좌를 못 고치고 DDL·TRUNCATE·Flyway 이력 불가(42501) / 계정계 앱 계정 → 대외계 DB, 대외계 앱 계정 → 계정계 DB 접속 거부 |
| interbank | `InterbankAlertsTest` (새) | 결과 모름 WARNING / 수동 확인 ERROR / 교차 대사 ERROR·건수, fingerprint 고정 |
| account | `AccountAlertsTest` (새) | 알림 5종 수준·fingerprint·태그(분리 때 `SentryReportingTest`에서 빠진 확인을 되살림) |
| interbank | `AccountHoldsClientTest` (새) | 묶기 요청 본문·응답 / `HOLD_VOIDED` 업무 오류 / 늦음·5xx·빈 본문 → 모름 / 무효는 금액 없음 / 오래 묶인 번호 |
| interbank | `HoldReconciliationJobTest`, `InterbankStoreReconciliationTest` (새) | 닫혔거나 없는 송금 건의 보류만 알림 / 실제 DB에서 고르기 |
| interbank | `InterbankTransferControllerTest` (새), `InterbankServiceApplicationTest` (새), `ModularityTest`, `TestcontainersConfiguration` | FAILED도 200, 업무 오류 4xx, 은행 코드 검증 / 대외계 DB에 Flyway·validate 통과해 뜸 |
| channel | `AccountControllerTest` (새, WireMock) | 멱등키·본문 그대로 넘김 / 업무 오류 같은 코드 / 늦음·5xx → 503 / 모르는 enum → 503(값 안 샘) / 추적 ID 전달 / 계좌번호·멱등키 검증에서 막고 안 부름 / 커서 암호화·복호화, 다른 계좌·위조 커서 400 / 송금 200·202·422·409 |
| channel | `AccountControllerTest` (추가) | 개설은 멱등키를 계정계에 넘김 / 개설에 키 없음 → 400, 계정계 안 부름 |
| channel | `AccountControllerTest` (추가) | 개설 이름 누락·입금 금액 누락·멱등키 형식·이체 받는 계좌 누락/형식·타행 은행 코드 형식/받는 계좌 누락 → 400이고 내부 서비스 안 부름 / 페이지 크기 101 → 400 |
| channel | `ApiValuesTest` (새), `ModularityTest` | 공개 enum 값 고정 |
| channel | `AccountControllerErrorTest`, `InterbankTransferControllerTest` | 삭제(위 테스트와 시스템 테스트로) |
| system-test | `InterbankFailurePropagationTest` | 세 jar를 프로세스로(요청 스레드 4개). 타행 송금 끝까지 200·잔액·내역 / 거절 422·돈 다시 씀 / **느린 송금 4건 중에도 계정계 조회 1초 안(켬)** / 채널계를 거친 조회는 `@Disabled`(레슨 17 재현) |

## 검증

- `./gradlew cleanTest check` 종료 코드 0. 테스트 629개(common-web 48, account 451, interbank 67, channel 55, system-test 4 중 1개 레슨 17용 꺼 둠, fake-bank 4)
- 재현 → 통과
  - 장애 전파: 모놀리스에서 실패하던 "느린 송금 중 계좌 조회 1초"가 분리 뒤 계정계 조회로 통과
  - 채널계를 거친 같은 조회는 `@Disabled`를 잠시 풀어 돌렸을 때 실패 `채널계 조회가 1초 안에 답하지 못했다(채널계 요청 스레드 고갈)`. 계정계는 격리됐지만 채널계가 대외계를 기다리며 스레드를 쥔다. 레슨 17(시간 상한·서킷 브레이커)의 재현으로 남긴다
- 돌연변이(모두 잡힘, 되돌림): 묶기 유니크 충돌을 `HOLD_VOIDED`로 안 바꿈 / 무효 기록 `ON CONFLICT` 없음 / 무효 번호로도 묶음 / `HOLD_VOIDED`를 받고 송금 건 삭제 / 묶기 응답 없음을 그대로 던짐 / 복구가 무효 확인 없이 PENDING / 확정 응답 없음을 그대로 던짐 / 4xx 코드만 보고 상태 안 맞춤 / 교차 대사가 열린 송금을 고름 / 락 충돌 거절에도 송금 건 유지
- compose(`--profile apps`)를 임시 프로젝트 이름과 임시 env로 띄워 확인하고 볼륨째 지웠다(사용자 `.env`·볼륨은 건드리지 않음)
  - 개설 → 입금 → 타행 송금 200 SUCCEEDED → 거절 계좌로 422 → 내역에 `INTERBANK_TRANSFER_OUT`
  - 계정계 앱 계정으로 대외계 DB, 대외계 앱 계정으로 계정계 DB 접속 → 둘 다 `permission denied … CONNECT privilege`
  - 채널계 요청의 추적 ID가 대외계 로그에 같은 값으로 찍힌다
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX 1: 상대 은행 COMPLETED 뒤 계정계 확정이 락 시간 초과로 409 `CONCURRENT_TRANSACTION`을 주면, `closeOrLeave`가 `RestClientException`만 잡아 그 409가 고객에게 갔다. 돈은 나갔는데 "다시 시도"를 받고, 새 키로 다시 보내면 두 번 송금된다 → 재현 테스트 실패 확인 후 업무 오류도 잡아 송금 건을 열어 둠(통과). 확정·해제가 업무 오류로 거절되면 반영 안 된 게 확실해 복구가 같은 번호로 다시 하면 된다
  - SHOULD IMPROVE: 모르는 4xx 예외 메시지에 경로(계좌번호)가 실림 → 상태만 / bootRun 때 내부 API가 0.0.0.0에 열림 → `server.address` 127.0.0.1 기본 / `@Disabled` 사유의 레슨 번호, `.env.example`의 문서 경로 → 지움. 모두 반영
  - ALTERNATIVE: V26에 열린 송금 검사 `DO` 블록 → 반영(위). 채널계 빈 하위 클라이언트 두 개 대신 `@Qualifier` → 유지(타입 이름으로 어느 서비스인지 드러난다)
  - DEFER: 채널계 대외계 읽기 상한 20초가 DB 대기까지 겹치면 모자랄 수 있음(503 뒤 같은 키로 결과를 받아 돈은 안전, 레슨 17 시간 예산) / 예약 작업 중복 실행(ShedLock) / ~~복구가 먼저 PENDING으로 옮긴 송금을 요청 스레드도 보낼 수 있음~~ → 아래 다중 에이전트 검증에서 고침
  - KEEP: 응답 3분류, 무효 기록 경합 두 순서, 거절 시 REQUESTED만 삭제, 추적 ID 형식 검사, DB CONNECT 분리, 교차 대사가 무효 기록을 세지 않음, 서비스별 Hikari·JPA 설정

- 다중 에이전트 검증(읽기 전용 4개를 따로: 돈 흐름·경합 / 서비스 경계·HTTP / 마이그레이션·보안·운영 / 옮기며 잃은 것·테스트·주석). 앞 리뷰 결론은 알려 주지 않았다
  - 넷 다 돈이 두 번 나가거나 사라지는 경로는 못 찾음. V1~V25 바이트 동일(`cmp`), 대외계 V1이 옛 V23~V25 최종 모양과 같음, 공개 API 경로·상태·응답 모양이 모놀리스와 같음, 운영 동작(검증·잡·알림·오류 코드)은 빠진 것 없음
  - 고침(재현 실패 → 통과)
    - 복구와 요청이 같은 송금을 둘 다 "내가 보낸다"로 읽음(위 `markPending`). 앞 리뷰가 DEFER로 둔 것을 바로 고쳤다. 재현 2건 실패(`send` 호출됨 / UNKNOWN인데 보류 해제) → 통과. 돌연변이 3개(요청이 결과 무시하고 보냄 / 복구가 옮겨도 조회 / 복구가 못 옮겨도 해제) 모두 테스트 실패로 잡힘(컴파일 실패 아님 확인), 되돌림
    - 우리 서비스의 `NOT_FOUND`·`METHOD_NOT_ALLOWED`가 업무 오류로 고객에게 감 → 재현 실패 → 통과
    - 응답을 못 받은 내부 호출이 Sentry로 안 감 → 재현 실패 → 통과
    - 대외계 DB 권한·DB 간 접속 차단 테스트 없음 → 추가. V1의 UPDATE 권한을 모든 칸으로 넓히면 3건, 초기화 스크립트의 `REVOKE CONNECT`를 빼면 2건 실패하는 것 확인, 되돌림
    - 알림 내용 테스트 약해짐, 채널계 본문 검증 테스트 없음 → 추가(동작은 원래 맞았다)
    - 테스트가 `.env`를 읽을 수 있음, compose `SENTRY_ENVIRONMENT` 누락, 주석 규칙 위반(문서 경로)·반복 설명, `data()` 중복 → 고침
    - 계좌 개설 멱등키(사용자 결정): 재현 8건 실패(같은 키로 계좌 둘 `100-…80`·`100-…81` / 키 없어도 201 / 다른 이름도 201 / 같은 정지·해지 다시 422 / 엔티티가 같은 상태 전이를 거부 / 채널계가 키를 안 넘기고 키 없어도 부름) → 통과. 돌연변이(저장된 첫 결과를 무시하고 새로 만듦) 잡힘, 되돌림
  - 확인만 하고 둔 것: 내부 응답에 모르는 필드가 와도 읽는다(테스트로 확인, 원래 통과)
  - 사용자 결정(아래 "계좌 개설 멱등키"): 계좌 개설은 멱등키가 없어, 계정계가 12초 안에 답하지 못해 503 "다시 시도"를 받은 고객이 다시 보내면 계좌가 둘 생길 수 있었다(모놀리스는 500이라 다시 보내라고 하지 않았다). 정지·재개·해지는 다시 보내면 422(실패처럼 보임). 선택지: 개설에도 멱등키(선택) / 멱등키 없는 요청의 결과 모름은 다른 문구 / DEFER
  - DEFER: 계정계 Flyway가 superuser로 접속(대외계는 전용 소유자) / V26이 끝난 송금의 멱등키도 지워 분리 전 키로 다시 오면 새 송금(로컬 데이터라 받아들임, 운영이면 옮겨야 함) / 묶기 응답 모름 뒤 같은 키 재요청은 복구 전까지 409 IN_PROGRESS(돈 문제 없음) / 교차 대사는 오래된 HELD 1000건까지만 / 02 스크립트는 두 번 못 돈다
  - ALTERNATIVE: Sentry 추적(transaction) 차단을 설정 대신 콜백 빈으로 강제 / 보류 유니크 충돌을 메시지 대신 `ON CONFLICT … RETURNING`으로 / 보류 API 계약 테스트(Spring Cloud Contract) / `postgres` 기본 DB CONNECT도 회수
  - KEEP: `FakeAccountHolds`가 VOIDED 확정·SETTLED 해제에 `IllegalStateException`(실제로는 생기지 않는 상태라 테스트가 터지는 편이 낫다) / 빈 하위 클라이언트 두 개 / `HoldService`의 같은 번호 다른 내용 거절(내부 API 계약)

## 바뀐 파일

- 빌드: `settings.gradle.kts`, 루트 `build.gradle.kts` 삭제, `buildSrc/**`(새), 각 모듈 `build.gradle.kts`(새)
- common-web: `shared/*`(옮김), `ServiceClients`·`IdempotencyKeyHeader`·`SentrySafetySettings`(새), `ErrorReporter`·`ErrorCode`·`GlobalExceptionHandler`·`TraceIdFilter`·`ValidAccountNumber`(수정), `META-INF/spring.factories`
- account-service: `account/**`(옮김), `AccountServiceApplication`, `account/api/AccountController`·`HoldController`·`AccountAlerts`(새), `HoldService`·`PaymentHoldEntity`·`PaymentHoldRepository`·`HoldStatus`·`HoldResult`·`AccountApi`·`ReconciliationJob`·`BusinessDaySwitchJob`·`package-info`, `application.yml`, V26·V27
- interbank-service: `transfer/**`·`external/**`(옮김), `InterbankServiceApplication`, `AccountHolds`·`AccountHoldsClient`·`AccountServiceProperties`·`InterbankAlerts`·`HoldReconciliationJob`·`api/InterbankTransferController`(새), `InterbankTransferFlow`·`InterbankTransferStore`·`InterbankTransferRepository`·`package-info`, `application.yml`, V1
- channel-service: `ChannelServiceApplication`, `channel/client/*`(새), `AccountController`(다시 씀), `package-info`, `application.yml`
- system-test: `RunningServices`, `InterbankFailurePropagationTest`
- 계좌 개설 멱등키: `V28__idempotent_account_open.sql`(새), `IdempotencyStore`, `AccountService`, `AccountEntity`, `AccountApi`, 계정계·채널계 `AccountController`, `DownstreamClient` 주석
- 검증 뒤 수정: `InterbankTransferFlow`·`InterbankTransferStore`·`InterbankTransferEntity`(markPending), `ServiceClients`·`GlobalExceptionHandler`, `DownstreamClient`·`AccountHoldsClient`·`AccountHolds`, 채널계 `AccountController` 주석, 세 서비스 yml 주석, `account-service`·`interbank-service` `build.gradle.kts`·`TestcontainersConfiguration`, `compose.yaml`, `settings.gradle.kts`
- `docker/postgres/initdb/02-create-interbank-db.sh`, `compose.yaml`, `.env.example`
- 문서: 이 문서, `ROADMAP.md`

## 남은 작업

- 레슨 17: 채널계 → 대외계 대기가 채널계 스레드를 잡는다(꺼 둔 시스템 테스트). 시간 상한 조정·서킷 브레이커·벌크헤드
- 레슨 18: 내부 API 인증(지금은 포트를 밖에 안 여는 것뿐)
- ShedLock: 대외계 복구 작업·교차 대사, 계정계 영업일 전환·대사가 인스턴스 둘이면 겹친다
