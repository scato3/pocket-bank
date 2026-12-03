# 11. 대사(reconciliation) (완료)

- 커밋: `34c1a9f`(①), ②는 커밋 전
- 검증: `./gradlew check` 종료 코드 0, 테스트 471개 통과
- 테스트 코드는 이 문서에 싣지 않는다. 묶음별 diff는 `11-reconciliation-1.md`, `11-reconciliation-2.md`
- 탐지 쿼리(`LedgerReconciliation`) 자체는 레슨 3a-④에서 만들었다. 이 레슨은 그것을 **정해진 때에 돌리고, 알리는** 부분이다

---

## 1. 한눈에 보기

| 단계 | 변경 | 이유 (한 줄) |
|---|---|---|
| ① | 대사 결과를 계좌번호 → 내부 id(`findMismatchedAccountIds`) | 결과를 로그에 남기는데 계좌번호는 평문으로 남길 수 없고, 마스킹하면 운영자가 계좌를 못 찾는다 |
| ② | `ReconciliationJob` `@Scheduled` 매일 03:00 KST | 탐지 쿼리를 부르는 곳이 테스트뿐이었다 |
| ② | `ErrorReporter.reportLedgerMismatch` | Sentry에는 건수만, 고정 fingerprint로 한 이슈에 |
| ② | `SchedulingConfig` 스케줄러 오류 처리기 | 기본 처리기는 예약 작업 예외를 로그만 남기고 삼킨다 |

흐름:

```
03:00 KST  ReconciliationJob.run
  → LedgerReconciliation.findMismatchedAccountIds   (SQL 한 문장: 계좌 잔액 vs 원장 부호 합계)
  → 없으면 INFO "ledger reconciliation ok"
  → 있으면 ERROR 로그 "count=N accountIds=[…]" + Sentry "ledger balance mismatch"(mismatchCount=N)
  (쿼리가 예외 → SchedulingConfig 처리기 → ERROR 로그 + Sentry)
```

---

## 2. 실제 거래 예시

계좌 A에 원장상 1,000원이 입금돼 있다. 운영자가 장애 대응 중 `UPDATE accounts SET balance = 5000 …`을 잘못 실행했다. 원장에는 입금 전표가 없다. 고객 화면에는 5,000원이 보이고, 고객은 4,000원을 더 뺄 수 있다.

- **대사 작업이 없으면:** 탐지 쿼리는 있지만 아무도 부르지 않는다. 고객이 출금하고 나서야, 또는 월말 결산에서야 드러난다
- **있으면:** 다음 날 03:00에 Sentry 알림이 오고, 로그의 `accountIds=[A의 id]`로 계좌를 바로 찾는다

---

## 3. 파일별 변경

### 3-1. `LedgerReconciliation` — id로 돌려준다

```java
List<Long> findMismatchedAccountIds() {
    return jdbcClient.sql("""
            SELECT a.id FROM accounts a
              LEFT JOIN journal_lines l ON l.account_id = a.id AND l.ledger_account = 'CUSTOMER_DEPOSIT'
              ...
            HAVING a.balance <> COALESCE(SUM(...), 0)
            """).query(Long.class).list();
}
```

- 왜: 결과의 쓰임새가 "로그·알림"이다. 계좌번호를 들고 다니면 언젠가 로그에 찍힌다
- 안 하면: 로그에 계좌번호 평문(개인정보 유출), 또는 마스킹으로 조사 불가

### 3-2. `ReconciliationJob` — 매일 돌린다

```java
@Scheduled(cron = "${pocketbank.reconciliation.cron}", zone = "Asia/Seoul")
void run() {
    List<Long> accountIds = ledgerReconciliation.findMismatchedAccountIds();
    if (accountIds.isEmpty()) { log.info("ledger reconciliation ok"); return; }
    log.error("ledger balance mismatch count={} accountIds={}", accountIds.size(), accountIds);
    errorReporter.reportLedgerMismatch(accountIds.size());
}
```

- `zone = "Asia/Seoul"`: JVM은 UTC로 고정돼 있다. zone이 없으면 "03:00"이 한국 12:00이 된다
- cron은 설정값이다. `-`면 작업이 등록되지 않는다(테스트에서 이렇게 끈다)
- 스냅샷: 쿼리가 한 문장이라 PostgreSQL은 그 문장 시작 시점의 스냅샷으로 잔액과 원장을 같이 읽는다. 잔액 변경과 원장 기록은 한 트랜잭션에서 커밋되므로, 도는 중에 들어온 거래가 반쯤 보여 거짓 경보가 나지 않는다. 잔액과 원장을 **두 문장**으로 따로 읽으면 사이에 커밋된 거래 때문에 어긋나 보일 수 있다

### 3-3. `ErrorReporter.reportLedgerMismatch` — 건수만 알린다

```java
scopes.captureMessage("ledger balance mismatch", SentryLevel.ERROR, scope -> {
    scope.setTag("mismatchCount", String.valueOf(count));
    scope.setFingerprint(List.of("ledger-balance-mismatch"));
});
```

- 예외가 아니어도 돈 이상 징후는 Sentry로 보낸다(`ops-error-reporting`)
- fingerprint 고정: 메시지가 같아도 SDK 기본 묶음 기준이 바뀌면 이슈가 갈라진다. 고정하면 "대사 불일치" 한 이슈에 날마다 쌓여 추세가 보인다
- 계좌마다 이벤트를 보내지 않는다: 배포 버그로 수천 계좌가 어긋나면 이벤트가 폭주한다

### 3-4. `SchedulingConfig` — 예약 작업 실패도 알린다

```java
@Bean
ThreadPoolTaskSchedulerCustomizer reportScheduledTaskFailures(ErrorReporter errorReporter) {
    return scheduler -> scheduler.setErrorHandler(error -> {
        log.error("scheduled task failed", error);
        errorReporter.reportUnexpected(error);
    });
}
```

- Spring의 반복 작업 기본 처리기는 `LOG_AND_SUPPRESS`: 로그만 남기고 삼켜 다음 회차를 돌린다. HTTP 요청처럼 `GlobalExceptionHandler`를 지나지 않고, `sentry-logback`도 없어서 Sentry에 아무것도 안 간다
- 처리기도 예외를 다시 던지지 않아 cron 작업은 다음 날 다시 돈다

---

## 4. 재현 → 수정 기록

| 재현 | 수정 전 | 수정 후 |
|---|---|---|
| 테스트가 대사 결과를 id로 단언 | 메서드 없음(컴파일 실패) | 통과 |
| 잔액만 바꾼 계좌 → 작업 실행 → 건수 알림·로그 id | 작업 없음(컴파일 실패) | 통과 |
| 예약 작업이 예외를 던짐 → Sentry 이벤트 | 5초 안에 이벤트 없음(`ConditionTimeoutException`), 로그에 `LoggingErrorHandler` | 통과 |

---

## 5. 미뤄 둔 것

- 여러 인스턴스: 각자 돌아 알림이 중복된다 → ShedLock 등(배포가 늘 때)
- 앱이 03:00에 내려가 작업이 아예 안 돈 경우: 오류 처리기로는 못 잡는다 → Sentry Crons(`@SentryCheckIn`)
- 전체 스캔과 문장 상한 5초: 원장이 커지면 넘길 수 있다(측정 안 함). 넘기면 실패 알림으로 드러난다 → 11c 마감 잔액 기반 증분 대사, 또는 작업용 상한

---

## 6. 면접 예상 질문

**Q. 대사(reconciliation)란 무엇이고 왜 하나요?**
같은 사실을 두 곳에 기록할 때 두 기록이 맞는지 맞춰 보는 일입니다. 여기서는 계좌 잔액(빠른 조회용 요약)과 원장(모든 거래의 원본)입니다. 코드 버그, 운영자의 직접 SQL, 부분 장애로 둘이 어긋날 수 있는데, 어긋난 채 두면 고객이 없는 돈을 쓰거나 있는 돈을 못 씁니다. 원장이 진실이므로 잔액이 원장과 다르면 잔액이 틀린 것입니다.

**Q. 대사 중에 거래가 계속 들어오는데, 거짓 경보는 어떻게 막나요?**
잔액과 원장 합계를 SQL 한 문장으로 비교합니다. PostgreSQL은 READ COMMITTED에서도 한 문장 안에서는 시작 시점의 스냅샷을 씁니다. 입금은 잔액 변경과 원장 기록을 한 트랜잭션으로 커밋하니, 스냅샷에는 둘 다 보이거나 둘 다 안 보입니다. 두 문장으로 나눠 읽으면 그 사이 커밋된 거래 때문에 거짓 경보가 납니다. 두 문장이 꼭 필요하면 REPEATABLE READ 트랜잭션으로 같은 스냅샷을 씁니다.

**Q. 불일치를 찾으면 어떻게 알리나요? 왜 계좌번호를 보내지 않나요?**
Sentry에는 건수만, 어느 계좌인지는 로그에 내부 id로 남깁니다. Sentry와 로그는 여러 사람과 외부 시스템이 보므로 계좌번호 같은 개인정보를 평문으로 남기지 않습니다. 마스킹한 번호는 계좌를 특정하지 못해 조사에 쓸 수 없고, 내부 id는 개인정보가 아니면서 권한 있는 운영자가 DB에서 바로 찾을 수 있습니다.

**Q. `@Scheduled` 작업이 예외로 실패하면 어떻게 되나요?**
기본 처리기가 로그만 남기고 예외를 삼킵니다. HTTP 요청은 예외 처리기를 거쳐 Sentry로 가지만 예약 작업은 그 경로가 없습니다. 그래서 스케줄러에 오류 처리기를 걸어 Sentry로 보냅니다. 다만 앱이 내려가 작업이 아예 돌지 않은 경우는 이것으로 못 잡아서, 외부에서 "정해진 시각에 체크인이 왔나"를 보는 cron 모니터링(Sentry Crons 등)이 필요합니다.

**Q. 서버를 여러 대로 늘리면 무엇이 문제인가요?**
`@Scheduled`는 인스턴스마다 돌아서 같은 대사를 여러 번 하고 알림도 중복됩니다. ShedLock처럼 DB 잠금 행으로 한 인스턴스만 돌게 하거나, 작업을 별도 배치·외부 스케줄러(k8s CronJob)로 빼서 한 번만 실행합니다.
