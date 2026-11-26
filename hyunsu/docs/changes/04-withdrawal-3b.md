# 레슨 4 · ③-b 출금 HTTP API (POST /api/accounts/{accountNumber}/withdrawals, 잔액 부족은 422)

- 범위: 채널계 컨트롤러에 출금 엔드포인트와 `WithdrawalRequest`를 추가한다. 계정계 정문 `AccountApi.withdraw`(③-a)를 부르고, 실패는 전역 처리기가 `ApiResponse`로 응답한다. 레슨 4의 마지막 묶음
- 상태: 커밋 전
- 코드 파일 2개: 운영 `AccountController`, 테스트 `AccountControllerTest`

```json
// 잔액 1,000원에서 300원 출금 → HTTP 200
{ "code": "SUCCESS", "message": "...", "data": { "accountNumber": "100-...", "balance": 700, ... } }
// 1,001원 출금 → HTTP 422, 잔액 1,000원 그대로
{ "code": "INSUFFICIENT_BALANCE", "message": "잔액이 부족합니다", "data": null }
```

---

## 운영 코드

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -42,11 +42,21 @@ class AccountController {
         return ApiResponse.success(AccountResponse.from(accountApi.deposit(accountNumber, request.amount())));
     }
 
+    // 인증이 없어 계좌번호만 알면 누구나 출금한다(레슨 22). 멱등키도 없어 같은 요청을 다시 보내면 두 번 출금된다(레슨 9)
+    @PostMapping("/{accountNumber}/withdrawals")
+    ApiResponse<AccountResponse> withdraw(
+            @PathVariable String accountNumber, @Valid @RequestBody WithdrawalRequest request) {
+        return ApiResponse.success(AccountResponse.from(accountApi.withdraw(accountNumber, request.amount())));
+    }
+
     record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}
 
-    // 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
+    // 아래 둘 모두 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
+    // 모양이 같아도 따로 둔다. 한쪽에 필드를 더할 때 다른 API 계약이 함께 바뀌지 않는다
     record DepositRequest(@NotNull @Positive BigDecimal amount) {}
 
+    record WithdrawalRequest(@NotNull @Positive BigDecimal amount) {}
+
     // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
     record AccountResponse(
             String accountNumber, String ownerName, BigDecimal balance, AccountStatus status, Instant openedAt) {
```

- `withdraw`: 입금 엔드포인트와 같은 모양이다. 잔액 부족·없는 계좌·금액 오류는 모두 `BusinessException`이라 컨트롤러에 오류 처리 코드가 없다. 가장 큰 함정(인증 없음, 멱등키 없음)을 주석에 남겼다
- `WithdrawalRequest`: 입금과 같은 검증(`@NotNull @Positive`)이지만 따로 둔다. 한쪽에 필드가 붙어도 다른 API 계약이 바뀌지 않는다
- 요청 record 주석: 소수·최댓값을 엔티티가 거부한다는 설명과 따로 두는 이유를 두 record 위에 한 번만 적었다

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `AccountControllerTest` | 출금하면 200, `SUCCESS`, `data.balance` 700, DB 잔액 700 |
| | 1,001원 출금은 422 `INSUFFICIENT_BALANCE`, 고정 문구, `data` null, 잔액 1,000 그대로 |
| | `{}`·null·0·−1000은 400 `INVALID_REQUEST`, 100.5·최댓값 초과·`1E+2147483647`은 400 `INVALID_AMOUNT`, 잔액 그대로 |
| | 없는 계좌 출금은 404 `ACCOUNT_NOT_FOUND`, `data` null, 응답에 계좌번호 없음 |
| | 헬퍼 `expectWithdrawal(상태, code)` 추가(응답 본문을 돌려줘 추가 확인에 쓴다) |

## 검증

- 재현: 엔드포인트 없이 테스트를 먼저 쓰자 7개 실패. 모든 출금 요청이 404 `NOT_FOUND`(없는 API)였다. 없는 계좌 테스트도 `ACCOUNT_NOT_FOUND`가 아니라 `NOT_FOUND`라서 실패했다(둘을 `code`로 구분한다)
- 수정 후: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 140개 통과(실패·에러 0, 서브 에이전트 반영 후)
- 레슨 4 통과 기준(ROADMAP): 잔액 부족 422 + `INSUFFICIENT_BALANCE`, 잔액 변화 없음(이 묶음), 출금 전표 "차변 고객예금 / 대변 현금"(②-b), 차대 일치 트리거와 원장 ↔ 잔액 대사(③-a 커밋 테스트) 모두 테스트로 확인

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 묶음 보고서·레슨 문서가 갱신되지 않았다 | 리뷰가 본 시점 이후 작성(이 문서, 레슨 문서 2-13·Q16) |
| should | 출금 금액 테스트가 입금보다 좁다(null, 최댓값 초과, `1E+2147483647`이 HTTP 경로에서 500이 아니라 400인지) | 세 값 추가 |
| should | 없는 계좌 404 테스트가 `data` null을 보지 않는다 | 추가 |
| nit | 원장·대사는 HTTP가 아니라 서비스 테스트가 본다 | 그대로. 컨트롤러는 위임만 하고 ③-a 커밋 테스트가 대사까지 본다 |
| nit | 잔액 전부 출금(경계) HTTP 테스트가 없다 | 그대로. `AccountEntityTest`의 "잔액과 같은 금액은 출금할 수 있다"가 덮는다 |
| nit | `WithdrawalRequest` 주석의 "비밀번호·메모 등"은 정해지지 않은 계획이다 | 예시를 빼고 이유만 남김 |
| nit | "입금·출금 모두" 주석이 `DepositRequest` 위에만 있다 | "아래 둘 모두"로 두 record 위에 |
| nit | 가장 큰 함정(인증 없는 출금)이 코드에 없다 | 출금 엔드포인트 주석에 "(레슨 22)"와 함께 적음 |
| nit | ROADMAP의 응답 노출 문장이 입금만 말한다 | "입금·출금"으로 |

## 바뀐 파일

- `src/main/java/com/pocketbank/channel/api/AccountController.java`
- `src/test/java/com/pocketbank/channel/api/AccountControllerTest.java`
- `ROADMAP.md`(레슨 4 ✅, 현재 위치, 인증 없는 출금을 미뤄 둔 것에 기록), `docs/changes/04-withdrawal.md`, 이 문서

## 남은 작업

- 레슨 5: 동시 출금 lost update 재현 → 비관적 락
- 레슨 9 멱등키, 레슨 10 금액 오류 `code` 통일·거부 사유 로그·계좌번호 형식 검증, 레슨 22 인증(출금 API가 지금 인증 없이 열려 있다)
