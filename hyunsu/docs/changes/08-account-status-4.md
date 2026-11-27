# 레슨 8 · ④ 정지·정지 해제·해지 HTTP API

- 범위: 정문 `AccountApi.suspend`·`reactivate`·`close`(전달만), `POST /api/accounts/{accountNumber}/suspend|reactivate|close`
- 상태: 커밋 전
- 코드 파일 3개(운영 `AccountApi`·`AccountController`, 테스트 `AccountControllerTest`)

---

## 설계 선택: 엔드포인트 모양

```
POST /api/accounts/{accountNumber}/suspend      → 200 { data: { …, status: "SUSPENDED" } }
POST /api/accounts/{accountNumber}/reactivate   → 200 { data: { …, status: "ACTIVE" } }
POST /api/accounts/{accountNumber}/close        → 200 { data: { …, status: "CLOSED" } }
```

1. **해결하려는 문제:** 프론트가 계좌를 정지·정지 해제·해지하고, 거부 이유(`code`)와 바뀐 계좌를 받는다.
2. **추천(구현): 동작 하위 경로 + POST.** 전이마다 규칙이 달라(해지는 잔액 0원, 정지 중 해지 불가) 동작을 URL에 드러낸다. 결제 API에서 흔한 모양이다(예: Stripe `POST /v1/payment_intents/{id}/cancel`). 본문이 없고 응답은 기존 `AccountResponse`.
3. **다른 방식과 판단**

| 방식 | 장점 | 단점 / 판단 |
|---|---|---|
| `PATCH /api/accounts/{no}` + `{"status": "SUSPENDED"}` | 자원 하나로 끝난다 | 값만 바꾸는 것처럼 보이지만 전이 규칙이 있다. 허용하지 않는 값 검증이 따로 필요하고 해지 사유 같은 필드를 붙이기 어렵다 |
| `PUT` / `DELETE /api/accounts/{no}/suspension` (정지를 하위 자원으로) | REST에 가깝고, PUT·DELETE는 HTTP에서 멱등이라 다시 보내도 결과가 같다 | 지금 규칙은 "같은 상태로 바꾸기 거부"(① 사용자 결정)라 PUT 두 번째가 422가 되어 멱등 약속과 맞지 않는다. 해지는 `DELETE /accounts/{no}`가 되기 쉬운데 계좌 행을 지우는 것으로 읽힌다(해지는 원장을 남긴다) |
| `PUT /api/accounts/{no}/status` | 상태 하나를 다루는 자원 | PATCH와 같은 문제 + PUT 멱등 문제 |

4. **바꿀 시점:** 아래 "재시도" 문제를 레슨 9(멱등키)에서 다룰 때, 같은 상태로 다시 요청하면 200(변화 없음)으로 답할지 다시 정한다. 그때 PUT/DELETE 하위 자원 방식도 다시 볼 수 있다.

**알아 둘 점(DEFER)**
- **재시도:** 정지 요청이 타임아웃 뒤 다시 오면, 첫 요청은 이미 정지했는데 두 번째는 422 `INVALID_STATUS_TRANSITION`을 받아 클라이언트가 실패로 오해할 수 있다(서브 에이전트 지적). 같은 상태로 바꾸기를 거부하는 것은 ① 사용자 결정이라 지금 바꾸지 않고, 레슨 9 멱등키의 재현 사례로 넘긴다.
- **인증:** 지금은 계좌번호만 알면 누구나 남의 계좌를 정지·해지한다. 실제로는 정지는 은행 직원·사고 신고 절차, 해지는 본인 인증 뒤에 한다(레슨 22).

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
index 3319124..5e66a29 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
@@ -35,6 +35,18 @@ public class AccountApi {
         return accountService.transfer(fromAccountNumber, toAccountNumber, amount);
     }
 
+    public AccountResult suspend(String accountNumber) {
+        return accountService.suspend(accountNumber);
+    }
+
+    public AccountResult reactivate(String accountNumber) {
+        return accountService.reactivate(accountNumber);
+    }
+
+    public AccountResult close(String accountNumber) {
+        return accountService.close(accountNumber);
+    }
+
     public TransactionPage transactions(String accountNumber, Long cursor, int size) {
         return transactionHistoryQuery.findPage(accountNumber, cursor, size);
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index f3a2759..0158e26 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -66,6 +66,24 @@ class AccountController {
                 AccountResponse.from(accountApi.transfer(accountNumber, request.toAccountNumber(), request.amount())));
     }
 
+    // 상태 변경은 동작마다 경로를 둔다. 전이마다 규칙이 달라(해지는 잔액 0원) PATCH {status} 로 값만 바꾸는 모양이 맞지 않고,
+    // DELETE /accounts/{no} 는 계좌 행을 지우는 것으로 읽히는데 해지는 원장을 남긴다
+    // 인증이 없어 계좌번호만 알면 누구나 정지·해지한다. 실제로는 정지는 은행 직원·사고 신고, 해지는 본인 인증 뒤에 한다(레슨 22)
+    @PostMapping("/{accountNumber}/suspend")
+    ApiResponse<AccountResponse> suspend(@PathVariable String accountNumber) {
+        return ApiResponse.success(AccountResponse.from(accountApi.suspend(accountNumber)));
+    }
+
+    @PostMapping("/{accountNumber}/reactivate")
+    ApiResponse<AccountResponse> reactivate(@PathVariable String accountNumber) {
+        return ApiResponse.success(AccountResponse.from(accountApi.reactivate(accountNumber)));
+    }
+
+    @PostMapping("/{accountNumber}/close")
+    ApiResponse<AccountResponse> close(@PathVariable String accountNumber) {
+        return ApiResponse.success(AccountResponse.from(accountApi.close(accountNumber)));
+    }
+
     // 커서가 없으면 최근 거래부터. 다음 쪽은 응답의 nextCursor 를 그대로 보낸다
     // size 를 여기서 거르지 않으면 계정계 검사(IllegalArgumentException)가 500 으로 나간다(재현 기록: 07-transaction-history-3b.md)
     // 인증이 없어 계좌번호만 알면 누구나 내역을 본다(레슨 22)
```

## 재현 → 수정

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| 새 HTTP 테스트 8개가 404(경로 없음), 없는 계좌는 `NOT_FOUND`(경로 없음 코드) | 정문 메서드 + 컨트롤러 엔드포인트 | 통과 |

- **회귀 테스트(재현 아님):** "해지한 계좌의 거래 내역은 볼 수 있다"는 고치기 전에도 내역 조회가 상태를 보지 않아 통과할 수 있는 확인이다. ② 묶음에서 미뤄 둔 "해지 계좌 조회 허용"을 HTTP로 고정해, 나중에 조회에 상태 검사를 넣다가 막히는 일을 잡는다.

## 테스트 변경

| 테스트 | 확인하는 것 |
|---|---|
| `정지하면_출금은_422_입금은_200이고_정지를_풀면_다시_출금된다` | 정지 → 출금 422 `ACCOUNT_SUSPENDED`, 입금 200, 정지 해제 → 출금 200, 잔액 1,400 |
| `해지한_계좌는_입금도_이체_받기도_안_되지만_거래_내역은_볼_수_있다` | 입금·출금 뒤 해지 → 입금 422 `ACCOUNT_CLOSED`, 이체 받기 422 `TRANSFER_RECEIVER_CLOSED`, 내역 200(출금·입금 2건) |
| `잔액이_남은_계좌를_해지하면_422_ACCOUNT_BALANCE_REMAINING이고_계좌는_그대로다` | 거부 뒤 출금이 되는 것으로 계좌가 그대로인지 확인 |
| `허용하지_않는_상태_변경은_422_INVALID_STATUS_TRANSITION을_돌려준다` (4개) | 정상 → 정지 해제, 정지 → 정지, 정지 → 해지, 해지 → 정지 해제 |
| `없는_계좌의_상태를_바꾸면_404_ACCOUNT_NOT_FOUND이고_계좌번호가_응답에_없다` (3개) | 세 동작 모두 |

## 검증

- **`./gradlew check`:** 종료 코드 0, 테스트 261개 통과(251 + 10)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 본문 없는 POST라 415가 나지 않는다(`@RequestBody`·`consumes` 없음), 오류는 `BusinessException` → `ErrorCode` 경로, 정문 패턴 동일 | — |
| SHOULD IMPROVE | 주석 "응답은 바뀐 계좌다"는 반환 타입을 다시 적은 것 | 삭제 |
| SHOULD IMPROVE | 내역 조회 확인은 재현이 아니라 회귀 테스트로 적을 것 | 위에 구분 |
| SHOULD IMPROVE | HTTP 층에 "정지 중 해지", "해지 계좌 정지 해제" 거부가 없다 | 두 경우 추가 |
| ALTERNATIVE | PUT/DELETE 하위 자원(멱등), 같은 상태 재요청에 200 | 위 표와 "알아 둘 점" |
| DEFER | 재시도 안전(멱등키) → 레슨 9, 인증 → 레슨 22 | ROADMAP |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/08-account-status.md
 M src/main/java/com/pocketbank/account/AccountApi.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
?? docs/changes/08-account-status-4.md
```

## 남은 작업

⑤ 일일 이체 한도(한국 날짜 하루, 계좌당 500만 원, 이체 보내기만, 락 안에서 원장으로 집계, 동시 이체로 한도 초과 재현)
