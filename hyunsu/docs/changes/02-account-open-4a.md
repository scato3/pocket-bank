# 레슨 2 · ④-a 결과 객체 `AccountResult`

- 목표: 계정계가 다른 모듈에 엔티티 대신 읽기 전용 결과 객체를 돌려주게 한다. ④-b(`AccountApi`)와 ⑤(채널계 HTTP)가 쓸 수 있는 반환 타입을 먼저 만든다
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 30개 통과
- 상태: 커밋 전 (작업 트리 diff)

---

## 1. `src/main/java/com/pocketbank/account/AccountResult.java` (새 파일)

```diff
+++ b/src/main/java/com/pocketbank/account/AccountResult.java
@@ -0,0 +1,19 @@
+package com.pocketbank.account;
+
+import java.math.BigDecimal;
+import java.time.Instant;
+
+// 계좌 개설·조회 결과. 계정계가 다른 모듈(채널계 등)에 돌려주는 값이다
+// 계정계 루트 패키지에 두는 이유: domain(내부) 밖이라 다른 모듈이 써도 ModularityTest 를 어기지 않는다
+// record 인 이유: 필드를 바꿀 수 없는 읽기 전용 값이라, 받은 쪽이 계좌 상태를 바꿀 방법이 없다
+// 엔티티(AccountEntity)를 그대로 돌려주지 않는 이유:
+//   - 엔티티와 getter 는 domain 패키지 밖에서 보이지 않아 다른 모듈은 값을 읽을 수 없다
+//   - 엔티티를 넘기면 DB 구조가 곧 다른 모듈과의 약속이 되어, 컬럼 하나 바꿀 때마다 다른 모듈도 고쳐야 한다
+//   - 내부 식별자(id)처럼 밖에 보이면 안 되는 값이 따라 나간다
+public record AccountResult(
+        String accountNumber, // 고객에게 보이는 계좌번호 (예: 100-0000000001). 내부 id 는 싣지 않는다
+        String ownerName, // 예금주 이름 (앞뒤 공백 제거된 값)
+        BigDecimal balance, // 잔액 (원 단위 정수). 비교할 때는 compareTo
+        AccountStatus status, // 계좌 상태 (루트 패키지의 공개 enum)
+        Instant openedAt // 개설 시각 (UTC, 마이크로초까지)
+        ) {}
```

**왜:** 서비스가 `AccountEntity`를 돌려주면 다른 모듈은 그 값을 쓸 수 없다. 엔티티와 getter가 `domain` 패키지 밖에서 보이지 않기 때문이다(검토 에이전트가 같은 구조를 따로 컴파일해 `is defined in an inaccessible class` 오류를 확인했다). 엔티티나 getter를 public으로 여는 대신, 계정계 루트 패키지에 읽기 전용 `record`를 두었다. 루트 패키지는 레슨 1 규칙상 다른 모듈에 공개되는 자리다. 내부 `id`는 싣지 않는다.

## 2. `src/main/java/com/pocketbank/account/domain/AccountService.java`

```diff
@@ -1,5 +1,6 @@
 package com.pocketbank.account.domain;
 
+import com.pocketbank.account.AccountResult;
 import java.time.Clock;
 import java.time.Instant;
 import org.springframework.stereotype.Service;
@@ -22,17 +23,32 @@ public class AccountService {
         this.clock = clock;
     }
 
-    // 계좌를 개설하고 저장한 엔티티를 돌려준다
-    // (엔티티는 domain 패키지 밖으로 나가지 않는다. 다른 모듈에 줄 결과 타입은 다음 단계에서 만든다)
+    // 계좌를 개설하고 결과 객체(AccountResult)를 돌려준다
+    // 엔티티를 돌려주지 않는 이유: 엔티티 타입과 getter 는 domain 밖에서 보이지 않아 다른 모듈이 쓸 수 없고,
+    // 엔티티를 넘기면 DB 구조가 곧 다른 모듈과의 약속이 되어 컬럼을 바꿀 때마다 다른 모듈도 고쳐야 한다
     // @Transactional: 번호 발급 → 저장을 하나의 트랜잭션으로 묶는다. 저장이 실패하면 전부 취소된다
     //   읽기 전용(readOnly)이 아닌 쓰기 트랜잭션이다. 시퀀스 번호를 받고 INSERT 를 하니까
     //   (시퀀스 번호는 트랜잭션이 취소돼도 되돌아가지 않는다 → 계좌번호에 빈칸이 생길 수 있고, 그건 정상이다)
     @Transactional
-    public AccountEntity open(String ownerName) {
+    public AccountResult open(String ownerName) {
         long sequence = accountRepository.nextAccountSequence(); // DB 시퀀스에서 다음 번호 (동시 요청에도 겹치지 않음)
         String accountNumber = AccountNumber.format(sequence); // 7 → "100-0000000007"
         Instant now = Instant.now(clock); // 주입받은 Clock 의 현재 시각 (운영: 실제 UTC 시각, 테스트: 고정 시각)
         AccountEntity account = AccountEntity.open(accountNumber, ownerName, now); // 개설 규칙은 엔티티가 지킨다
-        return accountRepository.save(account); // INSERT. 저장 후 DB 가 만든 id 가 채워진다
+        AccountEntity saved = accountRepository.save(account); // INSERT. 저장 후 DB 가 만든 id 가 채워진다
+        // 트랜잭션 안에서 결과 객체로 옮긴다. 지금은 연관관계가 없어 밖에서 읽어도 문제없지만,
+        // 나중에 지연 로딩 연관이 생겨도 안전하도록 트랜잭션이 열려 있을 때 옮겨 둔다
+        return toResult(saved);
+    }
+
+    // 엔티티 → 결과 객체 변환. 엔티티의 getter 는 이 패키지 안에서만 보이므로 변환도 여기서 한다
+    // 루트 패키지(AccountApi 등)에서 변환하려고 하면 getter 가 안 보여 컴파일되지 않는다
+    private static AccountResult toResult(AccountEntity account) {
+        return new AccountResult(
+                account.getAccountNumber(), // 고객에게 보이는 계좌번호. 내부 id 는 옮기지 않는다
+                account.getOwnerName(), // 공백 제거된 예금주 이름
+                account.getBalance(), // 잔액 (BigDecimal, 불변이라 그대로 넘겨도 바뀌지 않는다)
+                account.getStatus(), // 계좌 상태
+                account.getOpenedAt()); // 개설 시각 (UTC, 마이크로초)
     }
 }
```

**왜:** `open()`의 반환 타입을 `AccountResult`로 바꾸고, 엔티티 → 결과 변환을 `domain` 패키지 안(`toResult`)에서 한다. 엔티티 getter가 이 패키지 안에서만 보이므로 변환을 할 수 있는 곳이 여기뿐이다. 입력을 `OpenAccountCmd` 객체로 받는 것은 ④-b에서 `AccountApi`와 함께 정한다.

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountServiceTest.java` | `AccountEntity`·`getAccountNumber()` 대신 `AccountResult`·`accountNumber()` 사용. 결과 객체의 `ownerName`(공백 제거)·`balance`·`status`도 확인 | 서비스가 결과 객체를 돌려주므로. 처음에는 결과에서 번호·시각만 확인해서, 변환에서 나머지 필드를 잘못 옮겨도 통과했다 |

## 재현 → 통과

- 테스트를 먼저 "결과 객체를 받는다"로 바꿨더니 `AccountResult`가 없어 컴파일 실패(`cannot find symbol`, 5곳)
- `AccountResult`와 서비스 변환을 추가하자 `./gradlew check` 통과

## 서브 에이전트 검증

- 엔티티 미노출, 변환 위치(`domain` 안), 불변 타입 노출, 모듈 경계, 파일 수 제한은 맞다고 확인
- 고친 것: 서비스 주석 두 곳이 사실과 달랐다("받은 쪽이 상태를 건드릴 수 있다" → 엔티티는 밖에서 타입조차 안 보인다, "지연 로딩이 실패할 수 있다" → 지금은 연관이 없어 문제없고 나중을 대비한 것), 결과 객체 필드 검증 추가, 변환 인자 줄 주석 추가
- 남긴 것: `AccountResult`의 기본 `toString()`은 계좌번호·이름을 평문으로 출력한다. 지금은 로그 호출이 없어 문제없지만, 응답이나 결과를 로그·Sentry에 넘기는 코드가 처음 생길 때 마스킹을 함께 넣는다(`money-no-sensitive-log`)

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? src/main/java/com/pocketbank/account/AccountResult.java
?? docs/changes/02-account-open-4a.md
```

## 남은 작업

- ④-b: 계정계 공개 입구 `AccountApi`(+ 입력 객체 여부 결정)와 테스트
- ⑤: 채널계 HTTP API `POST /api/accounts`

> 이후 주석 정리(`02-comment-cleanup.md`)로 `AccountResult`·`AccountService`의 주석이 줄었다. 위 diff는 ④-a 작업 시점의 모습이다.
