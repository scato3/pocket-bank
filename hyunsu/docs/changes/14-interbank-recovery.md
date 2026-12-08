# 레슨 14 · 타행 송금 ② 상태 조회와 송금 복구

- 범위: 끝나지 않은 타행 송금(PENDING·UNKNOWN)을 상대 은행에 조회해 닫는 복구 작업, 끝까지 모르면 수동 확인. 로컬 가짜 은행 앱은 다음 기능
- 상태: 푸시
- 사용자 결정
  - 조회 결과 "요청 없음"은 상대 은행 처리 마감(요청 시각 + 10분)이 지난 뒤에만 실패로 확정한다. 그 전에는 조회가 원요청보다 먼저 닿았을 수 있다
  - 요청 후 30분이 지나도 결과를 모르면 수동 확인(`MANUAL_REVIEW`). 보류 유지, ERROR + Sentry 한 번, 조회는 계속해 결과가 나오면 닫는다
- 직접 정한 것: 복구는 다시 보내지 않고 조회만 한다(①의 MUST FIX와 같은 이유). 상대 은행 규격은 이 문서 아래에 적고 WireMock·가짜 은행 앱이 따른다

---

## 상대 은행 규격 (가짜 은행이 따른다)

| 요청 | 응답 |
|---|---|
| `POST /transfers` `{requestId, bankCode, accountNumber, amount, requestedAt}` | 200 `{"status":"COMPLETED"}` 또는 `{"status":"REJECTED"}`. 같은 `requestId`는 한 번만 처리하고 같은 결과를 돌려준다 |
| `GET /transfers/{requestId}` | 200 `{"status":"COMPLETED"\|"REJECTED"}`, 없으면 404 `{"status":"NOT_FOUND"}` |
| 처리 마감 | `requestedAt` + 10분이 지난 요청 번호는 처리하지 않는다 |

## 흐름

```
InterbankTransferRecoveryJob  (매 분, pocketbank.interbank-recovery.cron)
  계정계: 요청한 지 1분이 지난 미완료 송금 — 결과 기다림(PENDING·UNKNOWN) 100건 + 수동 확인 100건, 각각 오래된 순
  건마다 InterbankTransferFlow.resolve  (한 건이 실패해도 나머지 계속, 실패는 Sentry)
    대외계 inquire(requestId)
      COMPLETED → 성공 확정(보류 확정 + 전표)      REJECTED → 실패(보류 해제)
      NOT_FOUND → 요청 + 11분 지났으면 실패, 아니면 모름
      UNKNOWN(연결·타임아웃·5xx·규격 없는 404) → 모름
    모름: 요청 + 30분 지났으면 MANUAL_REVIEW(처음만 알림), 아니면 PENDING → UNKNOWN
```

결과 반영은 ①의 `completeInterbankTransfer`를 그대로 쓴다. 송금 건 잠금 뒤 "이미 끝났나"를 보므로, 요청 스레드와 복구가 같은 송금을 동시에 닫아도 보류는 한 번만 확정·해제된다.

## 운영 코드

### V24

```sql
-- 조회를 계속해도 결과를 모르는 송금은 사람이 확인한다. 보류는 그대로 두고, 조회도 계속해 결과가 나오면 닫는다
ALTER TABLE interbank_transfers DROP CONSTRAINT ck_interbank_transfers_status;
ALTER TABLE interbank_transfers
    ADD CONSTRAINT ck_interbank_transfers_status
        CHECK (status IN ('PENDING', 'SUCCEEDED', 'FAILED', 'UNKNOWN', 'MANUAL_REVIEW'));

-- 복구 작업이 끝나지 않은 송금을 오래된 순으로 찾는다. 끝난 송금이 쌓여도 이 인덱스는 커지지 않는다
CREATE INDEX ix_interbank_transfers_open ON interbank_transfers (requested_at)
    WHERE status IN ('PENDING', 'UNKNOWN', 'MANUAL_REVIEW');
```

### 대외계: 조회

- 송금과 달리 조회는 연결이 안 돼도 UNKNOWN이다. 조회가 안 닿은 건 송금 결과에 대해 아무것도 말해 주지 않는다
- 404는 상대 은행 규격 본문(`{"status":"NOT_FOUND"}`)이 있을 때만 NOT_FOUND. 주소·경로 설정 오류나 게이트웨이 404를 "요청 없음"으로 보면, 실제로 입금된 송금까지 한꺼번에 실패로 닫혀 돈이 두 번 나간다(리뷰 SHOULD IMPROVE)
- 송금 요청에 `requestedAt`을 실어 상대가 처리 마감을 같은 기준으로 센다

```java
    // 상대 은행에 그 요청 번호의 처리 결과를 묻는다. 예외를 던지지 않는다
    public InquiryOutcome inquire(UUID requestId) {
        try {
            BankResponse response = restClient
                    .get()
                    .uri("/transfers/{requestId}", requestId)
                    .retrieve()
                    .body(BankResponse.class);
            InquiryOutcome outcome = response == null
                    ? InquiryOutcome.UNKNOWN
                    : switch (outcomeOf(response.status())) {
                        case COMPLETED -> InquiryOutcome.COMPLETED;
                        case REJECTED -> InquiryOutcome.REJECTED;
                        case NOT_DELIVERED, UNKNOWN -> InquiryOutcome.UNKNOWN;
                    };
            log.info("interbank transfer inquired requestId={} outcome={}", requestId, outcome);
            return outcome;
        } catch (HttpClientErrorException.NotFound e) {
            // 함정: 경로·주소 설정 오류나 게이트웨이도 404 를 준다. 상대 은행 규격 본문이 있을 때만 "요청 없음"으로 본다
            InquiryOutcome outcome = isBankNotFound(e) ? InquiryOutcome.NOT_FOUND : InquiryOutcome.UNKNOWN;
            log.info("interbank transfer inquired requestId={} outcome={} status=404", requestId, outcome);
            return outcome;
        } catch (RestClientResponseException e) {
            log.warn("interbank inquiry error status requestId={} status={}", requestId, e.getStatusCode());
            return InquiryOutcome.UNKNOWN;
        } catch (RestClientException e) {
            log.warn("interbank inquiry failed requestId={} error={}", requestId, e.getClass());
            return InquiryOutcome.UNKNOWN;
        }
    }

    private static boolean isBankNotFound(HttpClientErrorException.NotFound e) {
        try {
            BankResponse body = e.getResponseBodyAs(BankResponse.class);
            return body != null && "NOT_FOUND".equals(body.status());
        } catch (RuntimeException unreadable) {
            return false;
        }
    }
```

### 송금 모듈: resolve, 복구 작업, 설정

```java
    // 끝나지 않은 송금을 상대 은행에 조회해 닫는다. 다시 보내지 않는다
    // 함정: 시간이 지났다는 이유만으로 실패로 닫지 않는다. "요청 없음"도 처리 마감이 지난 뒤에만 실패다(조회가 원요청보다 먼저 닿았을 수 있다)
    public void resolve(OpenInterbankTransfer transfer) {
        Instant now = Instant.now(clock);
        InterbankTransferOutcome outcome =
                switch (externalBankApi.inquire(transfer.transactionId())) {
                    case COMPLETED -> InterbankTransferOutcome.SUCCEEDED;
                    case REJECTED -> InterbankTransferOutcome.FAILED;
                    case NOT_FOUND ->
                        now.isAfter(transfer.requestedAt().plus(recoveryProperties.notFoundFinalAfter()))
                                ? InterbankTransferOutcome.FAILED
                                : InterbankTransferOutcome.UNKNOWN;
                    case UNKNOWN -> InterbankTransferOutcome.UNKNOWN;
                };
        if (outcome != InterbankTransferOutcome.UNKNOWN) {
            accountApi.completeInterbankTransfer(transfer.transactionId(), outcome);
            return;
        }
        if (now.isAfter(transfer.requestedAt().plus(recoveryProperties.manualReviewAfter()))) {
            if (accountApi.markInterbankTransferForReview(transfer.transactionId())) {
                log.error("interbank transfer needs manual review requestId={}", transfer.transactionId());
                errorReporter.reportInterbankManualReview();
            }
            return;
        }
        // 이미 UNKNOWN 이면 바꿀 게 없다. 매 분 잠금 트랜잭션을 돌지 않는다
        if (transfer.status() == InterbankTransferStatus.PENDING) {
            accountApi.completeInterbankTransfer(transfer.transactionId(), InterbankTransferOutcome.UNKNOWN);
        }
    }
}
```

```java
package com.pocketbank.transfer;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// minAge: 요청한 지 이만큼 지난 송금만 조회한다. 응답을 기다리는 중인 요청과 겹치지 않게 한다
// notFoundFinalAfter: 상대 은행 처리 마감(요청 시각 + 10분) + 시계 차이 여유. 이 뒤의 "요청 없음"만 실패로 확정한다
// manualReviewAfter: 이 시간이 지나도 결과를 모르면 사람이 확인한다(보류 유지)
// 함정: 인스턴스가 여럿이면 requestedAt 과 지금을 다른 서버 시계로 읽는다. 시계 차이 여유가 서버 간 차이까지 덮어야 한다
@ConfigurationProperties(prefix = "pocketbank.interbank-recovery")
record InterbankRecoveryProperties(Duration minAge, Duration notFoundFinalAfter, Duration manualReviewAfter) {

    // 상대 은행 처리 마감. 이보다 짧게 잡으면 상대가 아직 처리할 수 있는 송금을 실패로 닫아 돈이 두 번 나간다
    static final Duration BANK_PROCESSING_CUTOFF = Duration.ofMinutes(10);

    // 잘못된 값은 첫 조회가 아니라 앱 시작 때 실패한다
    InterbankRecoveryProperties {
        if (minAge == null || notFoundFinalAfter == null || manualReviewAfter == null) {
            throw new IllegalArgumentException("pocketbank.interbank-recovery.* must be set");
        }
        if (notFoundFinalAfter.compareTo(BANK_PROCESSING_CUTOFF) <= 0) {
            throw new IllegalArgumentException("not-found-final-after must be longer than the bank cutoff (10m)");
        }
        if (manualReviewAfter.compareTo(notFoundFinalAfter) <= 0) {
            throw new IllegalArgumentException("manual-review-after must be longer than not-found-final-after");
        }
    }
}
```

```java
package com.pocketbank.transfer;

import com.pocketbank.account.AccountApi;
import com.pocketbank.account.OpenInterbankTransfer;
import com.pocketbank.shared.ErrorReporter;
import java.time.Clock;
import java.time.Instant;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

// 끝나지 않은 타행 송금(PENDING·UNKNOWN·MANUAL_REVIEW)을 상대 은행에 조회해 닫는다
// 앱이 결과 반영 전에 죽어 남은 PENDING 도 여기서 닫힌다
// 함정: 인스턴스가 둘이면 같은 송금을 두 번 조회한다. 결과 반영은 송금 건 잠금으로 한 번만 되지만 조회가 겹친다(ShedLock 으로 막는다)
@Component
class InterbankTransferRecoveryJob {

    private static final Logger log = LoggerFactory.getLogger(InterbankTransferRecoveryJob.class);

    private final AccountApi accountApi;
    private final InterbankTransferFlow flow;
    private final InterbankRecoveryProperties properties;
    private final ErrorReporter errorReporter;
    private final Clock clock;

    InterbankTransferRecoveryJob(
            AccountApi accountApi,
            InterbankTransferFlow flow,
            InterbankRecoveryProperties properties,
            ErrorReporter errorReporter,
            Clock clock) {
        this.accountApi = accountApi;
        this.flow = flow;
        this.properties = properties;
        this.errorReporter = errorReporter;
        this.clock = clock;
    }

    // 한 건이 실패해도 나머지는 조회한다
    @Scheduled(cron = "${pocketbank.interbank-recovery.cron}", zone = "Asia/Seoul")
    void recover() {
        Instant requestedBefore = Instant.now(clock).minus(properties.minAge());
        for (OpenInterbankTransfer transfer : accountApi.openInterbankTransfers(requestedBefore)) {
            try {
                flow.resolve(transfer);
            } catch (RuntimeException e) {
                log.error("interbank recovery failed requestId={}", transfer.transactionId(), e);
                errorReporter.reportUnexpected(e);
            }
        }
    }
}
```

### 계정계: 미완료 송금 조회, 수동 확인 전이

- 결과를 기다리는 송금과 수동 확인 송금을 따로 100건씩 가져온다. 한 목록이면 상대 장애 때 쌓인 수동 확인 100건이 자리를 차지해 새 송금이 영영 조회되지 않는다(리뷰 MUST FIX, 테스트로 재현)
- `markUnknown`은 PENDING에서만 바꾼다. 수동 확인으로 넘긴 송금이 UNKNOWN으로 되돌아가지 않는다
- `markManualReview`는 처음 넘길 때만 true라 알림이 한 번만 간다
- 한도는 FAILED가 아닌 송금을 세므로 MANUAL_REVIEW도 들어간다(돈이 나갔을 수 있다). 보류 대사도 MANUAL_REVIEW를 보류로 센다

```java
    // 요청한 지 시간이 지났는데 끝나지 않은 송금. 결과를 기다리는 것과 수동 확인을 따로 오래된 순 100건씩
    // 함정: 한 목록으로 오래된 순만 고르면 상대 장애 때 쌓인 수동 확인 100건이 자리를 차지해 새 송금이 영영 조회되지 않는다
    @Transactional(readOnly = true)
    public List<OpenInterbankTransfer> findOpenInterbankTransfers(Instant requestedBefore) {
        return Stream.of(AWAITING, MANUAL_REVIEW)
                .flatMap(statuses ->
                        interbankTransferRepository
                                .findTop100ByStatusInAndRequestedAtBeforeOrderByRequestedAt(statuses, requestedBefore)
                                .stream())
                .map(t -> new OpenInterbankTransfer(t.getPublicId(), t.getStatus(), t.getRequestedAt()))
                .toList();
    }

    // 조회해도 결과를 몰라 사람이 확인하게 넘긴다. 보류는 그대로다. 처음 넘겼을 때만 true(이미 끝났거나 넘긴 송금이면 false)
    @Transactional
    public boolean markInterbankTransferForReview(UUID transactionId) {
        InterbankTransferEntity transfer = interbankTransferRepository
                .findForUpdateByPublicId(transactionId)
                .orElseThrow(() -> new BusinessException(ErrorCode.TRANSACTION_NOT_FOUND));
        return transfer.markManualReview();
    }
```

```java
    // 이미 수동 확인으로 넘긴 송금은 되돌리지 않는다
    void markUnknown() {
        if (status == InterbankTransferStatus.PENDING) {
            this.status = InterbankTransferStatus.UNKNOWN;
        }
    }

    // 처음 넘길 때만 true. 알림을 한 번만 보낸다. 끝난 송금은 넘기지 않는다
    boolean markManualReview() {
        if (isCompleted() || status == InterbankTransferStatus.MANUAL_REVIEW) {
            return false;
        }
        this.status = InterbankTransferStatus.MANUAL_REVIEW;
        return true;
    }
```

그 밖에: `InterbankTransferStatus.MANUAL_REVIEW`, `OpenInterbankTransfer`(새 public 타입), `AccountApi.openInterbankTransfers`·`markInterbankTransferForReview`, `InterbankTransferRepository.findTop100ByStatusInAndRequestedAtBeforeOrderByRequestedAt`, `LedgerReconciliation`(IN 목록에 MANUAL_REVIEW), API 상태 값 `MANUAL_REVIEW`(202), `ErrorReporter.reportInterbankManualReview`, `application.yml`(`pocketbank.interbank-recovery.*`, 예약 작업 스레드 4개), 테스트 설정에서 복구 작업 끔

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `InterbankTransferFlowTest` | 조회 완료면 확정, 거절이면 해제, 처리 마감 전 요청 없음은 보류 유지, 마감 뒤 요청 없음은 실패, 30분 지나면 수동 확인 + 알림 한 번, 수동 확인 중 결과가 나오면 닫음, 결과 반영 전 멈춘 PENDING도 조회로 닫음 |
| `InterbankTransferServiceTest` | 미완료 송금만 오래된 순, 수동 확인 100건 넘게 쌓여도 새 송금 조회, 끝난 송금은 수동 확인 안 됨·두 번 알림 없음·UNKNOWN으로 안 돌아감 |
| `InterbankTransferRecoveryJobTest` (새) | 한 건 실패해도 나머지 조회 + 알림, 1분 지난 송금만 |
| `InterbankRecoveryPropertiesTest` (새) | 처리 마감보다 짧은 확정 시간·순서가 뒤집힌 값·빠진 값은 앱 시작 실패 |
| `ExternalBankApiTest` | 송금 본문에 `requestedAt`, 조회 완료·거절·규격 404·본문 없는 404·지연·5xx·연결 실패 |
| `AccountResponseMappingTest` | API 상태 값 `MANUAL_REVIEW` |
| 테스트 `application.properties` | 복구 작업 끔(테스트가 만든 미완료 송금을 실제 작업이 조회하지 않게) |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 542개 통과
- 재현 → 수정: 수동 확인 100건 + 새 PENDING → 새 송금이 조회 대상에 없음(실패) → 목록 분리 뒤 통과
- 돌연변이(모두 잡힘, 되돌림)

  | 바꾼 것 | 잡은 테스트 |
  |---|---|
  | 요청 없음을 늘 실패로 | 처리 마감 전 요청 없음 테스트 |
  | 요청 없음을 늘 모름으로 | 처리 마감 뒤 요청 없음 테스트 |
  | 수동 확인 중복 검사 제거 | 알림 한 번 테스트 2개 |
  | `markUnknown`이 늘 UNKNOWN으로 | 수동 확인 되돌림 테스트 |
  | 조회 대상에서 MANUAL_REVIEW 제외 | 미완료 송금 조회 테스트 |
  | 작업의 건별 예외 처리 제거 | 한 건 실패 테스트 |

- 서브 에이전트 리뷰
  - MUST FIX 1: 수동 확인이 조회 자리를 차지 → 반영(위)
  - SHOULD IMPROVE 5: 404 판정을 규격 본문으로, 예약 작업 스레드 4개, 주석이 동작과 다름(멱등 재요청은 상태만 돌려준다), 설정값 시작 검사, MANUAL_REVIEW 설명을 엔티티 한 곳으로 → 모두 반영
  - 지울 수 있는 것: `OpenInterbankTransfer.status`가 안 쓰였다 → PENDING일 때만 UNKNOWN 반영을 부르도록 실제로 써서 매 분 잠금 트랜잭션을 줄였다. `markManualReview`가 끝난 송금을 스스로 막아 서비스의 검사를 지웠다
  - ALTERNATIVE: 부분 인덱스가 바인드 파라미터에서 쓰이는지 `EXPLAIN` 확인 안 함, V23·V24 합치기(둘 다 미적용이지만 그대로 둔다)
  - DEFER: 수동 확인을 사람이 닫는 운영 API·감사 기록, ShedLock, 조회 백오프(`next_inquiry_at`), 보류 대사 범위 축소, DB 장애 때 건마다 Sentry

## 남은 작업

- 다음 기능: 로컬 가짜 은행 앱(위 규격, Gradle 하위 프로젝트 + docker compose)
- 15 반환 보상(확정 뒤 상대 은행이 돌려보낸 돈 → 역분개)
- 위 DEFER
