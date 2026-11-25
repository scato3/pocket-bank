# 레슨 2 · ⑤-b 예금주 이름의 숨은 문자 거부 (엔티티)

- 계기: ⑤-a 검증에서 `"홍\u0000길동"`(NUL)이 모든 검사를 통과한 뒤 DB 저장에서 500이 나고, NBSP·폭 없는 공백만 있는 이름이 저장되는 것을 확인
- 결정(사용자): 숨은 문자는 지우지 않고 **거부**한다. 규칙은 엔티티 한 곳에 둔다(HTTP 외 경로도 막도록). 400 변환은 ⑤-c, JSON 타입 강제 변환은 레슨 10
- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 38개 통과. 서브 에이전트 검증 반영
- 상태: 커밋 전

---

## 1. `src/main/java/com/pocketbank/account/domain/AccountEntity.java`

```diff
@@ -62,10 +62,20 @@ class AccountEntity {
 
     // 채널계 검증과 별개로 여기서도 지킨다. 공백만 있는 문자열은 DB 의 NOT NULL 로 못 막는다
     private static String requireText(String value, String name, int maxLength) {
-        if (value == null || value.isBlank()) {
+        if (value == null) {
             throw new IllegalArgumentException(name + " must not be blank");
         }
-        String trimmed = value.strip(); // trim() 과 달리 전각 공백 같은 유니코드 공백도 지운다
+        // 앞뒤 공백·줄바꿈·탭은 지운다(복사·붙여넣기로 흔히 붙는다). 그 뒤 가운데 남은 숨은 문자는 거부한다
+        String trimmed = stripUnicodeSpaces(value);
+        if (trimmed.isEmpty()) {
+            throw new IllegalArgumentException(name + " must not be blank");
+        }
+        // 제어 문자(NUL 등)는 PostgreSQL 이 저장을 거부해 500 이 되고, 서식 문자(폭 없는 공백, ZWJ 등)·
+        // 줄·문단 구분자·짝 없는 서로게이트는 보이지 않거나 깨진 글자로 저장된다
+        // 서식 문자를 모두 거부하므로 ZWNJ 가 들어간 페르시아어 이름, 가족 이모지 시퀀스도 거부된다(의도한 결정)
+        if (trimmed.codePoints().anyMatch(AccountEntity::isForbiddenChar)) {
+            throw new IllegalArgumentException(name + " must not contain control or invisible characters");
+        }
         // length() 는 이모지·확장 한자를 2로 센다. VARCHAR 와 같은 글자 수 기준으로 센다
         if (trimmed.codePointCount(0, trimmed.length()) > maxLength) {
             throw new IllegalArgumentException(name + " must be at most " + maxLength + " characters");
@@ -73,6 +83,33 @@ class AccountEntity {
         return trimmed;
     }
 
+    private static boolean isForbiddenChar(int codePoint) {
+        int type = Character.getType(codePoint);
+        return type == Character.CONTROL
+                || type == Character.FORMAT
+                || type == Character.SURROGATE
+                || type == Character.LINE_SEPARATOR
+                || type == Character.PARAGRAPH_SEPARATOR;
+    }
+
+    // strip() 은 NBSP(U+00A0) 같은 유니코드 공백을 지우지 못해서 isSpaceChar 까지 공백으로 본다
+    // 서로게이트 쌍의 반쪽은 공백으로 판정되지 않아 char 단위로 잘라도 글자가 깨지지 않는다
+    private static String stripUnicodeSpaces(String value) {
+        int start = 0;
+        int end = value.length();
+        while (start < end && isSpace(value.charAt(start))) {
+            start++;
+        }
+        while (end > start && isSpace(value.charAt(end - 1))) {
+            end--;
+        }
+        return value.substring(start, end);
+    }
+
+    private static boolean isSpace(char c) {
+        return Character.isWhitespace(c) || Character.isSpaceChar(c);
+    }
+
     String getAccountNumber() {
         return accountNumber;
     }
```

**왜:**
- 제어 문자(NUL 등): PostgreSQL이 `invalid byte sequence for encoding "UTF8": 0x00`으로 저장을 거부해 500이 난다
- 서식 문자(폭 없는 공백 등)·짝 없는 서로게이트: 화면에 안 보이거나 깨진 글자로 저장된다
- 줄 구분자·문단 구분자(U+2028·U+2029)는 이름 가운데에서 화면 줄바꿈으로 보인다
- `strip()`은 NBSP(U+00A0)를 공백으로 보지 않는다(`Character.isWhitespace`가 false). 그래서 NBSP만 있는 이름이 저장됐다. `isSpaceChar`까지 공백으로 보는 제거 메서드로 바꿨다

## 2. `ROADMAP.md`

```diff
@@ -189,3 +189,3 @@ MSA와 Kafka는 **문제를 직접 재현한 뒤에** 도입한다. 처음부터
 ### 10. 입력 검증 · 에러 형식 완성 · Sentry ⬜
-- 개념: Bean Validation, 에러 코드 체계 정리, 4xx/5xx 구분, Sentry(예상 못 한 오류만 · 개인정보 제외 · `traceId`)
+- 개념: Bean Validation, JSON 타입 강제 변환 끄기(지금은 `{"ownerName": 123}`이 `"123"`으로 저장된다, 레슨 2 ⑤ 검증에서 확인), 에러 코드 체계 정리, 4xx/5xx 구분, Sentry(예상 못 한 오류만 · 개인정보 제외 · `traceId`)
 - 재현: 같은 잘못된 입력(빈 값, 범위 밖 금액)인데 API마다 검증 위치와 오류 형식이 다르다 / 5xx가 나도 아무도 모름
```

**왜:** JSON 타입 강제 변환(`{"ownerName": 123}` → `"123"`)은 사용자 결정에 따라 입력 검증을 완성하는 레슨 10에서 고친다. 잊지 않게 10번 개념에 적었다.

---

## 테스트 변경 (코드는 생략)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountEntityTest.java` | 제어 문자(NUL, BEL)·폭 없는 공백·짝 없는 서로게이트·가운데 줄바꿈·줄 구분자·ZWJ 이모지 시퀀스 거부, NBSP만 있는 이름은 빈 이름·앞뒤 NBSP는 제거, 앞뒤 줄바꿈·탭은 제거 후 저장 테스트 추가. 전각 공백 테스트 주석을 바뀐 구현에 맞게 수정 | 위 규칙의 재현과 회귀 방지 |

## 서브 에이전트 검증과 결정

- 확인: 서로게이트 쌍이 있어도 앞뒤 공백 제거가 글자를 깨지 않는다(서로게이트 반쪽 중 공백 판정되는 문자 없음), 변형 선택자·피부색 수식자는 허용된다, 오류 메시지에 입력값이 들어가지 않는다
- **결정(사용자): 서식 문자는 모두 거부한다.** 그래서 ZWNJ가 들어간 페르시아어 이름(`علی‌رضا`)과 ZWJ 이모지 시퀀스도 거부된다. 국내 은행 실명 예금주는 한글·여권 영문으로 받는 게 일반적이라 실무 문제가 적다고 봤다(추정). 나중에 허용하려면 U+200C·U+200D만 예외로 둔다
- **결정(사용자): 앞뒤 줄바꿈·탭은 지우고 가운데는 거부한다.** 처음 구현은 앞뒤에 붙은 줄바꿈까지 거부해서, 예전(`strip()`)에는 받던 `"홍길동\n"`이 거부되는 동작 변경이 있었다. 공백 제거를 먼저 하고 남은 값에서 금지 문자를 검사하도록 순서를 바꿨다
- 추가: 줄·문단 구분자(U+2028·U+2029)를 금지 목록에 넣었다
- 기록만: 유니코드 정규화(NFC)를 하지 않아, 자모가 분리된(NFD) "홍길동"은 다른 값·다른 길이로 저장된다. 이번 범위 밖
- ⑤-c에서 확인할 것: 엔티티가 거부해도 HTTP 응답은 아직 500이다(컨트롤러에 400 변환이 없음)

## 재현 → 통과

- 테스트를 먼저 추가: 11개 중 2개 실패(`Expecting code to raise a throwable`)
- 엔티티 규칙 추가 후 전체 통과

## 바뀐 파일 (이번 묶음)

```
 M ROADMAP.md
 M src/main/java/com/pocketbank/account/domain/AccountEntity.java
 M src/test/java/com/pocketbank/account/domain/AccountEntityTest.java
?? docs/changes/02-account-open-5b.md
(⑤-a의 AccountController, AccountControllerTest, 02-account-open-5a.md 도 아직 커밋 전)
```

## 남은 작업

- ⑤-c: 엔티티가 거부한 입력을 컨트롤러에서 400 `ProblemDetail`로, HTTP 테스트에 NUL 등 추가
