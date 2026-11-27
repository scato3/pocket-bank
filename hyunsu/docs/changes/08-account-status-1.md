# 레슨 8 · ① 계좌 상태와 전이 규칙 (ACTIVE · SUSPENDED · CLOSED, V9)

- 범위: 상태 3개와 전이 규칙(`AccountEntity.suspend`·`reactivate`·`close`), 오류 코드 2개, V9(상태 CHECK 확장 + 해지 계좌 잔액 0원 CHECK). 상태에 따른 거래 차단(②), 상태 변경 서비스·락·동시성(③), HTTP API(④), 일일 이체 한도(⑤)는 다음 묶음
- 상태: 커밋 전
- 설계: 사용자 지정. ACTIVE·SUSPENDED·CLOSED, ACTIVE ↔ SUSPENDED와 ACTIVE → CLOSED(잔액 0원)만 허용, CLOSED는 최종 상태, 해지는 DELETE가 아니라 상태 변경(원장 보존), 전이 검증은 `AccountEntity` 도메인 규칙
- 코드 파일 6개(운영 `AccountStatus`·`AccountEntity`·`ErrorCode`, 마이그레이션 V9, 테스트 2개). 한도를 넘은 이유: 상태 값이 enum·DB 제약 두 곳에 있어 함께 바꿔야 하고(하나만 바꾸면 커밋 때 실패), 오류 코드는 전이 규칙이 던지는 값이다

---

## 운영 코드

- `AccountEntity`: 전이마다 이름 있는 메서드를 둔다(setter 없음). 거부는 필드를 바꾸기 전에 던져 상태가 그대로다
  - 같은 상태로 바꾸기(정지 계좌를 다시 정지)도 거부한다. 멱등 처리는 레슨 9(멱등키)에서 다룬다
  - 정지 중 해지는 정지를 푼 뒤에만 한다. 정지 사유를 확인하지 않고 해지로 정지를 우회하지 못하게
  - 해지는 상태를 먼저, 잔액을 나중에 본다. 정지 계좌에 "잔액이 남았다"고 안내하면 잔액을 비워도 해지되지 않아 고객이 헛걸음한다
- `ErrorCode`: 둘 다 422. 이 프로젝트에서 409(`CONCURRENT_TRANSACTION`)는 "잠시 후 다시 보내면 된다"는 뜻으로 쓰는데, 전이 거부는 다시 보내도 결과가 같다
- V9: V1의 `ck_accounts_status`를 같은 이름으로 다시 만든다(적용된 V1은 고치지 않는다). 해지 계좌는 잔액 0원이라는 CHECK를 DB에도 건다(서브 에이전트 권고). 거래 차단(②)이 들어오기 전에 해지 계좌로 입금이 들어오면 지금은 이 제약에 걸려 커밋이 실패한다

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/AccountStatus.java b/hyunsu/src/main/java/com/pocketbank/account/AccountStatus.java
index 905f416..fbae827 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/AccountStatus.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/AccountStatus.java
@@ -1,6 +1,9 @@
 package com.pocketbank.account;
 
 // 채널계 응답에도 실려야 해서 domain 이 아니라 모듈 루트(공개 영역)에 둔다
+// 상태를 더하면 DB 의 CHECK 제약도 새 마이그레이션으로 바꾼다(V9)
 public enum AccountStatus {
-    ACTIVE // 정지·해지는 8번 레슨에서 추가한다. 그때 DB 의 CHECK 제약도 새 마이그레이션으로 바꾼다
+    ACTIVE,
+    SUSPENDED,
+    CLOSED // 행을 지우지 않고 상태만 바꾼다. 원장 줄이 계좌를 참조하고 있어 거래 기록이 남아야 한다
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
index eaf388c..3853670 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -140,6 +140,34 @@ class AccountEntity {
         return won;
     }
 
+    // 허용하는 전이: ACTIVE → SUSPENDED, SUSPENDED → ACTIVE, ACTIVE → CLOSED(잔액 0원). CLOSED 는 되돌리지 않는다. 같은 상태로 바꾸기도 거부한다
+    // 정지 중 해지는 정지를 푼 뒤에만 한다. 정지 사유(사고 신고 등)를 확인하지 않고 해지로 정지를 우회하지 못하게
+    // 호출하는 쪽이 계좌를 잠그고 읽어야 한다(잔액 확인과 상태 변경을 같은 락 안에서). 해지·입금 동시 요청 재현은 레슨 8 ③
+    void suspend() {
+        requireStatus(AccountStatus.ACTIVE);
+        this.status = AccountStatus.SUSPENDED;
+    }
+
+    void reactivate() {
+        requireStatus(AccountStatus.SUSPENDED);
+        this.status = AccountStatus.ACTIVE;
+    }
+
+    // 상태를 먼저 본다. 정지 계좌에 "잔액이 남았다"고 안내하면 잔액을 비워도 해지되지 않는다
+    void close() {
+        requireStatus(AccountStatus.ACTIVE);
+        if (balance.signum() != 0) {
+            throw new BusinessException(ErrorCode.ACCOUNT_BALANCE_REMAINING);
+        }
+        this.status = AccountStatus.CLOSED;
+    }
+
+    private void requireStatus(AccountStatus expected) {
+        if (status != expected) {
+            throw new BusinessException(ErrorCode.INVALID_STATUS_TRANSITION);
+        }
+    }
+
     // NUMERIC(19,0) 은 소수를 거부하지 않고 반올림해 저장한다(100.5 → 101). 그래서 저장 전에 여기서 거부한다
     // 100.0, 1E+3 처럼 소수부가 0인 표현은 정수로 보고 scale 0 으로 맞춘다
     // deposit·withdraw 는 이 값을 돌려준다. 원장에는 이 값을 적어 잔액과 원장이 같은 금액을 쓰게 한다
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index bfa6db0..0e7612d 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -15,6 +15,9 @@ public enum ErrorCode {
     // 아래 둘은 금액 자체는 맞지만 지금 계좌 상태로는 처리할 수 없다. 형식 오류(400)와 나눠 422 로 둔다
     BALANCE_LIMIT_EXCEEDED(HttpStatus.UNPROCESSABLE_CONTENT, "잔액 한도를 넘어 입금할 수 없습니다"),
     INSUFFICIENT_BALANCE(HttpStatus.UNPROCESSABLE_CONTENT, "잔액이 부족합니다"),
+    // 409 가 아니라 422 다. 409(CONCURRENT_TRANSACTION)는 "다시 보내면 된다"는 뜻으로 쓰는데, 상태 전이 거부는 다시 보내도 같다
+    INVALID_STATUS_TRANSITION(HttpStatus.UNPROCESSABLE_CONTENT, "지금 계좌 상태에서는 처리할 수 없습니다"),
+    ACCOUNT_BALANCE_REMAINING(HttpStatus.UNPROCESSABLE_CONTENT, "잔액이 남아 있어 해지할 수 없습니다"),
     // 같은 계좌의 다른 거래와 겹쳐 처리하지 못했다. 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다
     // 여러 트랜잭션으로 나뉘는 흐름(지급 보류 → 송금 등)에서는 앞 단계가 커밋됐을 수 있어 이 코드로 재시도를 안내하지 않는다
     CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
diff --git a/hyunsu/src/main/resources/db/migration/V9__allow_account_suspended_closed.sql b/hyunsu/src/main/resources/db/migration/V9__allow_account_suspended_closed.sql
new file mode 100644
--- /dev/null
+++ b/hyunsu/src/main/resources/db/migration/V9__allow_account_suspended_closed.sql
+-- 계좌 정지·해지(레슨 8). 적용된 V1 은 고치지 않는다(Flyway 체크섬이 바뀌어 기존 DB 에서 앱이 시작되지 않는다)
+ALTER TABLE accounts DROP CONSTRAINT ck_accounts_status;
+
+ALTER TABLE accounts
+    ADD CONSTRAINT ck_accounts_status CHECK (status IN ('ACTIVE', 'SUSPENDED', 'CLOSED'));
+
+-- 해지 계좌의 잔액은 0원이다. 앱 검사(AccountEntity.close)를 거치지 않는 수동 SQL·버그로 돈이 남은 해지 계좌가 생기지 않게 한다
+ALTER TABLE accounts
+    ADD CONSTRAINT ck_accounts_closed_zero_balance CHECK (status <> 'CLOSED' OR balance = 0);
```

---

## 테스트 변경

| 파일 | 테스트 | 확인하는 것 |
|---|---|---|
| `AccountEntityTest` | `정상_계좌는_정지하고_정지를_풀_수_있다` | ACTIVE → SUSPENDED → ACTIVE |
| | `잔액이_0원인_정상_계좌는_해지할_수_있다` | ACTIVE → CLOSED |
| | `잔액이_남은_계좌는_해지할_수_없고_상태는_그대로다` | 1원만 남아도 `ACCOUNT_BALANCE_REMAINING`, 상태 ACTIVE 그대로 |
| | `허용하지_않은_상태_전이는_거부하고_상태는_그대로다` | 거부해야 하는 6가지(ACTIVE에서 reactivate, SUSPENDED에서 suspend·close, CLOSED에서 셋 다) 모두 `INVALID_STATUS_TRANSITION`, 상태 그대로 |
| | `정지_계좌에_잔액이_있어도_해지_거부_이유는_상태다` | 잔액보다 상태를 먼저 본다. 상태·잔액 그대로 |
| `AccountTableConstraintTest` | `정지와_해지_상태는_DB가_받는다` | V9 뒤 SUSPENDED·CLOSED 저장 |
| | `잔액이_남은_해지_계좌는_DB가_거부한다` | `ck_accounts_closed_zero_balance` |

---

## 검증

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 전이 테스트: `suspend`·`reactivate`·`close`와 오류 코드가 없어 컴파일 오류 | `AccountEntity` 전이 메서드, `ErrorCode` 2개 | 엔티티 테스트 통과 |
| `정지와_해지_상태는_DB가_받는다`: `ERROR: new row for relation "accounts" violates check constraint "ck_accounts_status"`. 엔티티만 바꾸면 정지·해지가 커밋 때 실패한다 | V9로 CHECK 확장 | 통과 |
| (재현 없이 추가) 해지 계좌 잔액 0원 CHECK는 서브 에이전트 권고로 제약과 테스트를 함께 넣었다. 제약이 없으면 그 INSERT는 성공하므로 테스트는 제약 이름까지 확인한다 | V9에 `ck_accounts_closed_zero_balance` | 통과 |

**`./gradlew check`:** 종료 코드 0, 테스트 204개 통과(레슨 7 197개 + 7개)

**서브 에이전트 검증** (읽기 전용, 빌드 실행 안 함)

| 지적 | 처리 |
|---|---|
| 반드시 고칠 것 | 없음. 9가지(상태 3 × 메서드 3) 조합이 정책과 맞고, V9는 기존 행(ACTIVE뿐)에서 통과한다(실행은 안 함, 이 저장소의 테스트 DB에서는 Flyway가 V9를 적용해 통과) |
| 거래 차단(②)에 `INVALID_STATUS_TRANSITION`을 다시 쓰면 이름이 맞지 않는다 | ②에서 거래 거부용 코드를 따로 둔다(코드 이름은 한 번 내보내면 바꾸지 않는다) |
| DB에도 "해지 계좌 잔액 0원" 불변식을 걸 수 있다 | V9에 추가 |
| "잠그지 않으면 해지와 입금이 겹쳐 잔액이 남은 채 해지된다"를 재현 없이 사실처럼 적었다 | "잔액 확인과 상태 변경을 같은 락 안에서, 재현은 ③"으로 고쳤다 |
| 주석이 겹친다(CLOSED 최종 상태, 정지 중 해지, "단순화한 규칙" 문장) | 엔티티 한 곳에 두고, 개념 문장은 레슨 문서로 옮겼다 |
| 정지 계좌 해지 거부 뒤 상태·잔액 확인이 없다. CLOSED 검사가 for 문이라 실패 위치가 안 보인다 | 확인 추가, 세 줄로 풀었다 |

---

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/account/AccountStatus.java
 M src/main/java/com/pocketbank/account/domain/AccountEntity.java
 M src/main/java/com/pocketbank/shared/ErrorCode.java
 M src/test/java/com/pocketbank/account/AccountTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/AccountEntityTest.java
?? docs/changes/08-account-status-1.md
?? docs/changes/08-account-status.md
?? src/main/resources/db/migration/V9__allow_account_suspended_closed.sql
```

## 남은 작업

- ② 상태에 따른 거래 차단: 정지 계좌에서 무엇을 막을지 답이 둘로 갈려 다시 물었고, 사용자가 "나가는 돈만 차단"으로 정했다(출금·이체 보내기 거부, 입금·이체 받기 허용). 해지 계좌는 모두 차단
- ③ 상태 변경 서비스(비관적 락 조회) + 해지·입금 동시 요청 테스트, ④ HTTP API, ⑤ 일일 이체 한도(한국 날짜, 계좌당 500만 원, 이체 보내기만)
