# 레슨 8 · 전수 검토 개선 R1 — 계정계 운영 코드 정리 (+ R7 ROADMAP)

- 배경: 사용자가 `requireCanSend`의 "오류 코드를 돌려받고 호출부에서 다시 throw" 우회를 짚고, 레슨 1~8 코드 전체를 같은 눈으로 검토해 달라고 요청했다. 에이전트 5개가 영역을 나눠 읽기 전용으로 검토했고, 결과를 보고 사용자가 적용 기준을 정했다(아래)
- 범위: R1 계정계 운영 코드 4곳 + 테스트 1개, R7 ROADMAP(문서만)
- 상태: 커밋 전
- 코드 파일 5개(운영 4, 테스트 1). 한도를 넘은 이유: 모두 계정계 안의 동작을 바꾸지 않는 정리이고 파일마다 몇 줄이다. 영역별로 나누면 같은 검증을 네 번 돌리게 된다

---

## 전수 검토 요약 (에이전트 5개, 읽기 전용)

| 영역 | MUST FIX | 주요 SHOULD IMPROVE |
|---|---|---|
| 계정계 엔티티 | 없음 | `requireText`가 예외 생성 함수를 받는 불필요한 일반화, `AccountNumber.format` 서식 문자열 이어 붙이기 |
| 계정계 서비스·조회 | 없음 | 입금·출금이 `lockAccount`와 같은 코드를 다시 씀 |
| 채널계·공통 | 없음 | `CursorCodec` 불필요한 지역 변수, `json(…, new HttpHeaders(), …)` 반복, 계정계 enum이 API 응답에 그대로 나감 |
| 설정·빌드·스키마 | 없음 | 미사용 의존성, 기본값과 같은 설정, JaCoCo 설정 중복, 빈 `.gitkeep`. 원장 append-only를 DB가 강제하지 않음 |
| 테스트 | 없음 | 컨텍스트 10개(같은 Clock 설정을 클래스마다 둠), 헬퍼 중복, 정리 방식 세 가지, 호출 횟수 검사, 문자열 split 파라미터, auto-commit에 기대 우연히 통과하는 `@BeforeEach` |

**사용자가 정한 적용 기준(요약)**
- 모든 제안을 무조건 적용하지 않는다. 줄 수 감소가 아니라 가독성·안전성·유지보수성·테스트 신뢰성으로 판단한다
- 금융 업무 규칙은 바꾸지 않는다. 묶음은 논리적으로 독립되게 나눈다
- `requireText`는 `AccountNumber.format`의 보장을 먼저 확인하고 걷어 낸다. 고객 이름 검증 정책은 유지한다
- `CursorProperties`의 Base64·32바이트 검증과 시작 시 실패 정책은 유지하고, `Arrays.fill`이 보안 효과가 전혀 없다고 단정하지 않는다
- `@AutoConfigureTestDatabase` 제거 뒤 실제 PostgreSQL을 쓰는지 검증한다. 컨텍스트 통합은 전후 컨텍스트 수와 전체 시간을 측정한다
- 헬퍼 통합에 과도한 테스트 상속을 만들지 않는다. 호출 자체가 업무 규칙인 Mockito 검증은 유지한다
- 계정계 enum과 채널계 응답 enum을 분리하고 명시적 switch로 매핑한다. JSON 값은 유지한다
- 원장 append-only는 레슨 8a에서 트리거와 계정 권한 분리를 비교해 구현한다(R7)

**묶음 계획:** R1 계정계 운영 코드 → R2 채널계·공통 운영 코드 → R3 응답 enum 분리 → R4 설정·빌드 → R5 테스트 컨텍스트 → R6 테스트 헬퍼·신뢰성. R7은 이번에 ROADMAP으로 끝냈다

---

## R1 변경

### 1. `requireText` 일반화 제거 (`AccountEntity`)

- **문제:** 계좌번호와 예금주 이름을 한 함수로 검사하려고 "예외를 만드는 함수"를 인자로 받았다. 이름 쪽은 실패 이유 문자열을 받아 놓고 버렸고, 계좌번호는 서버가 만든 값인데 앞뒤 공백을 조용히 지우는 검사까지 받았다.
- **먼저 확인한 것:** `AccountEntity.open`을 부르는 운영 코드는 `AccountService.open` 하나이고, 항상 `AccountNumber.format` 결과를 넘긴다. `format`은 일련번호 범위(1~9,999,999,999)를 검사하고 `Locale.ROOT`로 `100-` + 10자리 숫자를 만든다. 가장 긴 번호도 컬럼 길이(20) 안에 들어가는 것을 `AccountNumberTest`가 확인한다. DB는 `VARCHAR(20) NOT NULL`·`UNIQUE`를 지킨다.
- **바꾼 것:** 계좌번호는 `Objects.requireNonNull`만. 이름은 `normalizeOwnerName`이 각 분기에서 바로 `BusinessException(INVALID_OWNER_NAME)`을 던진다. 이름 정책(유니코드 공백 제거 → 빈 값 → 숨은 문자 → 코드포인트 50자)과 순서는 그대로다(서브 에이전트가 분기별로 대조).
- `openedAt`도 같은 메서드 안에서 null 처리 방식을 맞춰 `Objects.requireNonNull`로 바꿨다(서브 에이전트 권고). 둘 다 서버 버그라 응답은 전과 같이 500이다.
- **대안:** 계좌번호를 값 객체(`record AccountNumber(String value)`)로 만들어 형식 보장을 타입으로 옮기는 방법. 이번 정리 범위를 넘어 보류했다.

### 2. 입금·출금도 `lockAccount` (`AccountService`)

이체에서 쓰는 `lockAccount`와 같은 "잠금 조회 + 없으면 `ACCOUNT_NOT_FOUND`" 코드를 입금·출금이 직접 다시 쓰고 있었다. 잠금 방식을 바꿀 때 세 곳을 고쳐야 했다.

### 3. `AccountNumber.format` 서식

`"100" + "-" + String.format("%0" + 10 + "d")`처럼 이어 붙여서 결과 모양이 코드에서 안 보였다. `"%s-%010d"` 한 문자열로 바꿨다. `Locale.ROOT`는 그대로 둔다. 기본 Locale을 따르는 `"%010d".formatted(...)`는 페르시아어 Locale에서 다른 숫자 문자를 만든다(검토 에이전트가 javac로 확인).

### 4. 대사 쿼리 `GROUP BY a.id` (`LedgerReconciliation`)

PostgreSQL은 기본 키로 묶으면 같은 테이블의 다른 컬럼을 SELECT·HAVING에 쓸 수 있다(함수 종속). `LedgerReconciliationTest`가 통과해 실제 동작을 확인했다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
index c7c8a36..529c668 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -14,7 +14,7 @@ import jakarta.persistence.Table;
 import java.math.BigDecimal;
 import java.time.Instant;
 import java.time.temporal.ChronoUnit;
-import java.util.function.Function;
+import java.util.Objects;
 
 // setter 는 두지 않는다. 계좌는 open() 으로만 만들고, 잔액은 이름 있는 도메인 메서드(deposit 등)로만 바꾼다
 @Entity
@@ -50,17 +50,11 @@ class AccountEntity {
     protected AccountEntity() {} // JPA 전용. 필수값 없는 계좌를 밖에서 만들지 못하게 protected
 
     static AccountEntity open(String accountNumber, String ownerName, Instant openedAt) {
-        if (openedAt == null) {
-            throw new IllegalArgumentException("openedAt must not be null");
-        }
+        Objects.requireNonNull(openedAt, "openedAt");
         AccountEntity account = new AccountEntity();
-        // 계좌번호는 서버가 만든 값이라 틀리면 버그(500)이고, 이름은 고객 입력이라 업무 오류(400)다
-        account.accountNumber = requireText(
-                accountNumber,
-                ACCOUNT_NUMBER_MAX_LENGTH,
-                reason -> new IllegalArgumentException("accountNumber " + reason));
-        account.ownerName = requireText(
-                ownerName, OWNER_NAME_MAX_LENGTH, reason -> new BusinessException(ErrorCode.INVALID_OWNER_NAME));
+        // 계좌번호는 서버가 AccountNumber.format 으로만 만든다. 형식·길이는 거기서 보장하고(AccountNumberTest) 여기서는 빠진 값만 막는다
+        account.accountNumber = Objects.requireNonNull(accountNumber, "accountNumber");
+        account.ownerName = normalizeOwnerName(ownerName);
         account.balance = BigDecimal.ZERO;
         account.status = AccountStatus.ACTIVE;
         // TIMESTAMPTZ 는 마이크로초까지만 저장한다(그 아래는 반올림). 미리 잘라 두지 않으면
@@ -69,25 +63,26 @@ class AccountEntity {
         return account;
     }
 
-    // 채널계 검증과 별개로 여기서도 지킨다. 공백만 있는 문자열은 DB 의 NOT NULL 로 못 막는다
-    private static String requireText(String value, int maxLength, Function<String, RuntimeException> rejected) {
-        if (value == null) {
-            throw rejected.apply("must not be blank");
+    // 고객 입력이라 거부는 업무 오류(400 INVALID_OWNER_NAME)다. 채널계 검증과 별개로 여기서도 지킨다
+    // 공백만 있는 문자열은 DB 의 NOT NULL 로 못 막는다
+    private static String normalizeOwnerName(String ownerName) {
+        if (ownerName == null) {
+            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
         // 앞뒤 공백·줄바꿈·탭은 지운다(복사·붙여넣기로 흔히 붙는다). 그 뒤 가운데 남은 숨은 문자는 거부한다
-        String trimmed = stripUnicodeSpaces(value);
+        String trimmed = stripUnicodeSpaces(ownerName);
         if (trimmed.isEmpty()) {
-            throw rejected.apply("must not be blank");
+            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
         // 제어 문자(NUL 등)는 PostgreSQL 이 저장을 거부해 500 이 되고, 서식 문자(폭 없는 공백, ZWJ 등)·
         // 줄·문단 구분자·짝 없는 서로게이트는 보이지 않거나 깨진 글자로 저장된다
         // 서식 문자를 모두 거부하므로 ZWNJ 가 들어간 페르시아어 이름, 가족 이모지 시퀀스도 거부된다(의도한 결정)
         if (trimmed.codePoints().anyMatch(AccountEntity::isForbiddenChar)) {
-            throw rejected.apply("must not contain control or invisible characters");
+            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
         // length() 는 이모지·확장 한자를 2로 센다. VARCHAR 와 같은 글자 수 기준으로 센다
-        if (trimmed.codePointCount(0, trimmed.length()) > maxLength) {
-            throw rejected.apply("must be at most " + maxLength + " characters");
+        if (trimmed.codePointCount(0, trimmed.length()) > OWNER_NAME_MAX_LENGTH) {
+            throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
         return trimmed;
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountNumber.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountNumber.java
index 7d087ee..46f8e0e 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountNumber.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountNumber.java
@@ -6,7 +6,6 @@ import java.util.Locale;
 final class AccountNumber {
 
     private static final String BRANCH_CODE = "100";
-    private static final int SEQUENCE_DIGITS = 10;
     static final long MAX_SEQUENCE = 9_999_999_999L; // V2 시퀀스의 MAXVALUE 와 같아야 한다 (AccountRepositoryTest 가 확인)
 
     private AccountNumber() {}
@@ -16,6 +15,6 @@ final class AccountNumber {
             throw new IllegalArgumentException("account sequence out of range: " + sequence);
         }
         // Locale.ROOT 가 없으면 서버 언어가 페르시아어일 때 "100-۰۰۰۰۰۰۰۰۰۷" 처럼 다른 숫자 문자가 나온다
-        return BRANCH_CODE + "-" + String.format(Locale.ROOT, "%0" + SEQUENCE_DIGITS + "d", sequence);
+        return String.format(Locale.ROOT, "%s-%010d", BRANCH_CODE, sequence);
     }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index 73487c0..6553c44 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -42,9 +42,7 @@ public class AccountService {
     // 잠그고 읽는다. 락 없이 읽으면 동시 입금이 같은 잔액에 더해 한쪽 변경이 사라진다(AccountConcurrencyTest)
     @Transactional
     public AccountResult deposit(String accountNumber, BigDecimal amount) {
-        AccountEntity account = accountRepository
-                .findForUpdateByAccountNumber(accountNumber)
-                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
+        AccountEntity account = lockAccount(accountNumber);
         BigDecimal won = account.deposit(amount);
         journalEntryRepository.save(JournalEntryEntity.deposit(account.getId(), won, Instant.now(clock)));
         return toResult(account);
@@ -53,9 +51,7 @@ public class AccountService {
     // 트랜잭션과 락이 필요한 이유는 deposit 과 같다
     @Transactional
     public AccountResult withdraw(String accountNumber, BigDecimal amount) {
-        AccountEntity account = accountRepository
-                .findForUpdateByAccountNumber(accountNumber)
-                .orElseThrow(() -> new BusinessException(ErrorCode.ACCOUNT_NOT_FOUND));
+        AccountEntity account = lockAccount(accountNumber);
         BigDecimal won = account.withdraw(amount);
         journalEntryRepository.save(JournalEntryEntity.withdrawal(account.getId(), won, Instant.now(clock)));
         return toResult(account);
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java b/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
index 731f8b1..accbf2b 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
@@ -22,6 +22,7 @@ class LedgerReconciliation {
     // 원장 잔액의 부호 규칙은 V5 의 normal_side 주석 참고
     // LEFT JOIN: 원장 줄이 하나도 없는 계좌도 원장 잔액 0 으로 비교한다
     // 계정을 고객예금으로 좁힌다. 계좌를 가리키는 다른 계정(대출 등)이 생기면 그 줄이 섞인다
+    // PostgreSQL 은 기본 키로 묶으면 그 테이블의 다른 컬럼(account_number, balance)도 SELECT·HAVING 에 쓸 수 있다
     @Transactional(readOnly = true)
     List<String> findAccountsWithBalanceMismatch() {
         return jdbcClient.sql("""
@@ -30,7 +31,7 @@ class LedgerReconciliation {
                           LEFT JOIN journal_lines l
                                  ON l.account_id = a.id AND l.ledger_account = 'CUSTOMER_DEPOSIT'
                           LEFT JOIN ledger_accounts la ON la.code = l.ledger_account
-                         GROUP BY a.id, a.account_number, a.balance
+                         GROUP BY a.id
                         HAVING a.balance <> COALESCE(SUM(CASE WHEN l.side = la.normal_side THEN l.amount
                                                                WHEN l.side IS NOT NULL THEN -l.amount
                                                           END), 0)
```

---

## R7 원장 append-only → 레슨 8a (ROADMAP만)

지금 V4 트리거는 UPDATE·DELETE 뒤 차대 균형만 다시 본다. 차대가 맞는 수정·삭제는 통과하고, 앱 계정이 테이블 소유자라 권한으로도 막히지 않는다. 역분개("고치지 않고 새 전표로 뒤집기")를 만드는 레슨 8a에서 두 방식을 비교해 넣기로 ROADMAP에 적었다.

| 방식 | 장점 | 단점 |
|---|---|---|
| DB 트리거(`BEFORE UPDATE OR DELETE` 거부) | 어떤 계정이든 막는다 | 테스트의 커밋 데이터 정리(DELETE)도 막혀 정리 방식을 바꿔야 한다 |
| 계정 권한 분리(Flyway 계정 = 소유자, 앱 계정 = `SELECT, INSERT`만) | 운영 표준에 가깝고 트리거 비용이 없다 | 소유자·superuser로 직접 접속하면 못 막는다. 로컬·테스트에 계정 두 개가 필요하다 |

---

## 테스트 변경

| 파일 | 테스트 | 확인하는 것 |
|---|---|---|
| `AccountEntityTest` | `계좌번호가_비었거나_20자를_넘으면_개설할_수_없다` → `계좌번호가_없으면_개설할_수_없다` | null이면 `NullPointerException`(메시지에 `accountNumber`). 공백·길이 검사는 `AccountNumberTest`로 넘어갔다 |
| | `개설_시각이_없으면_개설할_수_없다` | `IllegalArgumentException` → `NullPointerException`(메시지에 `openedAt`) |

## 검증

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 계좌번호 null이 일반화된 `requireText`를 거쳐 `IllegalArgumentException` | `Objects.requireNonNull` | 통과 |
| (동작 변화 없는 정리) `lockAccount`, `format`, `GROUP BY`, 이름 검증 | — | 기존 테스트(입금·출금·이체·동시성·계좌번호·대사·이름 거부) 그대로 통과 |

**`./gradlew check`:** 종료 코드 0, 테스트 214개 통과(수 변화 없음)

**검토 결과** (서브 에이전트)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 금융 업무 규칙이 바뀐 곳 없음 | — |
| SHOULD IMPROVE | 같은 메서드에서 `openedAt`은 IAE, 계좌번호는 NPE | `openedAt`도 `requireNonNull` |
| SHOULD IMPROVE | "형식·길이는 format이 보장" 설명이 운영 코드와 테스트에 두 번 | 테스트 쪽 삭제 |
| ALTERNATIVE | 계좌번호 값 객체 | 보류 |
| DEFER | DB에 계좌번호 형식 CHECK(`^[0-9]{3}-[0-9]{10}$`) | 테스트 데이터(`T-…`)와 충돌, 새 마이그레이션 필요. 보류 |
| KEEP | 이름 정책 분기·순서·코드 동일, 계좌번호를 만드는 다른 경로 없음(setter 없음, `updatable=false`), `GROUP BY` 정확성 | — |

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/account/domain/AccountEntity.java
 M src/main/java/com/pocketbank/account/domain/AccountNumber.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/account/domain/LedgerReconciliation.java
 M src/test/java/com/pocketbank/account/domain/AccountEntityTest.java
?? docs/changes/08-review-fixes-1.md
```

## 남은 작업

R2 채널계·공통 운영 코드 → R3 응답 enum 분리 → R4 설정·빌드 → R5 테스트 컨텍스트 → R6 테스트 헬퍼·신뢰성. 그 뒤 레슨 8 ③(상태 변경 서비스·동시성)으로 돌아간다
