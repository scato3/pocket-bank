# 레슨 7 · ③-b 거래 내역 HTTP API (`GET /api/accounts/{accountNumber}/transactions`)

- 범위: 계정계 정문 `AccountApi.transactions`(전달만), 채널계 `GET /api/accounts/{accountNumber}/transactions?cursor=&size=`(③-a `CursorCodec`으로 커서 암·복호화, 쪽 크기 검증), 쪽 크기 상한을 계정계 공개 상수 하나로
- 상태: 커밋 전
- 코드 파일 8개(운영 5, 테스트 3). 한도(2~3개)를 넘은 이유
  - 운영 `TransactionPage`·`TransactionHistoryQuery`는 쪽 크기 상한(100)을 상수 하나로 합친 것이다. 서브 에이전트 검증의 권고를 받아들였고, 각 몇 줄이다. 채널계 `@Max`와 계정계 검사의 값이 어긋나면 500이 난다
  - `package-info`는 주석만 바꿨다(공개 타입 목록)
  - 테스트 `AccountControllerErrorTest`는 웹 슬라이스(`@WebMvcTest`)가 `CursorCodec` 빈을 찾지 못해 컨텍스트가 뜨지 않아서 고쳤다(`@Import` 한 줄)

---

## 운영 코드

- `AccountApi`: 정문은 전달만 한다. 트랜잭션(`readOnly = true`)은 `TransactionHistoryQuery.findPage`가 갖는다. 정문에 `@Transactional`을 걸지 않는 이유는 기존 주석 그대로다
- `AccountController.transactions`
  - 커서가 없으면 코덱을 부르지 않고 첫 쪽을 읽는다. 커서가 있으면 이 계좌번호로 복호화한다. 다른 계좌 커서, 변조, 형식 오류, 빈 값(`?cursor=`)은 모두 400 `INVALID_CURSOR`다
  - 다음 쪽이 있을 때만 줄 id를 암호화해 `nextCursor`로 내보내고, 마지막 쪽이면 `null`이다
  - 응답 `Item`은 종류·금액·시각(`Instant`, `Z`)만 담는다. 원장 줄 id와 상대 계좌는 싣지 않는다
  - `size`는 기본 20, `@Min(1) @Max(TransactionPage.MAX_SIZE)`. 거르지 않으면 계정계의 `IllegalArgumentException`이 500 + ERROR 로그로 나간다(아래 재현)
- `TransactionPage.MAX_SIZE`: 쪽 크기 상한. 채널계 `@Max`(어노테이션 값이라 컴파일 상수여야 한다)와 계정계 검사가 같이 쓴다. 전에는 `TransactionHistoryQuery.MAX_PAGE_SIZE`(package-private)라 채널계가 참조할 수 없었다

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
index 7eef1cc..3319124 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/AccountApi.java
@@ -1,6 +1,7 @@
 package com.pocketbank.account;
 
 import com.pocketbank.account.domain.AccountService;
+import com.pocketbank.account.domain.TransactionHistoryQuery;
 import java.math.BigDecimal;
 import org.springframework.stereotype.Component;
 
@@ -11,9 +12,11 @@ import org.springframework.stereotype.Component;
 public class AccountApi {
 
     private final AccountService accountService;
+    private final TransactionHistoryQuery transactionHistoryQuery;
 
-    AccountApi(AccountService accountService) {
+    AccountApi(AccountService accountService, TransactionHistoryQuery transactionHistoryQuery) {
         this.accountService = accountService;
+        this.transactionHistoryQuery = transactionHistoryQuery;
     }
 
     public AccountResult open(String ownerName) {
@@ -31,4 +34,8 @@ public class AccountApi {
     public AccountResult transfer(String fromAccountNumber, String toAccountNumber, BigDecimal amount) {
         return accountService.transfer(fromAccountNumber, toAccountNumber, amount);
     }
+
+    public TransactionPage transactions(String accountNumber, Long cursor, int size) {
+        return transactionHistoryQuery.findPage(accountNumber, cursor, size);
+    }
 }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java b/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
index f66e26a..7e30486 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/TransactionPage.java
@@ -8,6 +8,9 @@ import java.util.List;
 // nextCursor 는 원장 줄 id(내부 id)다. 은행 전체 거래량을 짐작할 수 있어 외부에 내보낼 모양은 채널계에서 정한다(레슨 7 ③)
 public record TransactionPage(List<Item> items, Long nextCursor) {
 
+    // 쪽 크기 상한. 채널계 요청 검증(@Max)과 계정계 검사가 같은 값을 쓴다
+    public static final int MAX_SIZE = 100;
+
     public TransactionPage {
         items = List.copyOf(items);
     }
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
index c4d11b8..2b5a48c 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
@@ -22,8 +22,6 @@ import org.springframework.transaction.annotation.Transactional;
 @Component
 public class TransactionHistoryQuery {
 
-    static final int MAX_PAGE_SIZE = 100;
-
     private static final QJournalLineEntity line = QJournalLineEntity.journalLineEntity;
     private static final QJournalEntryEntity entry = QJournalEntryEntity.journalEntryEntity;
 
@@ -39,8 +37,8 @@ public class TransactionHistoryQuery {
     @Transactional(readOnly = true)
     public TransactionPage findPage(String accountNumber, Long cursor, int size) {
         // 0 이면 빈 쪽에서 마지막 줄을 꺼내다 실패하고, 음수면 QueryDSL 이 limit 에서 예외를 던진다. 고객 입력 검증은 채널계가 먼저 한다
-        if (size < 1 || size > MAX_PAGE_SIZE) {
-            throw new IllegalArgumentException("size must be between 1 and " + MAX_PAGE_SIZE);
+        if (size < 1 || size > TransactionPage.MAX_SIZE) {
+            throw new IllegalArgumentException("size must be between 1 and " + TransactionPage.MAX_SIZE);
         }
         // 읽기만 하므로 락 없이 찾는다(잔액을 바꾸는 곳만 락 조회를 쓴다)
         long accountId = accountRepository
diff --git a/hyunsu/src/main/java/com/pocketbank/account/package-info.java b/hyunsu/src/main/java/com/pocketbank/account/package-info.java
index 7d58a1a..031a87c 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/package-info.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/package-info.java
@@ -2,7 +2,7 @@
  * 계정계 (account) — 계좌 · 잔액 · 원장. 돈의 "정답"을 가진 모듈.
  *
  * <ul>
- *   <li>이 패키지 바로 아래(루트)의 public 타입만 다른 모듈에 공개된다 (AccountApi, AccountResult, AccountStatus)
+ *   <li>이 패키지 바로 아래(루트)의 public 타입만 다른 모듈에 공개된다 (AccountApi, AccountResult, AccountStatus, TransactionPage)
  *   <li>다른 모듈은 계정계에 일을 시킬 때 정문인 AccountApi 만 쓴다
  *   <li>하위 패키지(domain 등)는 모듈 내부. 다른 모듈이 직접 쓰면 ModularityTest 가 실패한다
  *   <li>다른 모듈(channel · external)에 의존하지 않는다. 계정계는 누가 부르는지 몰라야 한다
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
index e66af58..1d8e774 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/AccountController.java
@@ -3,19 +3,25 @@ package com.pocketbank.channel.api;
 import com.pocketbank.account.AccountApi;
 import com.pocketbank.account.AccountResult;
 import com.pocketbank.account.AccountStatus;
+import com.pocketbank.account.TransactionPage;
 import com.pocketbank.shared.ApiResponse;
 import jakarta.validation.Valid;
+import jakarta.validation.constraints.Max;
+import jakarta.validation.constraints.Min;
 import jakarta.validation.constraints.NotBlank;
 import jakarta.validation.constraints.NotNull;
 import jakarta.validation.constraints.Positive;
 import jakarta.validation.constraints.Size;
 import java.math.BigDecimal;
 import java.time.Instant;
+import java.util.List;
 import org.springframework.http.HttpStatus;
+import org.springframework.web.bind.annotation.GetMapping;
 import org.springframework.web.bind.annotation.PathVariable;
 import org.springframework.web.bind.annotation.PostMapping;
 import org.springframework.web.bind.annotation.RequestBody;
 import org.springframework.web.bind.annotation.RequestMapping;
+import org.springframework.web.bind.annotation.RequestParam;
 import org.springframework.web.bind.annotation.ResponseStatus;
 import org.springframework.web.bind.annotation.RestController;
 
@@ -24,9 +30,11 @@ import org.springframework.web.bind.annotation.RestController;
 class AccountController {
 
     private final AccountApi accountApi;
+    private final CursorCodec cursorCodec;
 
-    AccountController(AccountApi accountApi) {
+    AccountController(AccountApi accountApi, CursorCodec cursorCodec) {
         this.accountApi = accountApi;
+        this.cursorCodec = cursorCodec;
     }
 
     @PostMapping
@@ -58,6 +66,20 @@ class AccountController {
                 AccountResponse.from(accountApi.transfer(accountNumber, request.toAccountNumber(), request.amount())));
     }
 
+    // 커서가 없으면 최근 거래부터. 다음 쪽은 응답의 nextCursor 를 그대로 보낸다
+    // size 를 여기서 거르지 않으면 계정계 검사(IllegalArgumentException)가 500 으로 나간다(재현 기록: 07-transaction-history-3b.md)
+    // 인증이 없어 계좌번호만 알면 누구나 내역을 본다(레슨 22)
+    @GetMapping("/{accountNumber}/transactions")
+    ApiResponse<TransactionsResponse> transactions(
+            @PathVariable String accountNumber,
+            @RequestParam(required = false) String cursor,
+            @RequestParam(defaultValue = "20") @Min(1) @Max(TransactionPage.MAX_SIZE) int size) {
+        Long lineId = cursor == null ? null : cursorCodec.decode(accountNumber, cursor);
+        TransactionPage page = accountApi.transactions(accountNumber, lineId, size);
+        String nextCursor = page.nextCursor() == null ? null : cursorCodec.encode(accountNumber, page.nextCursor());
+        return ApiResponse.success(TransactionsResponse.from(page, nextCursor));
+    }
+
     record OpenAccountRequest(@NotBlank @Size(max = 50) String ownerName) {}
 
     // 아래 요청 모두 소수·최댓값은 계정계 엔티티 규칙이 거부한다(INVALID_AMOUNT). 여기서 같은 규칙을 다시 쓰지 않는다
@@ -79,4 +101,17 @@ class AccountController {
                     result.accountNumber(), result.ownerName(), result.balance(), result.status(), result.openedAt());
         }
     }
+
+    record TransactionsResponse(List<Item> items, String nextCursor) {
+
+        static TransactionsResponse from(TransactionPage page, String nextCursor) {
+            return new TransactionsResponse(
+                    page.items().stream()
+                            .map(item -> new Item(item.type(), item.amount(), item.postedAt()))
+                            .toList(),
+                    nextCursor);
+        }
+
+        record Item(TransactionPage.Type type, BigDecimal amount, Instant postedAt) {}
+    }
 }
```

---

## 테스트 변경

| 파일 | 테스트 | 확인하는 것 |
|---|---|---|
| `AccountControllerTest` | `거래_내역을_커서로_넘기면_최신_거래부터_빠짐없이_한_번씩_나온다` | 입금·출금·이체 보냄·이체 받음 4건을 `size=3`으로 읽으면 첫 쪽 3건(최신순, 시각은 `Z`, 커서는 50글자 Base64URL, 줄 id·상대 계좌 없음). 쪽 사이에 새 입금이 들어와도 둘째 쪽은 남은 1건뿐이고 `nextCursor`는 `null` |
| | `거래가_없는_계좌는_빈_목록과_null_커서를_돌려준다` | 빈 목록 `[]`, 커서 `null`(기본 쪽 크기로 요청) |
| | `다른_계좌에서_받은_커서를_쓰면_400_INVALID_CURSOR를_돌려준다` | 400 + 고정 문구. 응답에 계좌번호·커서가 다시 실리지 않음 |
| | `위조하거나_잘못된_커서는_400_INVALID_CURSOR를_돌려준다` (5개) | 빈 값, 줄 id 숫자 그대로(`1`, `123456789`), Base64 아님, 길이만 맞춘 값 |
| | `쪽_크기가_1에서_100_사이가_아니면_400_INVALID_REQUEST를_돌려준다` (4개) | `0`, `-1`, `101`, `abc` |
| | `없는_계좌의_거래_내역은_404_ACCOUNT_NOT_FOUND를_돌려준다` | 404, 응답에 계좌번호 없음 |
| `AccountApiTest` | `정문으로_커밋된_거래_내역을_커서로_넘겨_읽는다` | 테스트 트랜잭션 없이(`NOT_SUPPORTED`) 정문 → 조회가 스스로 읽기 전용 트랜잭션을 열고, 커밋된 거래를 쪽 크기 1로 넘겨 읽는다 |
| `AccountControllerErrorTest` | (설정) | `@Import(CursorCodec.class)`. 웹 슬라이스는 `@Component`를 띄우지 않는다. 키는 Gradle이 테스트마다 넣는다 |

---

## 검증

**재현 → 수정**

| 재현 (실패) | 수정 | 결과 |
|---|---|---|
| `AccountApiTest`: 정문에 `transactions`가 없어 컴파일 오류 | `AccountApi.transactions` 추가 | 통과 |
| `AccountControllerTest`: 거래 내역 테스트 13개가 404(경로 없음). 없는 계좌는 `ACCOUNT_NOT_FOUND`가 아니라 `NOT_FOUND` | `GET /{accountNumber}/transactions` 추가 | 10개 통과, 쪽 크기 3개 실패 |
| 쪽 크기 검증 없이: `size=0`·`-1`·`101`이 **500**, 로그에 `ERROR unexpected error … IllegalArgumentException: size must be between 1 and 100` (`abc`는 처음부터 400) | `@Min(1) @Max(TransactionPage.MAX_SIZE)` | 400 `INVALID_REQUEST`, 49개 모두 통과 |
| 전체 `check`: `AccountControllerErrorTest` 컨텍스트 실패(`No qualifying bean of type 'CursorCodec'`) | `@Import(CursorCodec.class)` | 통과 |

**`./gradlew check`:** 종료 코드 0, 테스트 197개 통과(③-a 183개 + 14개)

**서브 에이전트 검증** (읽기 전용, 빌드 실행 안 함)

| 지적 | 처리 |
|---|---|
| 반드시 고칠 것 | 없음. 500이 나는 입력(`size=99999999999`, 중복 파라미터, 커서 속 `+`·`=`, 빈 커서 등)과 데이터 노출을 찾지 못함(코드·Spring 동작으로 추론) |
| 주석이 겹친다: 정문의 "내보낼 모양은 채널계가 정한다"(`TransactionPage`에 있음), 컨트롤러의 "커서 암호화는 인증을 막지 않는다"(`CursorCodec`에 있음) | 두 문장을 지웠다 |
| 상한 100이 `@Max(100)`과 `MAX_PAGE_SIZE` 두 곳에 있고 주석 약속으로만 맞춘다 | `TransactionPage.MAX_SIZE` 공개 상수 하나로 합쳤다 |
| 클래스에 `@Validated`를 붙이면 검증 방식이 AOP로 바뀌어 `ConstraintViolationException`이 500이 될 수 있다 | 직접 확인 안 함. 그래서 코드 주석에 넣지 않고 레슨 문서에 "확인 안 함"으로 적었다 |
| 처리 순서(커서 복호화 → 계좌 조회)는 새 정보를 주지 않는다. 계좌 존재 여부는 커서 없이도 404로 알 수 있다(기존 API와 같음) | 그대로 둔다(레슨 22·23) |
| 확인 안 함 | Tomcat 접근 로그(URL 속 계좌번호·커서). 지금은 접근 로그를 켜지 않았다 |

---

## 바뀐 파일

```
 M src/main/java/com/pocketbank/account/AccountApi.java
 M src/main/java/com/pocketbank/account/TransactionPage.java
 M src/main/java/com/pocketbank/account/domain/TransactionHistoryQuery.java
 M src/main/java/com/pocketbank/account/package-info.java
 M src/main/java/com/pocketbank/channel/api/AccountController.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerErrorTest.java
 M src/test/java/com/pocketbank/channel/api/AccountControllerTest.java
 M docs/changes/07-transaction-history.md
?? docs/changes/07-transaction-history-3b.md
 M ROADMAP.md
```

## 남은 작업

- 레슨 7 완료. 다음은 레슨 8(계좌 정지·해지와 일일 이체 한도)
- 인증 없이 계좌번호만 알면 누구나 거래 내역을 본다 → 레슨 22. URL 속 계좌번호·커서가 접근 로그에 남는지는 운영 로그를 다룰 때(레슨 10·23) 확인한다
