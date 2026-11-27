# 레슨 8 · ③ 상태 변경 서비스와 해지·입금 동시 요청

- 범위: `AccountService.suspend`·`reactivate`·`close`(계좌 행을 비관적 락으로 잡고 엔티티 전이 규칙 호출), 해지·입금 동시 요청 테스트
- 상태: 커밋 전
- 설계: 사용자 결정. 상태 변경도 기존 비관적 락 조회를 쓴다. 해지와 입금의 동시 요청을 테스트한다. 해지는 DELETE가 아니라 상태 변경(원장 보존)
- 코드 파일 4개(운영 `AccountService`, 주석만 고친 `AccountEntity`, 테스트 2개)

---

## 설계 선택

1. **문제:** 같은 계좌에 해지와 입금이 동시에 오면 입금이 사라지거나, 해지된 계좌에 돈이 남을 수 있다.
2. **추천(구현, 사용자 결정):** 상태 변경도 입금·출금과 같은 비관적 락 조회(`findForUpdateByAccountNumber`)로 계좌를 읽는다. 해지의 "잔액 0 확인"과 입금의 "해지 계좌 거부"가 같은 행 락 안에서 차례로 일어난다.
3. **대안**
   - 낙관적 락(`@Version`): 상태 변경과 입금이 같은 행을 바꿔 한쪽이 충돌 오류를 받고 다시 보내야 한다. 레슨 5 실험에서 몰리는 계좌는 8건 중 7건이 실패했다.
   - 조건부 UPDATE(`UPDATE … SET status = 'CLOSED' WHERE status = 'ACTIVE' AND balance = 0`) 한 문장: 그 자체로 안전하지만 상태 규칙이 엔티티와 SQL 두 곳에 나뉜다.
   - `@DynamicUpdate`(바뀐 컬럼만 UPDATE): 아래 재현에서 입금이 사라지지는 않지만, 해지 UPDATE가 입금 뒤의 잔액 1000 행에 적용돼 V9 제약 위반으로 500이 된다(서브 에이전트 추론, 확인 안 함). 근본 해결이 아니다.
4. **바꿀 시점:** 상태 변경이 승인·이력(누가 왜 정지했나)을 갖게 되면 상태 변경 이력 테이블을 같은 트랜잭션에 쓴다. 락 방식은 그대로다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
index 529c668..38c32ce 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -171,7 +171,7 @@ class AccountEntity {
 
     // 허용하는 전이: ACTIVE → SUSPENDED, SUSPENDED → ACTIVE, ACTIVE → CLOSED(잔액 0원). CLOSED 는 되돌리지 않는다. 같은 상태로 바꾸기도 거부한다
     // 정지 중 해지는 정지를 푼 뒤에만 한다. 정지 사유(사고 신고 등)를 확인하지 않고 해지로 정지를 우회하지 못하게
-    // 호출하는 쪽이 계좌를 잠그고 읽어야 한다(잔액 확인과 상태 변경을 같은 락 안에서). 해지·입금 동시 요청 재현은 레슨 8 ③
+    // 호출하는 쪽이 계좌를 잠그고 읽어야 한다(잔액 확인과 상태 변경을 같은 락 안에서. 이유는 AccountService.suspend 위)
     void suspend() {
         requireStatus(AccountStatus.ACTIVE);
         this.status = AccountStatus.SUSPENDED;
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index 6553c44..04be449 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -82,6 +82,31 @@ public class AccountService {
         return toResult(sender);
     }
 
+    // 상태 변경도 입금·출금과 같은 계좌 행 락을 잡는다(사용자 결정). 락 없이 읽으면 해지가 잔액 0 을 읽은 뒤 들어온 입금을
+    // 옛 잔액(0)으로 덮어써 입금이 사라진다. Hibernate 는 바뀐 필드만이 아니라 모든 컬럼을 UPDATE 하기 때문이다
+    // 원장 줄만 남고 잔액 0 + CLOSED 라 V9 제약에도 걸리지 않는다
+    // (재현 기록: docs/changes/08-account-status-3.md, AccountConcurrencyTest)
+    @Transactional
+    public AccountResult suspend(String accountNumber) {
+        AccountEntity account = lockAccount(accountNumber);
+        account.suspend();
+        return toResult(account);
+    }
+
+    @Transactional
+    public AccountResult reactivate(String accountNumber) {
+        AccountEntity account = lockAccount(accountNumber);
+        account.reactivate();
+        return toResult(account);
+    }
+
+    @Transactional
+    public AccountResult close(String accountNumber) {
+        AccountEntity account = lockAccount(accountNumber);
+        account.close();
+        return toResult(account);
+    }
+
     private AccountEntity lockAccount(String accountNumber) {
         return accountRepository
                 .findForUpdateByAccountNumber(accountNumber)
```

## 재현 → 수정

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 서비스에 `suspend`·`reactivate`·`close`가 없어 컴파일 오류 | 메서드 추가(처음에는 락 없이 `findByAccountNumber`로 읽음) | 서비스 테스트 통과, 동시성 테스트 실패(아래) |
| **락 없이 읽은 해지 + 동시 입금:** 첫 계좌에서 `잔액 "0" ≠ "1000" (원장 줄 1개)`. 해지가 잔액 0을 읽음 → 입금이 1000을 더하고 커밋 → 해지가 옛 잔액 0을 그대로 UPDATE(Hibernate는 모든 컬럼을 UPDATE). 입금 1000원이 잔액에서 사라지고 원장 줄만 남았다. 잔액 0 + CLOSED라 V9 제약(해지 계좌 잔액 0)도 통과한다 | `lockAccount`(비관적 락)로 읽기 | 30계좌 × 3회 강제 재실행 모두 통과 |

- 검증에서 단언을 강하게 만든 뒤(아래) 락을 다시 빼 보니 첫 계좌에서 "거부가 한 건도 없음"(`Expected size: 1 but was: 0`)으로 더 직접적으로 실패했다. 해지·입금이 **둘 다 성공한 척**한 것이 곧 입금이 사라진 경우다. 확인 뒤 되돌렸다.

## 테스트 변경

| 파일 | 테스트 | 확인하는 것 |
|---|---|---|
| `AccountServiceTest` | `정지하고_풀고_해지하면_결과와_DB의_상태가_바뀐다` | 반환값과 DB 상태 |
| | `해지해도_계좌와_원장은_남는다` | 입금·출금 뒤 해지해도 계좌 행과 원장 줄 2개가 그대로 |
| | `잔액이_남은_계좌는_해지되지_않는다` | `ACCOUNT_BALANCE_REMAINING`, 상태 ACTIVE 그대로 |
| | `없는_계좌의_상태는_바꿀_수_없다` | 세 메서드 모두 `ACCOUNT_NOT_FOUND` |
| `AccountConcurrencyTest` | `해지와_입금이_동시에_와도_입금이_사라지거나_해지_계좌에_돈이_남지_않는다` | 잔액 0 계좌 30개에 해지·입금 동시 출발. 계좌마다 **정확히 한쪽만** `ACCOUNT_CLOSED` 또는 `ACCOUNT_BALANCE_REMAINING`으로 거부, 잔액·원장 줄·상태가 서로 맞음(입금 반영 → 1000·1줄·ACTIVE, 해지 → 0·0줄·CLOSED), 대사 불일치 없음 |

## 검증

- **`./gradlew check`:** 종료 코드 0, 테스트 251개 통과(246 + 5)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 첫 조회가 락 조회이고 확인과 변경이 같은 락 안에 있다. `src/main`에 락 없이 상태·잔액을 바꾸는 다른 경로가 없다 | — |
| SHOULD IMPROVE | 동시성 테스트가 "업무 오류면 통과"라 틀린 오류 코드도 통과한다. 거부가 한 건인지, 상태·대사도 맞는지 볼 것 | 정확히 한 건 + 코드 두 가지 중 하나, 상태, 대사 확인 추가 |
| SHOULD IMPROVE | 엔티티 주석 "재현은 레슨 8 ③"이 끝난 일이고 서비스 주석과 겹친다 | 엔티티는 서비스 주석을 가리키게 |
| ALTERNATIVE | 주석에 "모든 컬럼 UPDATE라서"를 적으면 이유가 분명하다 | 추가 |
| DEFER | 정지↔출금·이체, 정지 해제↔출금 경쟁 테스트 | 같은 `lockAccount`로 직렬화된다. 대표 한 건(해지·입금)으로 둔다 |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/08-account-status.md
 M src/main/java/com/pocketbank/account/domain/AccountEntity.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? docs/changes/08-account-status-3.md
```

## 남은 작업

④ 정지·정지 해제·해지 HTTP API(정문 `AccountApi` 메서드 포함, 해지 계좌의 거래 내역 조회 허용 확인) → ⑤ 일일 이체 한도
