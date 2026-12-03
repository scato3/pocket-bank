# 레슨 10 · 덜어내기 ⓓ 과한 방어 줄이기

- 범위: 자기 설정 실수를 코드로 막는 방어와, 효과가 없거나 실재하지 않는 위협을 막는 코드를 지운다
- 상태: 커밋 전
- 사용자 결정:
  - Sentry의 Breadcrumb 비우기와 트랜잭션 차단을 모두 지운다. 전에는 남기기로 했던 것을 외부 비판을 받아들여 바꿨다
  - 예금주 이름 검사는 제어·서식·짝 없는 서로게이트 문자만 남긴다
- 파일:
  - 운영: `SentryEventScrubber`, `CursorProperties`, `CursorCodec`, `AccountEntity`, `application.yml`
  - 테스트: `SentryReportingTest`, `CursorCodecTest`, `AccountEntityTest`
  - 문서: 레슨 정리 문서 세 곳에 "바뀐 점" 안내

---

## 판단

| 대상 | 처리 | 이유 |
|---|---|---|
| Sentry Breadcrumb 비우기, 트랜잭션 차단 콜백 | 지움 | 설정(`max-breadcrumbs: 0`, 추적 꺼짐)이 환경변수로 켜졌을 때를 막는 코드다. 대신 그 함정을 yml 옆에 한 줄로 적었다 |
| `CursorProperties`의 `Arrays.fill` | 지움 | 설정 문자열 등 다른 사본이 남아 효과가 없다고 주석이 스스로 인정했다 |
| `CursorCodec` Base64 정규형 검사 | 지움 | 끝 비트만 다른 문자열도 같은 바이트로 풀린다. GCM 태그가 같은 바이트를 인증하니 위조할 여지가 없다 |
| 이름의 줄·문단 구분자(U+2028/2029) 거부 | 지움 | 저장·JSON·로그 어디서도 깨지지 않는다(서브 에이전트 확인). 앞뒤에 붙은 것은 공백으로 잘린다. `\n`은 거부하고 가운데의 U+2028은 받는 차이가 남는다 |
| 이름의 제어·서식·서로게이트 거부 | 유지 | 제어 문자는 PostgreSQL이 거부해 500이 된다. 서식 문자는 받는 사람 이름 위조에 쓰인다. 짝 없는 서로게이트는 깨진 글자로 저장된다 |
| `Locale.ROOT` | 유지 | 기계가 읽는 문자열을 만들 때 쓰는 표준 관용구다. 지워도 줄지 않는다 |

## 파일별 변경

```diff
diff --git a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
index 83996da..7f24f12 100644
--- a/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
+++ b/hyunsu/src/main/java/com/pocketbank/account/domain/AccountEntity.java
@@ -70,8 +70,8 @@ class AccountEntity {
         if (trimmed.isEmpty()) {
             throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
-        // 제어 문자(NUL 등)는 PostgreSQL 이 거부해 500 이 되고, 서식 문자·구분자·짝 없는 서로게이트는 깨진 글자로 저장된다
-        // ZWNJ 가 들어간 이름, 가족 이모지 시퀀스도 거부된다(의도한 결정)
+        // 제어 문자(NUL 등)는 PostgreSQL 이 거부해 500 이 된다. 서식 문자(방향 바꾸기·폭 0 공백)는 받는 사람 이름 위조에 쓰이고,
+        // 짝 없는 서로게이트는 깨진 글자로 저장된다. ZWNJ 가 든 이름, ZWJ 로 이은 이모지 시퀀스도 함께 거부된다
         if (trimmed.codePoints().anyMatch(AccountEntity::isForbiddenChar)) {
             throw new BusinessException(ErrorCode.INVALID_OWNER_NAME);
         }
@@ -84,11 +84,7 @@ class AccountEntity {
 
     private static boolean isForbiddenChar(int codePoint) {
         int type = Character.getType(codePoint);
-        return type == Character.CONTROL
-                || type == Character.FORMAT
-                || type == Character.SURROGATE
-                || type == Character.LINE_SEPARATOR
-                || type == Character.PARAGRAPH_SEPARATOR;
+        return type == Character.CONTROL || type == Character.FORMAT || type == Character.SURROGATE;
     }
 
     // strip() 은 NBSP(U+00A0) 같은 유니코드 공백을 못 지워 isSpaceChar 까지 본다
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/CursorCodec.java b/hyunsu/src/main/java/com/pocketbank/channel/api/CursorCodec.java
index 1998f25..a70aa8e 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/CursorCodec.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/CursorCodec.java
@@ -66,10 +66,7 @@ class CursorCodec {
         } catch (IllegalArgumentException e) {
             throw new BusinessException(ErrorCode.INVALID_CURSOR);
         }
-        // 마지막 글자의 버려지는 비트만 다른 문자열도 같은 바이트로 풀린다. 우리가 만든 모양 하나만 받는다
-        if (raw.length != CURSOR_BYTES
-                || raw[0] != VERSION
-                || !ENCODER.encodeToString(raw).equals(cursor)) {
+        if (raw.length != CURSOR_BYTES || raw[0] != VERSION) {
             throw new BusinessException(ErrorCode.INVALID_CURSOR);
         }
         // AAD 에는 상수 대신 커서에서 읽은 버전을 넣는다. 키 교체 때 이 값으로 키를 고른다
diff --git a/hyunsu/src/main/java/com/pocketbank/channel/api/CursorProperties.java b/hyunsu/src/main/java/com/pocketbank/channel/api/CursorProperties.java
index 182137e..75c0d14 100644
--- a/hyunsu/src/main/java/com/pocketbank/channel/api/CursorProperties.java
+++ b/hyunsu/src/main/java/com/pocketbank/channel/api/CursorProperties.java
@@ -1,6 +1,5 @@
 package com.pocketbank.channel.api;
 
-import java.util.Arrays;
 import java.util.Base64;
 import org.springframework.boot.context.properties.ConfigurationProperties;
 
@@ -14,15 +13,12 @@ record CursorProperties(String key) {
         if (key == null || key.isBlank()) {
             throw new IllegalArgumentException("pocketbank.cursor.key is required (POCKETBANK_CURSOR_KEY)");
         }
-        byte[] decoded;
+        int length;
         try {
-            decoded = Base64.getDecoder().decode(key);
+            length = Base64.getDecoder().decode(key).length;
         } catch (IllegalArgumentException e) {
             throw new IllegalArgumentException("pocketbank.cursor.key must be Base64");
         }
-        int length = decoded.length;
-        // 검사하려고 푼 사본은 바로 지운다. 다른 사본(설정 문자열 등)이 남아 키를 메모리에서 없애지는 못한다
-        Arrays.fill(decoded, (byte) 0);
         if (length != KEY_BYTES) {
             throw new IllegalArgumentException("pocketbank.cursor.key must be " + KEY_BYTES + " bytes, was " + length);
         }
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java b/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
index 21292e7..5af11a5 100644
--- a/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/SentryEventScrubber.java
@@ -4,7 +4,6 @@ import io.sentry.Hint;
 import io.sentry.SentryEvent;
 import io.sentry.SentryOptions;
 import io.sentry.protocol.Request;
-import io.sentry.protocol.SentryTransaction;
 import jakarta.servlet.http.HttpServletRequest;
 import org.springframework.stereotype.Component;
 import org.springframework.web.context.request.RequestContextHolder;
@@ -13,7 +12,7 @@ import org.springframework.web.servlet.HandlerMapping;
 
 // Sentry 로 나가기 직전의 정제. send-default-pii 를 꺼도 URL(경로의 계좌번호)·쿼리·헤더·예외 메시지가 실린다
 @Component
-class SentryEventScrubber implements SentryOptions.BeforeSendCallback, SentryOptions.BeforeSendTransactionCallback {
+class SentryEventScrubber implements SentryOptions.BeforeSendCallback {
 
     @Override
     public SentryEvent execute(SentryEvent event, Hint hint) {
@@ -21,8 +20,6 @@ class SentryEventScrubber implements SentryOptions.BeforeSendCallback, SentryOpt
         if (event.getExceptions() != null) {
             event.getExceptions().forEach(exception -> exception.setValue(null));
         }
-        // yml 의 max-breadcrumbs: 0 은 환경변수(SENTRY_MAX_BREADCRUMBS)로 덮인다. 켜지면 요청마다 URI 가 쌓인다
-        event.setBreadcrumbs(null);
         HttpServletRequest current = currentRequest();
         if (current == null) {
             event.setRequest(null);
@@ -40,13 +37,6 @@ class SentryEventScrubber implements SentryOptions.BeforeSendCallback, SentryOpt
         return event;
     }
 
-    // 성능 추적(트랜잭션)은 보내지 않는다. 트랜잭션은 beforeSend 를 지나지 않고 전체 URL·헤더를 싣는데,
-    // yml 에서 꺼 둔 추적도 환경변수(SENTRY_TRACES_SAMPLE_RATE) 하나로 켜진다
-    @Override
-    public SentryTransaction execute(SentryTransaction transaction, Hint hint) {
-        return null;
-    }
-
     private static HttpServletRequest currentRequest() {
         return RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes
                 ? attributes.getRequest()
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index a7be0b4..cdb01b1 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -57,6 +57,8 @@ sentry:
   environment: ${SENTRY_ENVIRONMENT:local}
   # 이것만으로는 개인정보가 다 막히지 않는다. 나머지는 SentryEventScrubber
   send-default-pii: false
+  # 함정: Breadcrumb 를 켜면 요청 URI(계좌번호)가 쌓인다. traces-sample-rate 를 주면 추적이 켜지는데, 트랜잭션은
+  # beforeSend 를 지나지 않아 전체 URL·헤더가 그대로 나간다. 둘 다 켜지 않는다(환경변수 SENTRY_* 로도 켜진다)
   max-breadcrumbs: 0
 
 pocketbank:
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `SentryReportingTest` | 추적과 Breadcrumb를 일부러 켜던 설정, 트랜잭션 테스트, 트랜잭션을 모으던 칸을 지웠다. 이벤트에 `breadcrumbs`가 없다는 단언은 남겼다. 이제 yml의 `max-breadcrumbs: 0`이 실제로 적용되는지 보는 유일한 검증이다 |
| `CursorCodecTest` | "같은 바이트를 다르게 쓴 커서도 거부한다" 테스트를 지웠다 |
| `AccountEntityTest` | U+2028 거부 단언을 지웠다 |

## 검증

- **재현:** 지우는 변경이다.
- **`./gradlew check`:** 종료 코드 0. `test` 467개 통과
- **서브 에이전트 검증:**

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 코드에는 없다. 묶음 보고서가 아직 없었다 | 이 문서 |
| SHOULD IMPROVE | 레슨 정리 문서 세 곳(10, 07, 02)이 지금 동작과 다르다 | 각 문서 첫머리에 "바뀐 점" 안내를 달았다 |
| SHOULD IMPROVE | 코드 방어를 지우면서 함정 설명도 사라졌다 | `application.yml`에 한 줄로 남겼다 |
| SHOULD IMPROVE | `breadcrumbs` 단언을 지운 것 | 다시 넣었다(설정 검증) |
| ALTERNATIVE | U+2028을 줄바꿈으로 그리는 화면에서는 표시 위조가 가능하다 | 깨지는 곳이 없어 사용자 결정대로 둔다 |
| KEEP | Sentry 8.64.0은 `BeforeSendCallback` 빈을 `ifAvailable`로 등록한다(정제기 등록 유지). 추적은 `traces-sample-rate`나 sampler 빈이 있을 때만 켜지고 둘 다 없다. `max-breadcrumbs: 0`이면 `DisabledQueue`라 쌓이지 않는다(소스로 확인) | — |

## 남은 작업

- ⓔ 테스트 반복 정리 한 묶음(`10-repetition-survey.md` 1~7)
- 그다음 ③ 동시성 테스트 개선(`Thread.sleep` 제거)
