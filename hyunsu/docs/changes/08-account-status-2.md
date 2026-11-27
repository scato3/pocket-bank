# 레슨 8 · ② 상태에 따른 거래 차단

- 범위: `AccountEntity`의 입금·출금에 상태 검사, 이체는 두 계좌 상태를 금액·잔액보다 먼저 확인, 오류 코드 3개. 거래 내역 조회 허용은 ④ HTTP 묶음에서 확인한다(조회 경로는 상태를 보지 않는다)
- 상태: 커밋 전
- 설계: 사용자 결정. 정지 계좌는 나가는 돈(출금·이체 보내기)만 막고 입금·이체 받기는 허용, 해지 계좌는 모두 막는다(처음 답이 "모두 차단"과 "나가는 돈만"으로 갈려 다시 물었다)
- 코드 파일 5개(운영 `AccountEntity`·`AccountService`·`ErrorCode`, 테스트 2개). 한도를 넘은 이유: 서브 에이전트 검증에서 나온 "받는 계좌 해지 오류가 모호하다"·"받는 계좌 상태를 잔액보다 늦게 본다"를 이번 묶음에서 고치느라 `AccountService`가 더해졌다
- 작업 규칙 변경: `CLAUDE.md`에 "기술 선택 및 설계 검토 원칙"을 더했다(사용자 지정). 구현 전 대안 비교, 구현 후 MUST FIX / SHOULD IMPROVE / ALTERNATIVE / DEFER / KEEP로 검토한다. 이 보고서부터 적용한다

---

## 설계 선택: 상태 검사를 어디에 둘까

1. **해결하려는 문제:** 정지 계좌에서 돈이 나가고, 해지 계좌로 돈이 들어온다(아래 재현). 입금·출금·이체 세 경로 모두에서 같은 규칙을 지켜야 한다.
2. **추천(구현한 방식):** 엔티티 메서드 안에서 검사한다. `deposit`과 `withdraw`가 처음에 상태를 보고, 이체는 같은 메서드를 거친다. 상태별 판단은 `default` 없이 써서 상태가 늘면 컴파일 오류가 난다(출금은 `case null`을 둔 switch 문으로 바로 throw, 입금은 boolean을 돌려주는 switch 식).
3. **다른 방식**
   - (a) 서비스에서 검사(`if (account.getStatus() != ACTIVE) throw …`)
   - (b) 상태 패턴: 상태마다 클래스(`ActiveState`, `SuspendedState`)를 두고 `state.withdraw()`에 위임
   - (c) Spring Statemachine 같은 상태 기계 라이브러리
   - (d) DB 트리거로 해지 계좌 갱신을 거부
4. **장단점과 적용 조건**
   - (a)는 짧지만, 새 경로(배치·관리자 화면)가 검사를 빠뜨리면 그대로 돈이 움직인다. 규칙이 여러 서비스에 흩어진다.
   - (b)는 상태별 행동이 크게 다르고 상태가 많을 때(10개 이상, 상태마다 다른 수수료·한도) 맞다. 상태 3개, 규칙 두 줄에는 클래스만 늘어난다. JPA 엔티티에 상태 객체를 매핑하는 일도 따로 생긴다.
   - (c)는 전이마다 이벤트·가드·액션을 선언하고 이력을 남길 때 쓴다. 학습 비용과 설정이 크고, 락·트랜잭션과 엮는 방법을 따로 정해야 한다.
   - (d)는 어떤 경로든 막지만 업무 규칙이 SQL에 숨고, 오류가 500으로 나온다. 이 프로젝트는 불변식 하나(해지 계좌 잔액 0원, V9 CHECK)만 DB에 두고 규칙은 엔티티에 둔다.
5. **이 프로젝트에서 추천하는 이유:** 잔액을 바꾸는 길이 `deposit`·`withdraw` 둘뿐이라 거기서 막으면 모든 경로가 막힌다(서브 에이전트가 `balance` 대입이 세 곳뿐인 것을 확인). 락으로 읽은 엔티티 안에서 보므로 상태 확인과 잔액 변경이 같은 락 안에 있다.
6. **바꿀 시점:** 정지 사유별 제한(사고 신고는 출금만, 압류는 전액 등, ROADMAP에 미룸)이 들어와 상태 × 사유 조합이 늘면 (b)나 "제한 목록" 테이블을 검토한다. 상태 변경 이력·승인 절차가 필요해지면 (c)도 후보다.

---

## 운영 코드

- `AccountEntity`
  - `requireCanSend()`: 정지면 `ACCOUNT_SUSPENDED`, 해지면 `ACCOUNT_CLOSED`를 바로 던진다. `withdraw`가 처음에 부른다. switch 문에 `case null`을 둬서 상태가 늘면 컴파일 오류가 난다(사용자 선택, 아래 "switch 모양")
  - `canReceive()`: 해지만 거부. `deposit`(→ `ACCOUNT_CLOSED`)과 `requireCanReceiveTransfer()`(→ `TRANSFER_RECEIVER_CLOSED`)가 같은 규칙을 쓴다
  - 상태를 금액보다 먼저 본다. 금액을 고쳐 다시 보내도 어차피 거부되기 때문이다
- `AccountService.transfer`: 두 계좌를 잠근 뒤 **보내는 계좌 상태 → 받는 계좌 상태 → 금액 → 잔액** 순서로 본다. 전에는 `withdraw`가 보내는 계좌만 보고 잔액 부족을 먼저 알려, 받는 계좌가 해지된 걸 고객이 금액을 고쳐 다시 보낸 뒤에야 알았다
- `ErrorCode`: 모두 422. 받는 계좌 해지를 `ACCOUNT_CLOSED`로 답하면 보내는 사람은 자기 계좌가 해지된 것인지 알 수 없어서 `TRANSFER_RECEIVER_CLOSED`를 따로 뒀다. 받는 계좌가 해지됐다는 사실이 보내는 사람에게 드러나지만, 계좌가 있는지는 이미 404로 알 수 있고 실제 은행도 수취 계좌 해지를 안내한다(은행 문구는 확인 안 함)

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
index 3853670..c7c8a36 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -120,6 +120,9 @@ class AccountEntity {
     }
 
     BigDecimal deposit(BigDecimal amount) {
+        if (!canReceive()) {
+            throw new BusinessException(ErrorCode.ACCOUNT_CLOSED);
+        }
         BigDecimal won = requireWholeWon(amount);
         BigDecimal newBalance = balance.add(won);
         if (newBalance.compareTo(MAX_BALANCE) > 0) {
@@ -129,9 +132,10 @@ class AccountEntity {
         return won;
     }
 
-    // 금액 형식을 먼저 본다. 잔액 0 인 계좌에 100.5 를 출금하면 "잔액 부족"이 아니라 "금액 오류"로 안내한다
+    // 금액 형식을 잔액보다 먼저 본다. 잔액 0 인 계좌에 100.5 를 출금하면 "잔액 부족"이 아니라 "금액 오류"로 안내한다
     // 잔액 확인과 차감은 같은 락 안에 있어야 한다. 호출하는 쪽이 계좌를 잠그고 읽는다(AccountRepository.findForUpdateByAccountNumber)
     BigDecimal withdraw(BigDecimal amount) {
+        requireCanSend();
         BigDecimal won = requireWholeWon(amount);
         if (balance.compareTo(won) < 0) {
             throw new BusinessException(ErrorCode.INSUFFICIENT_BALANCE);
@@ -140,6 +144,36 @@ class AccountEntity {
         return won;
     }
 
+    // 상태에 따른 거래 차단. 사용자 결정: 정지 계좌는 나가는 돈만 막고(입금·이체 받기 허용), 해지 계좌는 모두 막는다
+    // 금액보다 먼저 본다. 금액을 고쳐 다시 보내도 어차피 거부된다
+    // 안 막으면 정지 계좌에서 돈이 나가고, 해지 계좌 입금은 V9 제약에만 걸려 500 이 된다(재현 기록: 08-account-status-2.md)
+    // default 를 두지 않는다. 상태가 늘면 빠뜨린 곳이 컴파일 오류로 드러난다
+    // 함정: enum 의 switch 문은 빠뜨려도 컴파일된다. case null 이 있어야 모든 상태를 다뤘는지 검사한다(javac 25 로 확인).
+    // status 는 NOT NULL 이라 case null 은 실제로 오지 않는다. 지우면 검사가 사라진다
+    void requireCanSend() {
+        switch (status) {
+            case ACTIVE -> {}
+            case SUSPENDED -> throw new BusinessException(ErrorCode.ACCOUNT_SUSPENDED);
+            case CLOSED -> throw new BusinessException(ErrorCode.ACCOUNT_CLOSED);
+            case null -> throw new IllegalStateException("status is null");
+        }
+    }
+
+    // 이체 받는 계좌. 입금과 같은 규칙이지만 코드가 다르다(ErrorCode.TRANSFER_RECEIVER_CLOSED)
+    void requireCanReceiveTransfer() {
+        if (!canReceive()) {
+            throw new BusinessException(ErrorCode.TRANSFER_RECEIVER_CLOSED);
+        }
+    }
+
+    // switch 식은 case null 없이도 모든 상태를 다뤄야 컴파일된다
+    private boolean canReceive() {
+        return switch (status) {
+            case ACTIVE, SUSPENDED -> true;
+            case CLOSED -> false;
+        };
+    }
+
     // 허용하는 전이: ACTIVE → SUSPENDED, SUSPENDED → ACTIVE, ACTIVE → CLOSED(잔액 0원). CLOSED 는 되돌리지 않는다. 같은 상태로 바꾸기도 거부한다
     // 정지 중 해지는 정지를 푼 뒤에만 한다. 정지 사유(사고 신고 등)를 확인하지 않고 해지로 정지를 우회하지 못하게
     // 호출하는 쪽이 계좌를 잠그고 읽어야 한다(잔액 확인과 상태 변경을 같은 락 안에서). 해지·입금 동시 요청 재현은 레슨 8 ③
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
index 3663a0e..73487c0 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountService.java
@@ -75,6 +75,10 @@ public class AccountService {
         AccountEntity second = lockAccount(senderFirst ? toAccountNumber : fromAccountNumber);
         AccountEntity sender = senderFirst ? first : second;
         AccountEntity receiver = senderFirst ? second : first;
+        // 두 계좌의 상태를 금액·잔액보다 먼저 본다. withdraw 는 보내는 계좌 상태만 보고 잔액 부족을 먼저 알려, 받는 계좌가
+        // 해지된 걸 고객이 금액을 고쳐 다시 보낸 뒤에야 알게 된다(AccountServiceTest)
+        sender.requireCanSend();
+        receiver.requireCanReceiveTransfer();
         BigDecimal won = sender.withdraw(amount);
         receiver.deposit(won);
         journalEntryRepository.save(
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
index 0e7612d..2587131 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -18,6 +18,10 @@ public enum ErrorCode {
     // 409 가 아니라 422 다. 409(CONCURRENT_TRANSACTION)는 "다시 보내면 된다"는 뜻으로 쓰는데, 상태 전이 거부는 다시 보내도 같다
     INVALID_STATUS_TRANSITION(HttpStatus.UNPROCESSABLE_CONTENT, "지금 계좌 상태에서는 처리할 수 없습니다"),
     ACCOUNT_BALANCE_REMAINING(HttpStatus.UNPROCESSABLE_CONTENT, "잔액이 남아 있어 해지할 수 없습니다"),
+    ACCOUNT_SUSPENDED(HttpStatus.UNPROCESSABLE_CONTENT, "정지된 계좌에서는 출금·이체할 수 없습니다"),
+    ACCOUNT_CLOSED(HttpStatus.UNPROCESSABLE_CONTENT, "해지된 계좌입니다"),
+    // 이체에서 받는 계좌 때문에 거부됐다. ACCOUNT_CLOSED 로 답하면 보내는 사람은 자기 계좌가 해지된 것인지 알 수 없다
+    TRANSFER_RECEIVER_CLOSED(HttpStatus.UNPROCESSABLE_CONTENT, "받는 계좌가 해지되어 이체할 수 없습니다"),
     // 같은 계좌의 다른 거래와 겹쳐 처리하지 못했다. 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다
     // 여러 트랜잭션으로 나뉘는 흐름(지급 보류 → 송금 등)에서는 앞 단계가 커밋됐을 수 있어 이 코드로 재시도를 안내하지 않는다
     CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
```

---

## 테스트 변경

| 파일 | 테스트 | 확인하는 것 |
|---|---|---|
| `AccountEntityTest` | `정지_계좌는_입금은_되고_출금은_거부한다` | 정지 계좌 입금 허용, 출금 `ACCOUNT_SUSPENDED`, 잔액 그대로 |
| | `해지_계좌는_입금도_출금도_거부한다` | 둘 다 `ACCOUNT_CLOSED` |
| | `거래할_수_없는_계좌면_금액보다_상태를_먼저_알린다` | 해지 계좌에 소수·null 금액, 정지 계좌에 음수 금액을 보내도 상태 오류 |
| `AccountServiceTest` | `정지_계좌에서_출금하면_ACCOUNT_SUSPENDED이고_원장을_쓰지_않는다` | 잔액·원장 그대로 |
| | `정지_계좌로_입금과_이체_받기는_된다` | 입금 100 + 이체 받기 300 |
| | `정지_계좌에서_이체를_보내면_ACCOUNT_SUSPENDED이고_두_계좌_모두_그대로다` | |
| | `해지_계좌로_입금하면_ACCOUNT_CLOSED이고_원장을_쓰지_않는다` | flush까지 해서 DB 제약 위반도 이 자리에서 드러나게 한다 |
| | `해지_계좌로_이체하면_TRANSFER_RECEIVER_CLOSED이고_보내는_계좌도_롤백된다` | 테스트 트랜잭션 밖(`NOT_SUPPORTED`)에서 실제 커밋 경계로 확인한다(서브 에이전트 지적: 테스트 트랜잭션 안에서는 flush 전이라 롤백을 증명하지 못한다) |
| | `받는_계좌가_해지됐으면_보내는_계좌_잔액보다_먼저_알린다` | 잔액 0원 → 해지 계좌로 이체하면 `TRANSFER_RECEIVER_CLOSED` |
| | `보내는_계좌가_정지되고_받는_계좌가_해지됐으면_보내는_계좌_상태를_먼저_알린다` | `ACCOUNT_SUSPENDED` |
| | `changeStatus`·`changeStatusCommitted` 도우미 | 상태 변경 서비스(③) 전이라 SQL로 바꾼다. 영속성 컨텍스트를 비우지 않으면 락 조회가 옛 상태를 돌려준다. 커밋용은 `TransactionTemplate`으로 감싼다(auto-commit이 꺼져 있다) |

---

## 검증

**재현 → 수정**

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 오류 코드가 없어 컴파일 오류 | `ACCOUNT_SUSPENDED`·`ACCOUNT_CLOSED` | 아래 실패가 드러남 |
| 정지 계좌 출금·이체 보내기가 **성공**(돈이 나감). 해지 계좌 입금·이체 받기는 `ERROR: … violates check constraint "ck_accounts_closed_zero_balance"`(Hibernate 예외, HTTP로는 500). 상태보다 금액을 먼저 봐 `INVALID_AMOUNT` | `deposit`·`withdraw`에 상태 검사 | 통과 |
| 해지 계좌로 이체: `ACCOUNT_CLOSED`(누구 계좌인지 모호). 잔액이 모자라면 `INSUFFICIENT_BALANCE`가 먼저 나옴 | `TRANSFER_RECEIVER_CLOSED`, 이체에서 두 계좌 상태를 먼저 확인 | 통과 |

**확인한 사실 (javac 25, 상수 하나를 빠뜨린 enum으로)**
- switch **식**: `error: the switch expression does not cover all possible input values`
- 화살표 switch **문**에서 바로 throw: 컴파일된다(빠뜨린 상태는 검사 없이 통과 → 출금 가능)
- 같은 switch 문에 `case null`을 더하면: `error: the switch statement does not cover all possible input values`. Java 21부터 `case null`이나 패턴이 있는 switch 문은 모든 값을 다뤄야 한다

**switch 모양 (사용자 질문 → 선택)**

사용자가 "오류 코드를 돌려받고 throw하지 말고 바로 throw해야 하지 않나"라고 물었다. 처음 코드는 컴파일 검사를 얻으려고 switch 식을 쓰는 우회였다. 선택지는 넷이었다.

| 방식 | 장점 | 단점 |
|---|---|---|
| 바로 throw + `case null` (선택) | 읽기 쉽고 컴파일 검사 유지 | `case null`이 왜 있는지 주석이 필요하다(지우면 검사가 사라진다) |
| 바로 throw + `default -> throw IllegalStateException` | 흔한 관용구. 모르는 상태는 실행 중 거부(안전한 쪽으로 실패) | 컴파일 검사 없음. 새 상태는 테스트로 잡아야 한다 |
| 바로 throw만 | 가장 짧다 | 새 상태를 빠뜨리면 그 상태에서 출금이 된다 |
| switch 식 → 오류 코드 → throw (처음 코드) | 컴파일 검사 | `null`이 "통과"라는 뜻이라 어색하다 |

**`./gradlew check`:** 종료 코드 0, 테스트 214개 통과(① 204개 + 10개)

**검토 결과** (서브 에이전트 + 내 검토, 새 원칙 기준)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 상태 × 연산, 이체 조합(정지→정상, 해지→아무 계좌, 정상→정지, 정상→해지, 정지→해지) 모두 정책과 맞다 | — |
| SHOULD IMPROVE | 받는 계좌 해지 오류가 `ACCOUNT_CLOSED`라 모호하다 | `TRANSFER_RECEIVER_CLOSED` |
| SHOULD IMPROVE | 이체에서 받는 계좌 상태를 보내는 계좌 잔액보다 늦게 본다 | 두 계좌 상태를 먼저 확인 |
| SHOULD IMPROVE | 해지 계좌 이체 테스트가 롤백이 아니라 "아직 flush 안 됨"을 확인하고 있었다 | `NOT_SUPPORTED`로 실제 커밋 경계 확인 |
| SHOULD IMPROVE | 처음 쓴 `rejectIfBlocked(switch …)`는 `null`이 "통과"라는 뜻이라 어색하다 | 이름 있는 메서드(`requireCanSend`, `canReceive`)로 바꿨다 |
| SHOULD IMPROVE (사용자 질문) | `requireCanSend`가 switch 식으로 오류 코드를 돌려받은 뒤 throw한다. 바로 throw하면 되지 않나 | 바로 throw + `case null`로 바꿨다(사용자 선택). 아래 "switch 모양" |
| ALTERNATIVE | 상태 패턴, 상태 기계 라이브러리, 서비스 검사, DB 트리거 | 위 "설계 선택" 참고 |
| ALTERNATIVE | 이체에서 상태를 미리 보고 `withdraw`·`deposit`이 다시 본다(같은 검사 두 번) | 검사는 메모리 비교라 비용이 없다. `withdraw`·`deposit`의 검사를 빼면 단독 입금·출금이 막히지 않는다 |
| DEFER | 정지 사유별 제한, 미결 거래·홀드 계좌의 해지 제한 | ROADMAP(이미 기록) |
| DEFER | 해지 계좌의 거래 내역 조회 허용 확인 | ④ HTTP 묶음 |
| KEEP | 상태 검사를 엔티티에 둔다(서비스 검사 대신) | 잔액을 바꾸는 길이 둘뿐이라 거기서 막으면 모든 경로가 막힌다 |
| KEEP | 오류 상태 코드 422 | ① 묶음과 같은 이유 |

---

## 바뀐 파일

```
 M CLAUDE.md
 M ROADMAP.md
 M docs/changes/08-account-status.md
 M src/main/java/com/pocketbank/account/domain/AccountEntity.java
 M src/main/java/com/pocketbank/account/domain/AccountService.java
 M src/main/java/com/pocketbank/shared/ErrorCode.java
 M src/test/java/com/pocketbank/account/domain/AccountEntityTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
?? docs/changes/08-account-status-2.md
```

## 남은 작업

- ③ 상태 변경 서비스(비관적 락 조회) + 해지·입금 동시 요청 테스트. ④ HTTP API(해지 계좌 거래 내역 조회 확인 포함). ⑤ 일일 이체 한도
