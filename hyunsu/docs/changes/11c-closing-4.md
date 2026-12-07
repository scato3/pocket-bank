# 레슨 11c · ④ 취소 기간을 회계일 기준으로

- 범위: 취소할 수 있는 기간을 "거래한 한국 날짜"에서 "원전표의 회계일 = 현재 영업일"로 바꾼다. 마감된 날의 거래는 취소하지 못한다
- 상태: 푸시
- 11b에서 미뤄 둔 것("취소 기간을 회계일 기준으로")을 처리한다

---

## 왜 바꾸나

한국 날짜로 보면 마감과 어긋나는 경우가 둘 있다.

| 상황 | 한국 날짜 기준(전) | 회계일 기준(후) |
|---|---|---|
| 토요일 입금(회계일 월요일)을 일요일에 취소 | 날짜가 달라 거부. 그 회계일은 아직 마감 전인데 막힌다 | 취소된다 |
| 자정 직후 전환 작업이 돌았는데(최대 10분 늦음) 같은 한국 날짜에 취소 | 통과. 원전표 회계일은 이미 마감됐고 역분개는 다음 영업일에 들어간다 | 거부 |

회계일 기준이면 원전표와 역분개가 늘 같은 영업일에 들어가, 마감한 날의 장부에 손댈 일이 없다.

## 운영 코드

### AccountService.java

영업일 공유 잠금을 계좌 잠금 바로 뒤로 당겨, 그 값으로 기간을 보고 역분개 회계일에도 쓴다. 잠금 순서는 다른 거래와 같은 "계좌 → 영업일"이다. 영업일을 계좌보다 먼저 잡으면, 계좌를 기다리는 동안 공유 잠금을 쥐고 있어 대기 중인 전환을 사이에 두고 데드락이 난다. 전환은 이 공유 잠금이 풀릴 때까지 기다리므로, 확인한 영업일이 역분개를 쓰기 전에 마감되지 않는다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index 98b2352..b4818b2 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -170,8 +170,8 @@ public class AccountService {
         return toTransactionResult(entry, null, sender);
     }
 
-    // 거래 취소: 한국 날짜로 당일만, 전액. 이체는 보낸 계좌만 취소한다
-    // 잠금 순서: 원전표 → 관련 계좌(계좌번호 순서). 동시 취소는 원전표 잠금에서 줄을 서고 뒤 요청은 REVERSED 로 거부된다
+    // 거래 취소: 거래한 영업일(회계일)에만, 전액. 이체는 보낸 계좌만 취소한다
+    // 잠금 순서: 원전표 → 관련 계좌(계좌번호 순서) → 영업일. 동시 취소는 원전표 잠금에서 줄을 서고 뒤 요청은 REVERSED 로 거부된다
     private TransactionResult performCancel(String accountNumber, UUID transactionNumber) {
         JournalEntryEntity original = journalEntryRepository
                 .findForUpdateByPublicId(transactionNumber)
@@ -190,9 +190,10 @@ public class AccountService {
         for (String number : customerLines.keySet()) { // 계좌번호 순서로 잠근다(데드락 방지)
             accounts.put(number, lockAccount(number));
         }
-        // 계좌를 잠근 뒤 읽은 시각으로 기간을 보고 역분개 전표에도 쓴다. 락을 기다리는 사이 한국 자정을 넘기면 거부된다
-        Instant postedAt = Instant.now(clock);
-        requireSameBankDay(original.getPostedAt(), postedAt);
+        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
+        if (!original.getAccountingDate().equals(accountingDate)) {
+            throw new BusinessException(ErrorCode.CANCEL_PERIOD_EXPIRED);
+        }
         // 원거래의 대변 줄 계좌는 내보내고 차변 줄 계좌는 돌려받는다. 출금·입금과 같은 상태·잔액 규칙을 탄다
         for (Map.Entry<String, JournalLineEntity> entry : customerLines.entrySet()) {
             if (entry.getValue().getSide() == Side.CREDIT) {
@@ -205,8 +206,7 @@ public class AccountService {
                 accounts.get(entry.getKey()).deposit(entry.getValue().getAmount());
             }
         }
-        LocalDate accountingDate = businessCalendar.lockCurrentBusinessDate();
-        JournalEntryEntity reversal = journalEntryRepository.save(original.reverse(postedAt, accountingDate));
+        JournalEntryEntity reversal = journalEntryRepository.save(original.reverse(Instant.now(clock), accountingDate));
         return toTransactionResult(reversal, original.getPublicId(), accounts.get(accountNumber));
     }
 
@@ -237,13 +237,6 @@ public class AccountService {
         }
     }
 
-    private static void requireSameBankDay(Instant originalPostedAt, Instant now) {
-        if (!LocalDate.ofInstant(originalPostedAt, DailyTransferLimit.BANK_ZONE)
-                .equals(LocalDate.ofInstant(now, DailyTransferLimit.BANK_ZONE))) {
-            throw new BusinessException(ErrorCode.CANCEL_PERIOD_EXPIRED);
-        }
-    }
-
     // 상태 변경도 계좌 행 락을 잡는다. Hibernate 는 모든 컬럼을 UPDATE 해, 락 없이 읽으면 해지가 동시 입금을
     // 옛 잔액(0)으로 덮어써 입금이 사라진다
     @Transactional
```

### BusinessCalendar.java

부르는 위치를 "전표 직전"에서 "계좌 잠금이 모두 끝난 뒤"로 고쳤다. 취소는 기간 검사 때문에 잔액 검사보다 먼저 부른다. 앞에서 부를 때의 위험도 대기 시간에서 데드락으로 바로 적었다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
index 6e4df6f..9eebfbe 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/BusinessCalendar.java
@@ -19,7 +19,7 @@ class BusinessCalendar {
     // 전표의 회계일. 호출한 트랜잭션이 끝날 때까지 공유 잠금을 쥔다
     // 함정: 잠금 없이 읽으면 자정 직전에 읽은 거래가 전환 뒤에 커밋돼, 이미 넘어간 영업일 장부에 늦게 들어간다
     // 공유 잠금끼리는 막지 않아 거래끼리는 줄 서지 않고, 전환 UPDATE 만 진행 중인 거래를 기다린다
-    // 전표를 만들기 직전, 잠금·검사가 끝난 뒤에 부른다. 앞에서 부르면 계좌 잠금을 기다리는 동안에도 쥐어 전환이 더 기다린다
+    // 계좌 잠금이 모두 끝난 뒤에 부른다. 앞에서 부르면 계좌 잠금을 기다리는 동안 쥐고 있어, 대기 중인 전환을 사이에 두고 데드락이 난다
     LocalDate lockCurrentBusinessDate() {
         return jdbcClient
                 .sql("SELECT business_date FROM business_day FOR SHARE")
```

### ErrorCode.java · DailyTransferLimit.java · JournalEntryEntity.java

메시지를 "거래한 영업일에만"으로 바꾸고, 옛 규칙("한국 날짜로 당일", "역분개는 취소한 날의 영업일")을 적은 주석 세 개를 지웠다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index 2e21337..5e17059 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -31,8 +31,7 @@ public enum ErrorCode {
     // 거래 취소. 422 인 이유는 INVALID_STATUS_TRANSITION 과 같다
     TRANSACTION_ALREADY_CANCELED(HttpStatus.UNPROCESSABLE_CONTENT, "이미 취소된 거래입니다"),
     TRANSACTION_NOT_CANCELABLE(HttpStatus.UNPROCESSABLE_CONTENT, "취소할 수 없는 거래입니다"),
-    // 한국 날짜로 거래한 날만 취소할 수 있다
-    CANCEL_PERIOD_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "거래한 날에만 취소할 수 있습니다"),
+    CANCEL_PERIOD_EXPIRED(HttpStatus.UNPROCESSABLE_CONTENT, "거래한 영업일에만 취소할 수 있습니다"),
     // 이체 취소가 받은 계좌 때문에(잔액 부족, 정지·해지) 거부됐다. 이유를 나누지 않는다. 상대 계좌의 잔액·상태가 새어 나간다
     TRANSFER_CANCEL_REJECTED_BY_RECEIVER(HttpStatus.UNPROCESSABLE_CONTENT, "받은 계좌 사정으로 이체를 취소할 수 없습니다"),
     // 같은 멱등키로 내용(계좌·금액 등)이 다른 요청이 왔다. 앞 결과를 돌려주면 클라이언트는 이 요청이 처리된 줄 안다
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
index 094045e..0206438 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/DailyTransferLimit.java
@@ -22,7 +22,6 @@ import org.springframework.stereotype.Component;
 @EnableConfigurationProperties(TransferLimitProperties.class)
 class DailyTransferLimit {
 
-    // 은행 업무 날짜(한국). 거래 취소 기간(당일)도 이 날짜로 본다
     static final ZoneId BANK_ZONE = ZoneId.of("Asia/Seoul");
     private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
     private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
index 74b3c16..ef5102c 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/JournalEntryEntity.java
@@ -136,7 +136,6 @@ class JournalEntryEntity {
 
     // 이 전표를 취소됨으로 바꾸고 차대를 뒤집은 역분개 전표(전액)를 돌려준다
     // 호출하는 쪽이 원전표를 잠그고 requireReversible() 을 먼저 부른다. 놓치면 커밋 때 DB 제약(reversal_of UNIQUE, 역분개 재취소 CHECK)에 걸린다
-    // 역분개는 취소한 날의 영업일 장부에 들어간다(원거래의 회계일이 아니다)
     JournalEntryEntity reverse(Instant postedAt, LocalDate accountingDate) {
         List<Line> reversed = lines.stream()
                 .map(line -> new Line(
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountCancelTest` | `한국_날짜가_바뀌면_취소할_수_없다` → `영업일이_바뀌면_한국_날짜가_같아도_취소할_수_없다`(영업일만 하루 넘긴다) |
| `AccountCancelTest` | `UTC_날짜가_달라도_한국_날짜가_같으면_취소된다` → `한국_날짜가_바뀌어도_영업일이_같으면_취소된다`(시계만 한국 자정을 넘긴다) |
| `AccountCancelTest` | `역분개_전표는_취소한_때의_영업일을_회계일로_받고…` → `역분개_전표는_원전표와_같은_영업일에_들어간다`. 이제 두 날짜가 다를 수 없다 |
| `AccountCancelTest` | 헬퍼 `moveBusinessDateToNextDay()` 추가, 클래스 주석을 영업일 기준으로 |
| `DailyClosingTest` | `취소한_날에는_역분개가_그날_변동으로_들어간다`(다음 날 취소) → `같은_날_취소한_거래는_원거래와_역분개가_그날_차변과_대변에_모두_들어간다` |

## 검증

- 재현: 새 테스트 2개가 바꾸기 전 코드에서 실패했다
  - 영업일이 바뀐 경우: 예외가 나지 않음(취소됨)
  - 한국 날짜만 바뀐 경우: `CANCEL_PERIOD_EXPIRED`
- 수정 뒤 통과
- 돌연변이: 회계일 비교를 `if (false)`로 바꾸면 `영업일이_바뀌면_한국_날짜가_같아도_취소할_수_없다`가 실패한다. 되돌렸다
- `./gradlew check` 종료 코드 0, 테스트 486개 통과
- 서브 에이전트 검토
  - MUST FIX 1: `ErrorCode`의 옛 규칙 주석 → 지움
  - SHOULD IMPROVE 6: 옛 규칙 주석(`JournalEntryEntity`, `DailyTransferLimit`), `BusinessCalendar` 부르는 위치 주석, `AccountService` 인라인 주석 중복, 테스트 주석 두 곳, 문서 → 모두 반영
  - ALTERNATIVE: 기간 검사를 엔티티(`requireCancelableOn(date)`)로 옮기기. 서비스 한 줄로 충분해 그대로 둔다
  - DEFER: 취소 경로 전용 전환 경쟁 테스트(같은 잠금은 `BusinessCalendarTest`가 입금으로 본다), 이체 한도는 한국 날짜·취소는 회계일로 "하루"가 둘인 것
  - KEEP: 잠금 순환 없음, 역분개가 마감된 날에 들어갈 수 없음

## 바뀐 파일

- 운영: `AccountService.java`, `BusinessCalendar.java`(주석), `ErrorCode.java`, `DailyTransferLimit.java`(주석), `JournalEntryEntity.java`(주석)
- 테스트: `AccountCancelTest.java`, `DailyClosingTest.java`
- 문서: `docs/changes/11c-closing-4.md`, `ROADMAP.md`

## 남은 작업

- 11c 레슨 정리 문서 `11c-closing.md`
- 미뤄 둔 것: 이체 한도의 "하루"를 회계일로 셀지, 취소·전환 경쟁 테스트, 회계일 인덱스, 마감 결과 대사, 여러 인스턴스

## 작업 규칙·계획 변경 (사용자 결정)

- CLAUDE.md
  - 기능 하나를 완결 단위로 만든다. 코드 파일 2~3개 제한은 지운다
  - 사소한 결정은 직접 하고, 아키텍처·금융 업무 정책에 영향을 주는 것만 묻는다
  - 정합성·트랜잭션·멱등성·동시성·장애 복구 핵심 테스트는 유지한다. 단순 DTO·주석·사소한 방어 코드는 돌연변이와 반복 리뷰를 생략한다
  - 실제 문제가 없으면 리팩터링하지 않고, 기술은 실제 문제를 구현하며 들인다
  - 보고서는 기능 단위로 쓴다
- ROADMAP: "11c 뒤 진행 순서"를 추가했다
  1. 11c 마무리
  2. 지급 보류 + 가짜 외부 은행 HTTP 타행 송금
  3. MSA 분리와 서비스별 DB 소유권
  4. ShedLock
  5. Resilience4j
  6. Outbox·Kafka
  7. Redisson
  8. Spring Batch 정산 파일 대사
  9. FEP·공동망
