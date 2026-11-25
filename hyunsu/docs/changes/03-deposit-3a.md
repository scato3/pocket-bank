# 레슨 3 · ③-a 입금 금액 규칙

- 범위: 계좌 엔티티의 `deposit()`과 금액 규칙. 잔액 변경과 원장 저장을 한 트랜잭션에 묶는 입금 서비스는 ③-b
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 64개 통과
- 상태: 커밋 전

---

## 1. `src/main/java/com/pocketbank/account/domain/AccountEntity.java`

```diff
@@ -13,13 +13,14 @@ import java.math.BigDecimal;
 import java.time.Instant;
 import java.time.temporal.ChronoUnit;
 
-// setter 는 두지 않는다. 계좌는 open() 으로만 만들고, 잔액은 이름 있는 도메인 메서드로만 바꾼다(입금은 레슨 3부터)
+// setter 는 두지 않는다. 계좌는 open() 으로만 만들고, 잔액은 이름 있는 도메인 메서드(deposit 등)로만 바꾼다
 @Entity
 @Table(name = "accounts")
 class AccountEntity {
 
     static final int ACCOUNT_NUMBER_MAX_LENGTH = 20; // V1 의 VARCHAR(20) 과 같아야 한다
     static final int OWNER_NAME_MAX_LENGTH = 50; // V1 의 VARCHAR(50) 과 같아야 한다
+    static final BigDecimal MAX_BALANCE = new BigDecimal("9999999999999999999"); // V1 의 NUMERIC(19, 0) 최댓값
 
     @Id
     @GeneratedValue(strategy = GenerationType.IDENTITY)
@@ -110,6 +111,34 @@ class AccountEntity {
         return Character.isWhitespace(c) || Character.isSpaceChar(c);
     }
 
+    // 동시 입금으로 최댓값을 넘는 경우는 락(레슨 5) 전이라 DB 의 numeric field overflow 가 마지막 방어선이다
+    void deposit(BigDecimal amount) {
+        BigDecimal won = requireWholeWon(amount);
+        BigDecimal newBalance = balance.add(won);
+        if (newBalance.compareTo(MAX_BALANCE) > 0) {
+            throw new IllegalArgumentException("balance must be at most " + MAX_BALANCE);
+        }
+        this.balance = newBalance;
+    }
+
+    // NUMERIC(19,0) 은 소수를 거부하지 않고 반올림해 저장한다(100.5 → 101). 그래서 저장 전에 여기서 거부한다
+    // 100.0, 1E+3 처럼 소수부가 0인 표현은 정수로 보고 scale 0 으로 맞춘다
+    private static BigDecimal requireWholeWon(BigDecimal amount) {
+        if (amount == null || amount.signum() <= 0) {
+            throw new IllegalArgumentException("amount must be positive");
+        }
+        // setScale 보다 먼저 본다. 지수가 큰 값은 setScale 이 10 의 거듭제곱을 실제로 계산한다
+        // (확인: 1E+2147483647 은 ArithmeticException, 1E+100000000 은 약 33초). compareTo 는 바로 끝난다
+        if (amount.compareTo(MAX_BALANCE) > 0) {
+            throw new IllegalArgumentException("amount must be at most " + MAX_BALANCE);
+        }
+        BigDecimal stripped = amount.stripTrailingZeros();
+        if (stripped.scale() > 0) {
+            throw new IllegalArgumentException("amount must be a whole number of won");
+        }
+        return stripped.setScale(0);
+    }
+
     String getAccountNumber() {
         return accountNumber;
     }
```

**왜:**
- `deposit()`: 잔액은 이름 있는 도메인 메서드로만 바꾼다(setter 없음). 규칙 검사를 모두 통과한 뒤에만 잔액을 바꿔서, 예외가 나면 잔액이 그대로다.
- 소수 금액 거부: `NUMERIC(19,0)`은 100.5를 거부하지 않고 101로 반올림해 저장한다. 고객은 100.5원을 보냈는데 101원이 들어간다. 그래서 저장 전에 엔티티가 거부한다. 100.0이나 1E+3처럼 소수부가 0인 표현은 정수로 받고 scale 0으로 맞춘다.
- 최댓값 검사: 입금 후 잔액이 `NUMERIC(19,0)` 최댓값을 넘으면 거부한다. 거부하지 않으면 저장할 때 DB가 `numeric field overflow`로 거부해 500이 된다.
- 금액 자체의 최댓값을 먼저 보는 이유: `1E+2147483647`처럼 짧은 입력도 `setScale`이 실제 큰 수를 계산하려다 `ArithmeticException`이 나거나 오래 걸린다. `compareTo`는 바로 끝난다.

## 2. `ROADMAP.md`

```diff
@@ -4,3 +4,3 @@
 
-- **현재 위치:** 2번 계좌 개설 완료. `POST /api/accounts`로 계좌를 개설한다(채널계 컨트롤러 → 계정계 정문 `AccountApi` → 서비스 → DB). 3번 입금 + 원장 진행 중(원장 설계 정책 결정, ① 원장 테이블, ② 원장 엔티티·저장소 완료).
+- **현재 위치:** 2번 계좌 개설 완료. `POST /api/accounts`로 계좌를 개설한다(채널계 컨트롤러 → 계정계 정문 `AccountApi` → 서비스 → DB). 3번 입금 + 원장 진행 중(원장 설계 정책 결정, ① 원장 테이블, ② 원장 엔티티·저장소, ③-a 입금 금액 규칙 완료).
 - **목표:** REST API를 만드는 연습이 아니라, 실제 금융 IT 시스템의 구조와 거래 처리 방식을 시뮬레이션하며 배운다. 계정계·채널계·대외계에 더해 복식부기 원장, 금융 전문통신, FEP, 가상 공동망, 영업일·마감, 대사·청산까지 다룬다. 기술을 쓰는 것 자체가 목적이 아니라, **그 기술이 왜 필요한지를 장애와 실패로 먼저 겪는 것**이 목적이다.
@@ -144,3 +144,4 @@ MSA와 Kafka는 **문제를 직접 재현한 뒤에** 도입한다. 처음부터
   - ✅ ②-b 원장 저장소와 저장 테스트 (`JournalEntryRepository`: 저장·조회만 열고 삭제는 막음)
-  - ⬜ ③ 입금 서비스 (재현: 원장 저장 실패 시 잔액만 늘어남, 소수·0 이하·범위 초과 금액)
+  - ✅ ③-a 입금 금액 규칙 (`AccountEntity.deposit`: 양수, 원 단위 정수, 입금 후 잔액 ≤ `NUMERIC(19,0)` 최댓값)
+  - ⬜ ③-b 입금 서비스 (잔액 변경과 원장 저장을 한 트랜잭션에. 재현: 원장 저장 실패 시 잔액만 늘어남)
   - ⬜ ④ 계정계 정문과 채널계 HTTP API
```

**왜:** ③을 ③-a(금액 규칙)와 ③-b(서비스·트랜잭션)로 나눴다. 한 묶음에 코드 파일 2~3개 규칙 때문이다.

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountEntityTest.java` | 입금하면 잔액 증가, 100.0·1E+3은 정수(scale 0)로 받음, 100.5 거부, 0·음수·null 거부, 입금 후 최댓값 초과 거부, 지수가 큰 금액은 1초 안에 거부. 6개 | 금액 규칙마다 예외와 "잔액 그대로"를 함께 확인 |
| `AccountTableConstraintTest.java` | 100.5를 SQL로 넣으면 DB가 101로 반올림해 저장 | 앱에서 소수를 거부해야 하는 근거를 테스트로 고정 |

## 재현 → 통과

- 규칙 없이 `balance.add(amount)`만 하자 4개 실패: 100.5·0·최댓값 초과가 예외 없이 들어가고, 100.0 입금 결과가 `1100.0`(scale 1). 규칙 추가 후 통과
- DB 반올림: 100.5 → 101 (테스트로 고정)
- 최댓값 초과: 10^19를 넣는 임시 테스트로 `DataIntegrityViolationException / ERROR: numeric field overflow` 확인 후 임시 파일 삭제
- 지수가 큰 금액(검증 지적): `1E+2147483647`이 `ArithmeticException: BigInteger would overflow supported range`로 실패 → `setScale` 전에 최댓값 비교를 넣자 통과(0.006초)

## 서브 에이전트 검증

`-0.0`·`0E+5`(음수 0은 BigDecimal에 없고 signum 0이라 거부), `1E-1000000000`(바로 소수로 거부), `9999999999999999999.000`(통과 후 scale 0), `compareTo`·`new BigDecimal(String)` 사용, 검사 후 상태 변경, 테스트가 `signum() < 0`·`>=` 같은 실수를 잡는 점은 문제없다고 확인됐다.

| # | 지적 | 반영 |
|---|---|---|
| 1 | must-fix: 지수가 큰 금액에서 `setScale(0)`이 큰 수를 실제로 계산한다. `1E+100000000`은 약 33초, `1E+2147483647`은 IAE가 아니라 `ArithmeticException` | 위 재현 후 `setScale` 전에 최댓값 비교 추가 |
| 2 | `setScale(0)`을 빼도 정수 테스트가 통과한다(잔액이 scale 0이라 덧셈 결과도 0) | 변경 없음. 금액 자체를 scale 0으로 돌려주는 편이 잔액 scale에 기대지 않는다 |
| 3 | 소수 반올림 설명이 엔티티·두 테스트에 중복 | 엔티티 한 곳에 남기고 테스트 주석 삭제 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/03-deposit.md
 M src/main/java/com/pocketbank/account/domain/AccountEntity.java
 M src/test/java/com/pocketbank/account/AccountTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/AccountEntityTest.java
?? docs/changes/03-deposit-3a.md
```

## 남은 작업

- ③-b 입금 서비스: 잔액 변경과 원장 저장을 한 트랜잭션에. 재현: 원장 저장이 실패해도 잔액만 늘어남. 결과 객체 변환은 트랜잭션 안에서. 커밋하는 테스트의 정리 순서(줄 → 전표 → 계좌)
