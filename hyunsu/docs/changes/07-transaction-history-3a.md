# 레슨 7 · ③-a 커서 코덱과 암호화 설정 (AES-256-GCM 불투명 커서)

- 범위: 계정계의 `Long` 커서(원장 줄 id)를 채널계에서 암호화·복호화하는 `CursorCodec`, 키 설정 `CursorProperties`, 오류 코드 `INVALID_CURSOR`. HTTP API와 실제 쪽 넘기기는 ③-b
- 상태: 커밋 전
- 설계: 사용자 지정(AES-256-GCM, 매번 새 12바이트 nonce, 128비트 태그, Base64URL, 계좌번호 AAD, 키는 환경변수, 시작 때 키 검증, 잘못된 커서는 400, 버전 포함, 키 교체 절차 문서화, 인증·인가를 대신하지 않음 명시, 별도 저장소 없음). ③을 ③-a(코덱·설정) → ③-b(HTTP API)로 나눈 것도 사용자 결정
- 코드 파일 7개: 운영 `CursorCodec`·`CursorProperties`(새 파일)·`ErrorCode`, 설정 `application.yml`·`build.gradle.kts`·`.env.example`, 테스트 `CursorCodecTest`(새 파일). 키를 받는 경로(설정·로컬 `.env`·테스트 키 주입)가 함께 있어야 앱과 테스트가 뜬다

---

## 운영 코드 (새 파일)

```diff
diff --git a/src/main/java/com/pocketbank/channel/api/CursorProperties.java b/src/main/java/com/pocketbank/channel/api/CursorProperties.java
new file mode 100644
--- /dev/null
+++ b/src/main/java/com/pocketbank/channel/api/CursorProperties.java
@@ -0,0 +1,41 @@
+package com.pocketbank.channel.api;
+
+import java.util.Arrays;
+import java.util.Base64;
+import org.springframework.boot.context.properties.ConfigurationProperties;
+
+// 거래 내역 커서 암호화 키. 소스에 두지 않고 환경변수 POCKETBANK_CURSOR_KEY(로컬은 .env)로 준다(application.yml)
+// 키가 틀리면 첫 요청이 아니라 앱 시작 때 실패하게 생성자에서 검사한다. 예외 메시지에 키 값을 싣지 않는다
+// (확인: 시작 실패의 원인 사슬과 바인딩 오류 어디에도 키 값이 없다. CursorCodecTest)
+@ConfigurationProperties(prefix = "pocketbank.cursor")
+record CursorProperties(String key) {
+
+    static final int KEY_BYTES = 32; // AES-256
+
+    CursorProperties {
+        if (key == null || key.isBlank()) {
+            throw new IllegalArgumentException("pocketbank.cursor.key is required (POCKETBANK_CURSOR_KEY)");
+        }
+        byte[] decoded;
+        try {
+            decoded = Base64.getDecoder().decode(key);
+        } catch (IllegalArgumentException e) {
+            throw new IllegalArgumentException("pocketbank.cursor.key must be Base64");
+        }
+        int length = decoded.length;
+        Arrays.fill(decoded, (byte) 0);
+        if (length != KEY_BYTES) {
+            throw new IllegalArgumentException("pocketbank.cursor.key must be " + KEY_BYTES + " bytes, was " + length);
+        }
+    }
+
+    byte[] keyBytes() {
+        return Base64.getDecoder().decode(key);
+    }
+
+    // record 의 기본 toString 은 모든 필드를 출력한다
+    @Override
+    public String toString() {
+        return "CursorProperties[key=****]";
+    }
+}
diff --git a/src/main/java/com/pocketbank/channel/api/CursorCodec.java b/src/main/java/com/pocketbank/channel/api/CursorCodec.java
new file mode 100644
--- /dev/null
+++ b/src/main/java/com/pocketbank/channel/api/CursorCodec.java
@@ -0,0 +1,98 @@
+package com.pocketbank.channel.api;
+
+import com.pocketbank.shared.BusinessException;
+import com.pocketbank.shared.ErrorCode;
+import java.nio.ByteBuffer;
+import java.nio.charset.StandardCharsets;
+import java.security.GeneralSecurityException;
+import java.security.SecureRandom;
+import java.util.Arrays;
+import java.util.Base64;
+import javax.crypto.AEADBadTagException;
+import javax.crypto.Cipher;
+import javax.crypto.spec.GCMParameterSpec;
+import javax.crypto.spec.SecretKeySpec;
+import org.springframework.boot.context.properties.EnableConfigurationProperties;
+import org.springframework.stereotype.Component;
+
+// 거래 내역 커서(계정계의 원장 줄 id)를 밖에 내보낼 불투명한 문자열로 바꾼다
+// 줄 id 는 은행 전체에서 늘어나는 번호라 그대로 내보내면 쪽 사이 간격으로 전체 거래량을 짐작할 수 있다
+// 모양: Base64URL(버전 1바이트 | nonce 12바이트 | AES-256-GCM(줄 id 8바이트) + 인증 태그 16바이트)
+// AAD 에 버전과 계좌번호를 넣어, 다른 계좌에서 받은 커서는 복호화(태그 검사)에서 실패한다
+// 암호화는 커서를 읽거나 고치지 못하게 할 뿐 인증·인가를 대신하지 않는다. 남의 계좌 내역을 막는 일은 레슨 22
+@Component
+@EnableConfigurationProperties(CursorProperties.class)
+class CursorCodec {
+
+    // 키를 바꿀 때 이 값을 올리고 이전 키를 잠시 함께 두어 이전 커서도 읽는다(레슨 7 문서의 키 교체 절차)
+    private static final byte VERSION = 1;
+    private static final int NONCE_BYTES = 12;
+    private static final int TAG_BITS = 128;
+    private static final int PLAIN_BYTES = Long.BYTES;
+    private static final int CURSOR_BYTES = 1 + NONCE_BYTES + PLAIN_BYTES + TAG_BITS / 8;
+    private static final Base64.Encoder ENCODER = Base64.getUrlEncoder().withoutPadding();
+
+    private final SecretKeySpec key;
+    private final SecureRandom random = new SecureRandom();
+
+    CursorCodec(CursorProperties properties) {
+        this.key = new SecretKeySpec(properties.keyBytes(), "AES");
+    }
+
+    String encode(String accountNumber, long lineId) {
+        // 같은 키로 nonce 가 겹치면 GCM 은 평문 차이가 드러나고 인증이 깨진다. 매번 새로 뽑는다
+        byte[] nonce = new byte[NONCE_BYTES];
+        random.nextBytes(nonce);
+        try {
+            byte[] sealed = cipher(Cipher.ENCRYPT_MODE, VERSION, nonce, accountNumber)
+                    .doFinal(ByteBuffer.allocate(PLAIN_BYTES).putLong(lineId).array());
+            return ENCODER.encodeToString(ByteBuffer.allocate(CURSOR_BYTES)
+                    .put(VERSION)
+                    .put(nonce)
+                    .put(sealed)
+                    .array());
+        } catch (GeneralSecurityException e) {
+            throw new IllegalStateException("cursor encryption failed", e);
+        }
+    }
+
+    // 위조·변조·형식 오류·다른 계좌·모르는 버전은 모두 같은 업무 오류다. 어느 것인지 알려 주면 위조에 힌트가 된다
+    long decode(String accountNumber, String cursor) {
+        if (cursor == null) {
+            throw new BusinessException(ErrorCode.INVALID_CURSOR);
+        }
+        byte[] raw;
+        try {
+            raw = Base64.getUrlDecoder().decode(cursor);
+        } catch (IllegalArgumentException e) {
+            throw new BusinessException(ErrorCode.INVALID_CURSOR);
+        }
+        // 마지막 글자의 버려지는 비트만 다른 문자열도 같은 바이트로 풀린다. 우리가 만든 모양 하나만 받는다
+        if (raw.length != CURSOR_BYTES
+                || raw[0] != VERSION
+                || !ENCODER.encodeToString(raw).equals(cursor)) {
+            throw new BusinessException(ErrorCode.INVALID_CURSOR);
+        }
+        byte version = raw[0];
+        byte[] nonce = Arrays.copyOfRange(raw, 1, 1 + NONCE_BYTES);
+        byte[] sealed = Arrays.copyOfRange(raw, 1 + NONCE_BYTES, raw.length);
+        try {
+            return ByteBuffer.wrap(cipher(Cipher.DECRYPT_MODE, version, nonce, accountNumber)
+                            .doFinal(sealed))
+                    .getLong();
+        } catch (AEADBadTagException e) {
+            throw new BusinessException(ErrorCode.INVALID_CURSOR);
+        } catch (GeneralSecurityException e) {
+            throw new IllegalStateException("cursor decryption failed", e);
+        }
+    }
+
+    // Cipher 는 스레드에 안전하지 않아 호출마다 만든다. AES/GCM 은 모든 JDK 가 지원해야 해서 만들기 실패는 서버 오류다
+    private Cipher cipher(int mode, byte version, byte[] nonce, String accountNumber) throws GeneralSecurityException {
+        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
+        cipher.init(mode, key, new GCMParameterSpec(TAG_BITS, nonce));
+        cipher.updateAAD(new byte[] {version});
+        cipher.updateAAD(accountNumber.getBytes(StandardCharsets.UTF_8));
+        return cipher;
+    }
+}
```

## 바뀐 파일

```diff
diff --git a/hyunsu/.env.example b/hyunsu/.env.example
--- a/hyunsu/.env.example
+++ b/hyunsu/.env.example
@@ -3,3 +3,6 @@
 POSTGRES_DB=pocketbank
 POSTGRES_USER=pocketbank
 POSTGRES_PASSWORD=change-me-local-only
+# 거래 내역 커서 암호화 키(AES-256, Base64 32바이트). 직접 만들어 넣는다: openssl rand -base64 32
+# 따옴표·export 없이 KEY=값 으로 쓴다. 앱이 이 파일을 properties 형식으로도 읽어 따옴표까지 값이 된다
+POCKETBANK_CURSOR_KEY=
diff --git a/hyunsu/build.gradle.kts b/hyunsu/build.gradle.kts
--- a/hyunsu/build.gradle.kts
+++ b/hyunsu/build.gradle.kts
@@ -1,3 +1,6 @@
+import java.security.SecureRandom
+import java.util.Base64
+
 plugins {
     java
     id("org.springframework.boot") version "4.1.2"
@@ -63,6 +66,11 @@ dependencyManagement {
 
 tasks.withType<Test> {
     useJUnitPlatform()
+    // 테스트 JVM 마다 새 커서 키를 만든다. 키를 저장소에 두지 않는다(doFirst 라 테스트 캐시 입력이 바뀌지 않는다)
+    doFirst {
+        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
+        environment("POCKETBANK_CURSOR_KEY", Base64.getEncoder().encodeToString(key))
+    }
     // 개발자 PC 가 KST 여도 테스트가 UTC 로 돌게
     jvmArgs("-Duser.timezone=UTC")
     finalizedBy(tasks.jacocoTestReport)
diff --git a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
--- a/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -9,6 +9,7 @@ public enum ErrorCode {
     METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다"),
     INVALID_OWNER_NAME(HttpStatus.BAD_REQUEST, "예금주 이름을 확인해 주세요"),
     INVALID_AMOUNT(HttpStatus.BAD_REQUEST, "금액을 확인해 주세요"),
+    INVALID_CURSOR(HttpStatus.BAD_REQUEST, "거래 내역을 처음부터 다시 조회해 주세요"),
     SAME_ACCOUNT_TRANSFER(HttpStatus.BAD_REQUEST, "같은 계좌로는 이체할 수 없습니다"),
     ACCOUNT_NOT_FOUND(HttpStatus.NOT_FOUND, "계좌를 찾을 수 없습니다"),
     // 아래 둘은 금액 자체는 맞지만 지금 계좌 상태로는 처리할 수 없다. 형식 오류(400)와 나눠 422 로 둔다
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -29,3 +29,12 @@ spring:
 
   flyway:
     locations: classpath:db/migration
+
+  # .env(커밋하지 않음)를 설정으로 읽는다. 없으면 환경변수만 본다. bootRun 이 docker compose 와 같은 .env 를 쓰게 한다
+  config:
+    import: optional:file:.env[.properties]
+
+pocketbank:
+  cursor:
+    # 거래 내역 커서 암호화 키(Base64, 32바이트). 값은 환경변수로만 준다. 없거나 틀리면 앱이 시작하지 않는다
+    key: ${POCKETBANK_CURSOR_KEY:}
```

- `CursorCodec`: 커서 = Base64URL(버전 | nonce 12 | 암호문 8 + 태그 16), AAD = 버전 + 계좌번호. 복호화는 길이·버전·다시 인코딩한 모양이 맞을 때만 하고, 태그가 맞지 않으면 400. `Cipher`는 호출마다 만든다
- `CursorProperties`: Base64·32바이트 검사를 생성자에서 해 앱 시작 때 실패한다. `toString`과 예외 메시지에 키가 없다
- `ErrorCode.INVALID_CURSOR`(400): "거래 내역을 처음부터 다시 조회해 주세요". 실패 이유를 나누지 않는다
- `application.yml`: `pocketbank.cursor.key: ${POCKETBANK_CURSOR_KEY:}`, 로컬 `.env`를 설정으로도 읽는다(`optional:file:.env[.properties]`). 환경변수가 우선한다
- `build.gradle.kts`: 테스트 JVM마다 새 무작위 키를 환경변수로(`doFirst`라 테스트 캐시 입력이 바뀌지 않는다)
- `.env.example`: 키 자리와 만드는 법(`openssl rand -base64 32`), 따옴표를 쓰지 말 것

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `CursorCodecTest` (새 파일) | 암호화 → 같은 계좌로 복호화하면 같은 줄 id, 커서에 숫자가 보이지 않고 Base64URL 문자만 |
| | 같은 값도 매번 다른 커서(nonce) |
| | 다른 계좌 커서, 다른 키로 만든 커서, 모르는 버전, 바이트 하나라도 바꾼 커서, 같은 바이트를 다른 글자로 쓴 커서, 형식이 틀린 커서, null은 모두 `INVALID_CURSOR` |
| | 키가 없거나 Base64가 아니거나 32바이트가 아니면 앱이 시작하지 않고, 실패 원인이 키 검증이며, 원인 사슬·바인딩 오류 어디에도 키 값이 없다 / 올바른 키면 빈이 하나 |
| | 설정을 출력해도 키가 보이지 않는다 |

## 검증

- 재현: 새 기능이라 테스트를 먼저 쓰자 컴파일 실패(클래스 없음). 서브 에이전트 검증 뒤 강화한 테스트에서 2개 실패: null 커서가 500(NPE), 같은 바이트를 다른 글자로 쓴 커서가 통과
- 시작 실패 보고의 키 노출은 원인 사슬을 출력해 직접 확인(바인딩 오류 값 `null`, 원인 메시지 `pocketbank.cursor.key must be 32 bytes, was 16`) → 새지 않음. 테스트로 고정
- `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 183개 통과(실패·에러 0). 코덱 테스트만 강제로 5번 다시 돌려 모두 통과(무작위 nonce에 따른 흔들림 없음)

### 서브 에이전트 검증

| 구분 | 지적 | 처리 |
|---|---|---|
| must-fix | 키 검증을 record 생성자에서 하면 Spring이 값을 바인딩 오류에 담아 시작 실패 보고에 키를 출력한다 | **재현되지 않음.** 실패 원인 사슬을 직접 출력해 보니 바인딩 오류는 객체(`pocketbank.cursor`) 단위라 값이 `null`, 원인 메시지에도 키가 없었다. 구조는 두고, 사슬의 모든 메시지와 바인딩 오류 값에 키가 없음을 확인하는 테스트를 넣어 바뀌면 잡히게 했다 |
| must-fix | 글자를 바꾸는 변조 테스트가 약 25% 확률로 실패한다(마지막 글자의 버려지는 비트) | 바이트를 바꾸는 테스트로. 코덱도 다시 인코딩한 모양이 입력과 같을 때만 받게 고치고 그 경우의 테스트 추가 |
| should | null 커서가 400이 아니라 500(NPE) | null은 `INVALID_CURSOR`, 테스트 추가. "커서 없음 = 첫 쪽"은 ③-b 컨트롤러가 가른다 |
| should | 시작 실패 테스트가 실패 원인을 확인하지 않고, 빈 키 처리가 아무것도 확인하지 않는다 | 원인이 키 검증(`IllegalArgumentException`, `pocketbank.cursor.key`)인지 확인, 빈 키는 원인만 확인 |
| should | "환경변수로만 받는다"는 사실과 다르다(.env, 시스템 속성으로도 들어온다) | "소스에 두지 않고 환경변수(로컬은 .env)로 준다"로 |
| should | `.env`를 설정으로 읽으면 다른 값도 설정이 되고, 따옴표가 값에 섞인다 | `.env.example`에 따옴표 금지, 레슨 문서에 부수 효과(지금은 노출 경로 없음) |
| nit | AAD에 상수 버전 대신 커서에서 읽은 버전을 넣어야 키 교체 때 맞다 | 읽은 버전을 넣도록 |
| nit | "버전을 바꾼 커서는 복호화에서 실패한다"는 실제로는 그 전 검사에서 거부된다 | 주석 고침 |
| nit | 키 바이트 지우기가 반쪽이다 | (기록 정정, 전수 검토 R2) 실제로는 지우는 처리(`Arrays.fill`)를 남겼다. 효과가 제한적이라는 점은 R2에서 주석으로 적었다(`08-review-fixes-2.md`) |
| nit | nonce 한도(키당 약 2^32번), 커서 만료 없음 | 키 교체 절차에 적음 |
| nit | `AEADBadTagException` 전체 이름, 별도 예외 클래스 | import하고 `decode`에서 바로 잡도록 정리 |
| 확인 | nonce·`SecureRandom`·호출마다 `Cipher`·128비트 태그, 400으로 떨어지는 경로, `@Component`의 `@EnableConfigurationProperties` 동작, Gradle `doFirst`, Modulith 영향 없음 | — |

## 바뀐 파일

- `src/main/java/com/pocketbank/channel/api/CursorCodec.java`, `CursorProperties.java` (새 파일)
- `src/main/java/com/pocketbank/shared/ErrorCode.java`
- `src/main/resources/application.yml`, `build.gradle.kts`, `.env.example`
- `src/test/java/com/pocketbank/channel/api/CursorCodecTest.java` (새 파일)
- `ROADMAP.md`, `docs/changes/07-transaction-history.md`(2-5, Q7), 이 문서

## 남은 작업

- ③-b 거래 내역 HTTP API: 정문 `AccountApi`, `GET /api/accounts/{accountNumber}/transactions?cursor=&size=`, 커서 없음 = 첫 쪽, 쪽 크기 검증, 실제 쪽 넘기기 테스트, `package-info`
- 로컬 실행: `.env`에 `POCKETBANK_CURSOR_KEY`를 넣어야 `bootRun`이 시작한다
