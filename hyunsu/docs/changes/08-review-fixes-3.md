# 레슨 8 · 전수 검토 개선 R3 — 계정계 enum과 채널계 응답 enum 분리

- 범위: `AccountController`의 응답 record가 계정계 enum 대신 API 전용 enum(`AccountResponse.Status`, `TransactionsResponse.Type`)을 쓰고, `default` 없는 switch 식으로 옮긴다. JSON 값은 그대로
- 상태: 커밋 전
- 코드 파일 2개(운영 `AccountController`, 새 테스트 `AccountResponseMappingTest`)

---

## 설계 선택

1. **문제:** 응답 record가 계정계 enum(`AccountStatus`, `TransactionPage.Type`)을 그대로 실었다. 계정계에서 상수 이름을 바꾸면(예: `CLOSED` → `TERMINATED`) 클라이언트가 받는 JSON 값이 컴파일 오류 없이 바뀐다. "계정계 결과가 바뀌어도 API 응답은 따로 관리한다"는 기존 주석과도 맞지 않았다.
2. **추천(구현):** 응답 record 안에 API 전용 enum을 두고 `from(계정계 enum)`을 `default` 없는 switch 식으로 쓴다. 계정계에 값이 늘면 매핑에서 컴파일 오류가 나서 "API에 어떤 값으로 내보낼지" 정하게 된다.
3. **대안**
   - `String status = result.status().name()`: 가장 짧다. 계약이 문자열에 숨어, 계정계 이름이 바뀌어도 아무것도 깨지지 않는다(지금 문제와 같다).
   - 계정계 enum에 `@JsonValue`로 API 값을 붙이기: 계정계가 API 모양을 알게 되어 "계정계는 누가 부르는지 몰라야 한다"는 모듈 원칙에 어긋난다.
   - MapStruct 같은 매핑 라이브러리: 매핑이 7개뿐이라 의존성과 애너테이션 처리기를 늘릴 근거가 약하다.
   - enum을 별도 파일(`AccountStatusResponse.java`)로: 지금은 `AccountResponse.Status`처럼 소속이 이름에 드러나는 중첩이 읽기 쉽다. 컨트롤러가 커지면 뺀다.
4. **바꿀 시점:** API 값이 계정계 값과 달라져야 할 때(예: 클라이언트에는 `SUSPENDED`·`CLOSED`를 `UNAVAILABLE` 하나로 보여 주기) 이 매핑만 고치면 된다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index 1d8e774..f3a2759 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -93,12 +93,32 @@ class AccountController {
             @NotNull @Positive BigDecimal amount) {}
 
     // 계정계 결과를 그대로 내보내지 않고 API 전용 형식으로 옮긴다. 계정계 결과가 바뀌어도 API 응답은 따로 관리한다
+    // enum 도 API 전용을 둔다. 계정계 enum 을 그대로 실으면 계정계에서 상수 이름을 바꿀 때 JSON 값이 함께 바뀐다
+    // 매핑은 default 없는 switch 식이라 계정계에 값이 늘면 여기서 컴파일 오류가 난다(API 값을 정하라는 신호)
     record AccountResponse(
-            String accountNumber, String ownerName, BigDecimal balance, AccountStatus status, Instant openedAt) {
+            String accountNumber, String ownerName, BigDecimal balance, Status status, Instant openedAt) {
 
         static AccountResponse from(AccountResult result) {
             return new AccountResponse(
-                    result.accountNumber(), result.ownerName(), result.balance(), result.status(), result.openedAt());
+                    result.accountNumber(),
+                    result.ownerName(),
+                    result.balance(),
+                    Status.from(result.status()),
+                    result.openedAt());
+        }
+
+        enum Status {
+            ACTIVE,
+            SUSPENDED,
+            CLOSED;
+
+            static Status from(AccountStatus status) {
+                return switch (status) {
+                    case ACTIVE -> ACTIVE;
+                    case SUSPENDED -> SUSPENDED;
+                    case CLOSED -> CLOSED;
+                };
+            }
         }
     }
 
@@ -107,11 +127,27 @@ class AccountController {
         static TransactionsResponse from(TransactionPage page, String nextCursor) {
             return new TransactionsResponse(
                     page.items().stream()
-                            .map(item -> new Item(item.type(), item.amount(), item.postedAt()))
+                            .map(item -> new Item(Type.from(item.type()), item.amount(), item.postedAt()))
                             .toList(),
                     nextCursor);
         }
 
-        record Item(TransactionPage.Type type, BigDecimal amount, Instant postedAt) {}
+        record Item(Type type, BigDecimal amount, Instant postedAt) {}
+
+        enum Type {
+            DEPOSIT,
+            WITHDRAWAL,
+            TRANSFER_IN,
+            TRANSFER_OUT;
+
+            static Type from(TransactionPage.Type type) {
+                return switch (type) {
+                    case DEPOSIT -> DEPOSIT;
+                    case WITHDRAWAL -> WITHDRAWAL;
+                    case TRANSFER_IN -> TRANSFER_IN;
+                    case TRANSFER_OUT -> TRANSFER_OUT;
+                };
+            }
+        }
     }
 }
```

---

## 테스트 변경

| 파일 | 테스트 | 확인하는 것 |
|---|---|---|
| `AccountResponseMappingTest`(새 파일) | `계좌_상태를_API_값으로_옮긴다` (3개) | 각 상태를 Jackson으로 직렬화한 JSON 문자열(`"SUSPENDED"` 등). 정지·해지 계좌는 아직 HTTP로 만들 수 없어(④) 여기서 고정한다 |
| | `거래_종류를_API_값으로_옮긴다` (4개) | 거래 종류 4개의 JSON 문자열 |
| | `API_값은_약속한_것만_있다` | API enum 값 목록 전체. 상수를 더하거나 지우면 실패한다 |

- 첫 버전은 `name()`만 비교했다. 서브 에이전트 지적: 누가 `@JsonValue`를 붙여 JSON 값이 바뀌어도 통과한다. 그래서 Jackson 3 `JsonMapper`로 직렬화한 문자열을 비교하고, 값 목록 전체를 계약으로 고정했다.
- 기존 HTTP 테스트(`AccountControllerTest`의 `$.data.status == "ACTIVE"`, 거래 종류 4개)가 그대로 통과해 실제 응답 JSON도 같다.

## 검증

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| API 전용 enum이 없어 컴파일 오류(응답이 계정계 enum을 그대로 씀) | `AccountResponse.Status`, `TransactionsResponse.Type` + switch 매핑 | 통과 |

**`./gradlew check`:** 종료 코드 0, 테스트 222개 통과(214 + 8)

**검토 결과** (서브 에이전트)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. `@JsonValue`·`@JsonFormat`·`WRITE_ENUMS_USING_TO_STRING`·`spring.jackson` 설정이 없어 JSON은 `name()`이고 값이 같다 | — |
| SHOULD IMPROVE | 매핑 테스트가 `name()`만 비교해 직렬화를 검증하지 않는다. 값 목록 전체도 고정하면 좋다 | 반영 |
| ALTERNATIVE | enum 별도 파일 | 보류(위 설계 선택) |
| KEEP | `default` 없는 switch 식, 다른 응답·오류 응답에 계정계 enum이 새지 않음(`ErrorCode`는 shared, 오류 data는 `traceId`뿐) | — |

## 바뀐 파일

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/channel/api/AccountController.java
?? docs/changes/08-review-fixes-3.md
?? src/test/java/com/pocketbank/channel/api/AccountResponseMappingTest.java
```

## 남은 작업

R4 설정·빌드 → R5 테스트 컨텍스트 → R6 테스트 헬퍼·신뢰성
