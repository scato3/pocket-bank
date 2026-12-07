# 레슨 11c · ②-d-3 중복 방어 정리: 계정계 도메인

- 범위: 계좌 엔티티·계좌번호·거래 내역 조회에서 앞단이나 DB가 이미 막는 검사를 지운다(R8, R10, R14, R15)
- 상태: 푸시
- 남긴 것: R9 예금주 null 검사. ②-d-2에서 "금액 규칙(null 포함)은 엔티티 한 곳"으로 정한 것과 같은 구조다. 지우면 계정계 API에 null이 들어올 때 업무 오류(400)가 아니라 500이 된다

---

## 지운 것과 이미 막는 곳

| 지운 검사 | 이미 막는 곳 |
|---|---|
| `AccountEntity.open()`: 개설 시각·계좌번호 null (R8) | 호출하는 곳은 `AccountService.open` 하나이고 `Instant.now(clock)`, `AccountNumber.format(...)`을 넘긴다. 계좌번호는 DB NOT NULL도 있다 |
| `TransactionHistoryQuery.findPage()`: 쪽 크기 1~100 (R10) | 호출 경로는 컨트롤러 하나이고 `@Min(1) @Max(MAX_SIZE)`가 400으로 거른다 |
| `AccountNumber.format()`: 일련번호 범위 (R14) | 일련번호는 DB 시퀀스(V2: `START WITH 1`, `MAXVALUE 9999999999`, `NO CYCLE`)에서만 온다. 끝까지 쓰면 DB가 오류를 낸다 |
| 거래 내역의 `canceledTypeOf()` `case null` (R15) | 역분개 전표에는 원전표 id가 반드시 있고(CHECK `ck_journal_entries_reversal_of`) 그 원전표가 실제로 있다(FK). 그래도 null이 오면 switch가 NPE를 던져 조용히 틀리지 않는다 |

## 운영 코드 diff

```diff
# account/domain/AccountEntity.java
@@ -14,7 +14,6 @@ import jakarta.persistence.Table;
 import java.math.BigDecimal;
 import java.time.Instant;
 import java.time.temporal.ChronoUnit;
-import java.util.Objects;
 
 // 계좌 엔티티. setter 없이 open() 으로만 만들고 잔액·상태는 도메인 메서드로만 바꾼다
 @Entity
@@ -49,9 +48,8 @@ class AccountEntity {
     protected AccountEntity() {}
 
     static AccountEntity open(String accountNumber, String ownerName, Instant openedAt) {
-        Objects.requireNonNull(openedAt, "openedAt");
         AccountEntity account = new AccountEntity();
-        account.accountNumber = Objects.requireNonNull(accountNumber, "accountNumber");
+        account.accountNumber = accountNumber;
         account.ownerName = normalizeOwnerName(ownerName);
         account.balance = BigDecimal.ZERO;
         account.status = AccountStatus.ACTIVE;
# account/domain/AccountNumber.java
@@ -11,9 +11,6 @@ final class AccountNumber {
     private AccountNumber() {}
 
     static String format(long sequence) {
-        if (sequence < 1 || sequence > MAX_SEQUENCE) {
-            throw new IllegalArgumentException("account sequence out of range: " + sequence);
-        }
         // Locale.ROOT 가 없으면 서버 언어가 페르시아어일 때 "100-۰۰۰۰۰۰۰۰۰۷" 처럼 다른 숫자 문자가 나온다
         return String.format(Locale.ROOT, "%s-%010d", BRANCH_CODE, sequence);
     }
# account/domain/TransactionHistoryQuery.java
@@ -34,9 +34,6 @@ public class TransactionHistoryQuery {
     // cursor 가 null 이면 최근 거래부터. 한 줄 더 읽어 다음 쪽이 있는지 안다
     @Transactional(readOnly = true)
     public TransactionPage findPage(String accountNumber, Long cursor, int size) {
-        if (size < 1 || size > TransactionPage.MAX_SIZE) {
-            throw new IllegalArgumentException("size must be between 1 and " + TransactionPage.MAX_SIZE);
-        }
         // 읽기만 하므로 락 없이 찾는다
         long accountId = accountRepository
                 .findByAccountNumber(accountNumber)
@@ -104,8 +101,6 @@ public class TransactionHistoryQuery {
                         ? TransactionPage.Type.TRANSFER_OUT_CANCELED
                         : TransactionPage.Type.TRANSFER_IN_CANCELED;
             case REVERSAL -> throw new IllegalStateException("reversal must not point to a reversal");
-            // 원거래가 없으면 DB 제약(fk_journal_entries_reversal_of)을 어긴 데이터다
-            case null -> throw new IllegalStateException("reversal must point to its original entry");
         };
     }
 }
# account/TransactionPage.java
@@ -9,7 +9,7 @@ import java.util.UUID;
 // nextCursor 는 원장 줄 id(내부 id)다. 그대로 밖에 내보내지 않는다(채널계가 암호화)
 public record TransactionPage(List<Item> items, Long nextCursor) {
 
-    // 쪽 크기 상한. 채널계 요청 검증(@Max)과 계정계 검사가 같은 값을 쓴다
+    // 쪽 크기 상한. 범위는 채널계 요청 검증(@Min·@Max)만 거른다. 계정계는 다시 보지 않는다
     public static final int MAX_SIZE = 100;
 
     public TransactionPage {
# channel/api/AccountController.java
@@ -103,7 +103,6 @@ class AccountController {
                 accountApi.cancel(new IdempotencyKey(idempotencyKey), accountNumber, transactionId)));
     }
 
-    // size 를 여기서 거르지 않으면 계정계 검사(IllegalArgumentException)가 500 으로 나간다
     @GetMapping("/{accountNumber}/transactions")
     ApiResponse<TransactionsResponse> transactions(
             @PathVariable @ValidAccountNumber String accountNumber,
```

- `TransactionPage.MAX_SIZE` 주석: 범위를 채널계만 거른다는 사실을 이 한 곳에 적고, 컨트롤러의 옛 주석("계정계 검사가 500으로 나간다")은 지웠다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountEntityTest` | 계좌번호 null·개설 시각 null 테스트 지움 |
| `AccountNumberTest` | 범위 밖 일련번호 거부 테스트 지움 |
| `TransactionHistoryQueryTest` | 쪽 크기 범위 테스트 지움(컨트롤러 테스트 `쪽_크기가_1에서_100_사이가_아니면_400_INVALID_REQUEST를_돌려준다`가 남는다) |
| `AccountControllerErrorTest` | "예상 못 한 `IllegalArgumentException`은 500" 테스트가 지운 범위 검사의 메시지를 예로 들던 것을 중립적인 메시지로 바꿈. 응답에 메시지가 새지 않는다는 단언도 새 메시지로 |

## 확인

| 확인 | 결과 |
|---|---|
| 변이: 컨트롤러의 `@Min(1) @Max(MAX_SIZE)`를 뺌 | 쪽 크기 0·-1·101 케이스 3개 실패(0과 101은 200, -1은 500). 원래대로 되돌림. 이제 이 검증이 유일한 가드이고 테스트가 지킨다 |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 474개 통과(지운 테스트 4개만큼 줄어듦)
- 서브 에이전트 리뷰(읽기 전용)
  - MUST FIX(반영): `TransactionPage.MAX_SIZE` 주석이 지운 계정계 검사를 아직 사실처럼 적고 있었다
  - SHOULD IMPROVE(반영): `AccountControllerErrorTest`가 지운 범위 검사를 "실제로 일어날 수 있는 버그"의 예로 들고 있었다
  - ALTERNATIVE: `AccountNumber.MAX_SEQUENCE`는 이제 테스트만 쓴다. V2 시퀀스와 계좌번호 자릿수를 잇는 기준값이라 운영 코드에 둔다
  - DEFER: 컨트롤러 말고 다른 호출자(배치·다른 모듈)가 `AccountApi.transactions`를 부르게 되면 그 입구에서 쪽 크기를 거른다
  - KEEP
    - `requireCanSend()`의 `case null`: enum switch 문은 `case null`이 있어야 컴파일러가 모든 상수를 다뤘는지 검사한다(JLS 14.11.2). 상태 값이 늘 때 빠뜨림을 컴파일 오류로 잡는 장치다
    - `canceledTypeOf()`의 `case REVERSAL -> throw`: switch 식은 모든 상수를 다뤄야 컴파일된다
    - 예금주 이름 검사 전체(R9 포함): 이름 규칙이 사는 곳이다

## 바뀐 파일

- `src/main/java/com/pocketbank/account/domain/AccountEntity.java`
- `src/main/java/com/pocketbank/account/domain/AccountNumber.java`
- `src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java`
- `src/main/java/com/pocketbank/account/TransactionPage.java`, `src/main/java/com/pocketbank/channel/api/AccountController.java` (주석만)
- `src/test/java/com/pocketbank/account/domain/AccountEntityTest.java`, `AccountNumberTest.java`, `TransactionHistoryQueryTest.java`
- `src/test/java/com/pocketbank/channel/api/AccountControllerErrorTest.java`
- `docs/changes/11c-closing-2d-3.md`, `ROADMAP.md`

## 남은 작업

- ②-d-4 결과 타입·멱등 저장: `TransactionResult` null 검사(R12), 결과 없는 멱등 기록(R13), `TransactionPage` 방어 복사(R16), 업무 규칙과 겹치는 복잡한 CHECK 개별 검토
- ③ 마감 로직
