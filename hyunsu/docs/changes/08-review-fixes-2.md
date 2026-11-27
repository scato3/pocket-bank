# 레슨 8 · 전수 검토 개선 R2 — 채널계·공통 운영 코드 정리

- 범위: `GlobalExceptionHandler`의 `json` 오버로드, `CursorCodec`·`CursorProperties`는 제안을 따져 본 뒤 코드는 유지하고 이유를 주석으로 남김
- 상태: 커밋 전
- 코드 파일 3개(운영만, 동작 변화 없음). 문서 정정 1곳(`07-transaction-history-3a.md`)

---

## 제안별 판단

### 1. `CursorCodec`의 `byte version = raw[0]` — 제안: 지우고 `VERSION` 상수를 쓴다 → **KEEP**

- 검토 에이전트 말대로 바로 위 검사에서 `raw[0] == VERSION`을 확인하므로 지금은 같은 값이다.
- 하지만 07-3a 검증에서 **일부러** "AAD에 상수 대신 커서에서 읽은 버전"을 넣도록 바꿨다. 키를 교체해 버전 1·2를 함께 받게 되면 이 값으로 키를 고르고 AAD에도 넣어야 한다. 상수로 바꾸면 지금은 차이가 없지만, 키 교체 때 버전 검사만 넓히고 AAD를 그대로 두는 실수가 쉬워진다.
- 코드만 봐서는 이 이유가 안 보여 "중복"으로 읽혔다. 그래서 변수를 남기고 이유를 주석으로 적었다.

### 2. `CursorProperties`의 `Arrays.fill` — 제안: 보안 효과가 없으니 뺀다 → **KEEP(사용자 기준)**

- 사용자 기준: Base64·32바이트 검증과 시작 시 실패 정책은 유지하고, 보안 효과가 전혀 없다고 단정하지 않는다.
- 실제 효과: 검사하려고 푼 사본 하나를 지운다. 설정 문자열(이 필드와 Spring `Environment`), `keyBytes()`가 `SecretKeySpec`에 넘기는 임시 배열, `SecretKeySpec` 안의 사본은 남는다. 그래서 키를 메모리에서 없애지는 못하고 남는 사본을 하나 줄이는 정도다. 이 범위를 주석에 정확히 적었다(R2 검증에서 남는 사본 목록이 빠졌다는 지적을 받아 넓혔다).
- `SecretKeySpec`이 배열을 복사한다는 것은 JDK에서 알려진 동작이지만 이번에 소스를 열어 확인하지는 않았다(확인 안 함). 주석은 "사본이 남는다"는 결론만 쓰므로 복사 여부와 상관없이 맞다.
- `KEY_BYTES`는 이 record 안에서만 써서 `private`으로 좁혔다.
- **대안(보류):** `CursorCodec` 생성자에서 `keyBytes()` 임시 배열도 지우는 방법. 문자열 사본이 남는 한 효과가 같은 수준이라 보류했다. 키를 메모리에 남기지 않으려면 HSM·KMS처럼 키를 앱 밖에 두는 방식이 필요하다(레슨 22 이후 검토).
- **기록 정정:** `07-transaction-history-3a.md` 검증 표에 "지우는 처리를 뺐다"고 적혀 있었는데, 실제 코드에는 남아 있었다. 표를 정정했다.

### 3. `GlobalExceptionHandler` — 헤더 없는 `json` 오버로드 → **적용**

`handleBusiness`·`handleLockConflict`가 `new HttpHeaders()`를 넘기던 것을 2인자 오버로드로 바꿨다. Spring이 정한 헤더(405의 `Allow` 등)를 넘겨야 하는 `handleExceptionInternal`·`unexpected` 경로는 3인자를 그대로 쓴다.
- 헤더가 없는 `unexpected` 호출(`handleUnexpected`) 한 곳은 오버로드를 하나 더 만들 만큼 반복되지 않아 그대로 뒀다.

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/CursorCodec.java b/hyunsu/src/main/java/com/pocketbank/channel/api/CursorCodec.java
index 07b6a06..db24c3d 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/CursorCodec.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/CursorCodec.java
@@ -73,6 +73,7 @@ class CursorCodec {
                 || !ENCODER.encodeToString(raw).equals(cursor)) {
             throw new BusinessException(ErrorCode.INVALID_CURSOR);
         }
+        // 지금은 VERSION 과 같지만 AAD 에는 상수 대신 커서에서 읽은 값을 넣는다. 키를 교체해 두 버전을 받게 되면 이 값으로 키를 고른다
         byte version = raw[0];
         byte[] nonce = Arrays.copyOfRange(raw, 1, 1 + NONCE_BYTES);
         byte[] sealed = Arrays.copyOfRange(raw, 1 + NONCE_BYTES, raw.length);
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/CursorProperties.java b/hyunsu/src/main/java/com/pocketbank/channel/api/CursorProperties.java
index cbaf853..bca99e5 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/CursorProperties.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/CursorProperties.java
@@ -10,7 +10,7 @@ import org.springframework.boot.context.properties.ConfigurationProperties;
 @ConfigurationProperties(prefix = "pocketbank.cursor")
 record CursorProperties(String key) {
 
-    static final int KEY_BYTES = 32; // AES-256
+    private static final int KEY_BYTES = 32; // AES-256
 
     CursorProperties {
         if (key == null || key.isBlank()) {
@@ -23,6 +23,8 @@ record CursorProperties(String key) {
             throw new IllegalArgumentException("pocketbank.cursor.key must be Base64");
         }
         int length = decoded.length;
+        // 검사하려고 푼 사본은 바로 지운다. 설정 문자열(이 필드와 Spring Environment)·keyBytes() 결과·SecretKeySpec 등
+        // 다른 사본이 남으므로 키를 메모리에서 없애지는 못하고, 남는 사본을 하나 줄이는 정도다
         Arrays.fill(decoded, (byte) 0);
         if (length != KEY_BYTES) {
             throw new IllegalArgumentException("pocketbank.cursor.key must be " + KEY_BYTES + " bytes, was " + length);
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index 0abf647..b18ae3d 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -25,7 +25,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     @ExceptionHandler(BusinessException.class)
     ResponseEntity<Object> handleBusiness(BusinessException e) {
         log.info("business error code={}", e.errorCode());
-        return json(e.errorCode().status(), new HttpHeaders(), ApiResponse.failure(e.errorCode()));
+        return json(e.errorCode().status(), ApiResponse.failure(e.errorCode()));
     }
 
     // 락 대기 상한(lock_timeout, 55P03)을 넘기면 CannotAcquireLockException 이 온다(AccountConcurrencyTest 가 확인)
@@ -36,7 +36,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         String sqlState = e.getMostSpecificCause() instanceof SQLException sql ? sql.getSQLState() : null;
         log.warn("lock conflict: {} sqlState={}", e.getClass().getSimpleName(), sqlState);
         ErrorCode code = ErrorCode.CONCURRENT_TRANSACTION;
-        return json(code.status(), new HttpHeaders(), ApiResponse.failure(code));
+        return json(code.status(), ApiResponse.failure(code));
     }
 
     // 처리기가 없으면 예외가 서블릿 밖으로 나가 Spring Boot 기본 오류 응답이 된다
@@ -79,6 +79,10 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
                 .body(body);
     }
 
+    private static ResponseEntity<Object> json(HttpStatusCode statusCode, Object body) {
+        return json(statusCode, new HttpHeaders(), body);
+    }
+
     // 415·406 처럼 따로 코드를 두지 않은 4xx 는 HTTP 상태는 그대로 두고 code 만 묶는다
     private static ErrorCode toErrorCode(HttpStatusCode statusCode) {
         return switch (statusCode.value()) {
```

---

## 검증

- 동작 변화 없는 정리라 새 테스트는 없다. 오류 응답·커서·키 검증 테스트(`GlobalExceptionHandlerTest`, `AccountControllerErrorTest`, `CursorCodecTest`, `AccountControllerTest`)가 그대로 통과
- **`./gradlew check`:** 종료 코드 0, 테스트 214개 통과

**검토 결과** (서브 에이전트)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. `KEY_BYTES`는 다른 곳에서 참조하지 않는다 | — |
| SHOULD IMPROVE | `Arrays.fill` 주석이 남는 사본 목록을 다 적지 않았다(`keyBytes()` 임시 배열, Spring `Environment`) | 주석을 넓혔다 |
| SHOULD IMPROVE | 07-3a 기록("지우는 처리를 뺐다")과 코드가 어긋난다 | 기록 정정 |
| ALTERNATIVE | `version` 주석에 "AAD에 넣는다"를 덧붙이면 이유가 더 분명하다 | 반영 |
| KEEP | `version` 변수(07-3a 결정과 맞다), 오버로드 위치·이름, 검증·시작 실패 정책 | — |

## 바뀐 파일

```
 M ROADMAP.md
 M docs/changes/07-transaction-history-3a.md
 M src/main/java/com/pocketbank/channel/api/CursorCodec.java
 M src/main/java/com/pocketbank/channel/api/CursorProperties.java
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
?? docs/changes/08-review-fixes-2.md
```

## 남은 작업

R3 응답 enum 분리 → R4 설정·빌드 → R5 테스트 컨텍스트 → R6 테스트 헬퍼·신뢰성
