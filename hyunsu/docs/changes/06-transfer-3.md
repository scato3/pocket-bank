# 레슨 6 · ③ 이체 HTTP API (POST /api/accounts/{accountNumber}/transfers)

- 범위: 정문 `AccountApi.transfer`와 채널계 이체 엔드포인트. 실패는 전역 처리기가 `ApiResponse`로 응답한다. 레슨 6의 마지막 묶음
- 상태: 커밋 전
- 코드 파일 3개: 운영 `AccountApi`·`AccountController`, 테스트 `AccountControllerTest`

```json
// 보내는 계좌 잔액 1,000원에서 300원 이체 → HTTP 200 (받는 계좌 정보는 없다)
{ "code": "SUCCESS", "message": "...", "data": { "accountNumber": "100-...(보내는 계좌)", "balance": 700, ... } }
// 1,001원 → HTTP 422, 두 계좌 그대로
{ "code": "INSUFFICIENT_BALANCE", "message": "잔액이 부족합니다", "data": null }
```

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
--- a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
@@ -6,7 +6,7 @@ import org.springframework.stereotype.Component;
 
 // 계정계의 정문
 // 트랜잭션 경계는 서비스 메서드가 갖고 여기서는 전달만 한다. 여기에 readOnly 를 걸면 서비스가 읽기 전용
-// 트랜잭션에 합류해 개설·입금·출금의 쓰기가 실패한다 (AccountApiTest 가 개설·입금으로 확인)
+// 트랜잭션에 합류해 개설·입금·출금·이체의 쓰기가 실패한다 (AccountApiTest 가 개설·입금으로 확인)
 @Component
 public class AccountApi {
 
@@ -27,4 +27,8 @@ public class AccountApi {
     public AccountResult withdraw(String accountNumber, BigDecimal amount) {
         return accountService.withdraw(accountNumber, amount);
     }
+
+    public AccountResult transfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
+        return accountService.transfer(fromAccountNumber, toAccountNumber, amount);
+    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -49,14 +49,27 @@ class AccountController {
         return ApiResponse.success(AccountResponse.from(accountApi.withdraw(accountNumber, request.amount())));
     }
 
+    // 응답은 보내는 계좌의 결과다. 받는 사람의 이름·잔액은 보내는 사람에게 보여 줄 정보가 아니다
+    // 인증이 없어 계좌번호만 알면 남의 돈을 옮길 수 있고(레슨 22), 멱등키가 없어 다시 보내면 두 번 이체된다(레슨 9)
+    @PostMapping("/{accountNumber}/transfers")
+    ApiResponse<AccountResponse> transfer(
+            @PathVariable String accountNumber, @Valid @RequestBody TransferRequest request) {
+        return ApiResponse.success(
+                AccountResponse.from(accountApi.transfer(accountNumber, request.toAccountNumber(), request.amount())));
+    }
+
     record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}
 
-    // 아래 둘 모두 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
-    // 모양이 같아도 따로 둔다. 한쪽에 필드를 더할 때 다른 API 계약이 함께 바뀌지 않는다
+    // 아래 요청 모두 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
+    // 입금·출금은 모양이 같아도 따로 둔다. 한쪽에 필드를 더할 때 다른 API 계약이 함께 바뀌지 않는다
     record DepositRequest(@NotNull @Positive BigDecimal amount) {}
 
     record WithdrawalRequest(@NotNull @Positive BigDecimal amount) {}
 
+    record TransferRequest(
+            @NotBlank String toAccountNumber,
+            @NotNull @Positive BigDecimal amount) {}
+
     // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
     record AccountResponse(
             String accountNumber, String ownerName, BigDecimal balance, AccountStatus status, Instant openedAt) {
```

- `AccountApi.transfer`: 채널계가 부를 정문. 전달만 한다. 정문 주석의 "readOnly를 걸면 쓰기가 실패한다"에 이체를 넣었다
- `AccountController.transfer`: 입금·출금과 같은 모양이다. 응답은 보내는 계좌의 결과만 담는다. 가장 큰 위험(인증 없음 22, 멱등키 없음 9)을 레슨 번호와 함께 주석에 적었다
- `TransferRequest`: 받는 계좌 `@NotBlank`, 금액 `@NotNull @Positive`. 소수·최댓값은 엔티티가 거부한다는 공통 주석을 "아래 요청 모두"로 넓혔다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 이체하면 200, `data`는 보내는 계좌(잔액 700), 응답에 받는 사람 이름·계좌번호 없음, DB 잔액 700/300 |
| | 1,001원 이체는 422 `INSUFFICIENT_BALANCE`, `data` null, 두 계좌 그대로 |
| | 같은 계좌로 이체는 400 `SAME_ACCOUNT_TRANSFER`, `data` null, 잔액 그대로 |
| | 받는 계좌가 없으면 404 `ACCOUNT_NOT_FOUND`, `data` null, 응답에 계좌번호 없음, 보내는 계좌 그대로 |
| | 보내는 계좌가 없으면(먼저 잠그는 쪽이 없는 경우) 404 `ACCOUNT_NOT_FOUND`, 받는 계좌 그대로 |
| | 금액 null·음수는 400 `INVALID_REQUEST`, 소수·최댓값 초과·`1E+2147483647`은 400 `INVALID_AMOUNT`, 두 계좌 그대로 |
| | 받는 계좌 없음·공백, 금액 없음·0은 400 `INVALID_REQUEST`, 잔액 그대로 |
| | 헬퍼 `openAccount(이름)`, `expectTransfer(상태, code)`(Map이나 JSON 문자열) 추가 |

## 검증

- 재현: 엔드포인트 없이 테스트를 먼저 쓰자 5개 실패. 모든 이체 요청이 404 `NOT_FOUND`(없는 API)
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 166개 통과(실패·에러 0, 서브 에이전트 반영 후)
- 레슨 6 통과 기준(ROADMAP): 동시 양방향 이체 100건 후 두 계좌 잔액 합계 그대로·데드락 없음(②), 이체는 "차변 고객예금(보내는 계좌) / 대변 고객예금(받는 계좌)" 전표 하나(①) 모두 테스트로 확인

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 없음. 입금·출금과 같은 구조, 엔티티를 응답에 내보내지 않음, 레슨 6 통과 기준 충족(데드락도 409로) | — |
| should | ROADMAP의 "가장 위험" 메모가 출금만 말한다. 이체는 남의 돈을 자기 계좌로 옮길 수 있어 더 직접적이다 | "출금·이체"로 넓힘 |
| should | 이체로도 계좌 존재를 캐낼 수 있다(잔액 0원 계좌에서 1원 이체 → 있으면 422, 없으면 404, 돈은 안 움직임). 이체 응답에도 피해자 이름·잔액이 실린다 | ROADMAP 미뤄 둔 것에 기록. 레슨 4 결정대로 숨기지 않고 22·23에서 막는다 |
| should | ROADMAP 레슨 6 개념 줄이 "계좌 ID 오름차순"으로 구현(계좌번호 순서)과 다르다 | 계좌번호 순서로 고침 |
| should | 보내는 계좌가 없는 경우를 HTTP로 확인하지 않는다 | 테스트 추가 |
| should | 금액 검증 테스트가 출금보다 얇다 | null·음수·소수·최댓값 초과·큰 지수 추가 |
| nit | 테스트와 컨트롤러에 같은 주석 | 테스트 쪽 삭제 |
| nit | "출금과 같다"는 다른 주석을 가리키기만 한다 | 레슨 번호와 함께 직접 적음 |
| nit | "모양이 같아도 따로 둔다"의 범위가 흐려졌다 | "입금·출금은"으로 |
| nit | 같은 계좌·받는 계좌 없음 테스트에 `data` null 확인이 없다 | 추가 |
| nit | 받는 계좌번호 길이·형식 검증, 이체에서 어색한 `BALANCE_LIMIT_EXCEEDED` 문구 | 레슨 10(입력 검증·메시지)에서 |

## 바뀐 파일

- `src/main/java/com/pocketbank/account/AccountApi.java`
- `src/main/java/com/pocketbank/channel/api/AccountController.java`
- `src/test/java/com/pocketbank/channel/api/AccountControllerTest.java`
- `ROADMAP.md`(레슨 6 ✅, 현재 위치), `docs/changes/06-transfer.md`, 이 문서

## 남은 작업

- 레슨 7 거래 내역 조회
- 레슨 9 멱등키, 레슨 22 인증(이체 API도 지금 인증 없이 열려 있다), 받는 분 확인(수취인 조회)·계좌 열거 대책은 22·23
