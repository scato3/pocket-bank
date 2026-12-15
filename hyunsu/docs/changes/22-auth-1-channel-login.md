# 레슨 22 · 사용자 인증 1단계 — 채널계 로그인(JWT)

- 상태: 커밋 전
- 범위: channel-service(새 DB·로그인), common-web(오류 코드), compose·initdb·.env.example, 다른 서비스 테스트 컨테이너(새 초기화 스크립트 env), system-test(로그인 후 호출)
- 다음 단계: 22-2 "내 계좌만"(계좌 소유자 확인), 22-3 Next.js + next-auth FE

## 문제

채널계 공개 API에 인증이 없었다. 계좌번호만 알면 누구나 남의 계좌에서 출금·이체할 수 있었다.

재현: `UnauthenticatedAccessTest` — 토큰 없이 출금 요청 → 고치기 전 계정계까지 그대로 전달(테스트 실패) → 고친 뒤 401 `UNAUTHORIZED`, 계정계 호출 0번.

## 결정 (사용자)

- 인증 방식: JWT. FE 는 Next.js + next-auth, 서버 액션은 쓰지 않는다
- 사용자·비밀번호·토큰 발급: **채널계에 전용 DB**
- 서명: **RS256 + JWKS**(채널계만 개인키, 나머지는 공개키로 검증)
- 브라우저 → **Next 라우트 핸들러 프록시** → 채널계(토큰이 브라우저 JS 에 드러나지 않는다)
- 만료: **access 15분 + refresh 회전**(해시 저장, 재사용 감지 시 그 사용자 refresh 전부 끊기)
- 멱등키는 FE 가 결제 버튼을 누르는 순간 만든다(22-3)

구현에서 정한 것:

| 항목 | 정한 것 | 이유 |
|---|---|---|
| JWT 라이브러리 | Spring Security 리소스 서버 + Nimbus(Boot 가 함께 가져옴) | 새 라이브러리 없이 발급·검증·JWKS 를 표준으로 |
| 비밀번호 해시 | `DelegatingPasswordEncoder`(bcrypt) | 저장값에 `{bcrypt}` 가 붙어 나중에 Argon2 등으로 바꿔도 예전 해시를 읽는다 |
| 비밀번호 규칙 | 공백 없는 ASCII 8~64자 | bcrypt 는 72바이트 뒤를 버린다 |
| refresh token | 32바이트 난수, DB 에는 SHA-256 만 | DB 가 새도 토큰을 쓸 수 없다 |
| 사용자 정보 | 아이디·비밀번호만(이름 없음) | 예금주 이름은 계좌에 있다. 지금 필요 없는 개인정보를 두지 않는다 |
| 데이터 접근 | Spring Data JPA | 단순 조회·잠금 조회라 프로젝트 규칙대로 저장소에 둔다 |

## 운영 코드 (git diff 그대로, 테스트 코드 제외)

### `.env.example`

**왜:** 새 비밀값 세 개와 서명 키 만드는 명령.

```diff
diff --git a/hyunsu/.env.example b/hyunsu/.env.example
index b695fe7..f974d99 100644
--- a/hyunsu/.env.example
+++ b/hyunsu/.env.example
@@ -13,11 +13,18 @@ POSTGRES_INTERBANK_APP_PASSWORD=
 # 이미 있는 로컬 볼륨에는: docker compose exec postgres sh /docker-entrypoint-initdb.d/03-create-notification-db.sh
 POSTGRES_NOTIFICATION_PASSWORD=
 POSTGRES_NOTIFICATION_APP_PASSWORD=
+# 채널계 database(pocketbank_channel: 로그인 사용자·토큰)의 소유자(Flyway)·앱 계정 비밀번호. 서로 다른 값: openssl rand -hex 16
+# 이미 있는 로컬 볼륨에는: docker compose exec postgres sh /docker-entrypoint-initdb.d/04-create-channel-db.sh
+POSTGRES_CHANNEL_PASSWORD=
+POSTGRES_CHANNEL_APP_PASSWORD=
 # 로컬 DB 호스트 포트. 빈 값으로 두지 않는다(Spring 은 키가 없을 때만 기본값을 써 접속 주소가 깨진다)
 POSTGRES_PORT=55432
 # 거래 내역 커서 암호화 키: openssl rand -base64 32
 # 따옴표 없이 쓴다. 앱이 properties 형식으로 읽어 따옴표까지 값이 된다
 POCKETBANK_CURSOR_KEY=
+# access token 서명 키(RSA 2048, PKCS#8 DER 을 Base64, 한 줄):
+# openssl genpkey -algorithm RSA -pkeyopt rsa_keygen_bits:2048 | openssl pkcs8 -topk8 -nocrypt -outform DER | base64 | tr -d '\n'
+POCKETBANK_AUTH_SIGNING_KEY=
 # Sentry 프로젝트 DSN. 비워 두면 오류를 보내지 않는다(로컬 기본)
 SENTRY_DSN=
 # 빈 값으로 두지 않는다(키가 있으면 yml 의 기본값 local 이 쓰이지 않는다)
```

### `channel-service/build.gradle.kts`

**왜:** JPA·Flyway·Security·리소스 서버 의존성. 테스트 JVM 마다 RSA 서명 키를 새로 만들어 환경변수로 준다(키를 저장소에 두지 않는다).

```diff
diff --git a/hyunsu/channel-service/build.gradle.kts b/hyunsu/channel-service/build.gradle.kts
index a43a2e8..4d99b10 100644
--- a/hyunsu/channel-service/build.gradle.kts
+++ b/hyunsu/channel-service/build.gradle.kts
@@ -1,7 +1,8 @@
+import java.security.KeyPairGenerator
 import java.security.SecureRandom
 import java.util.Base64
 
-// 채널계: 공개 REST API. 요청을 검증하고 계정계·대외계에 넘긴다. DB 가 없다
+// 채널계: 공개 REST API. 로그인(사용자·토큰은 채널계 DB), 요청을 검증하고 계정계·대외계에 넘긴다
 plugins {
     id("pocketbank.spring-service")
 }
@@ -9,6 +10,18 @@ plugins {
 val resilience4jVersion = "2.4.0"
 
 dependencies {
+    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
+    implementation("org.springframework.boot:spring-boot-starter-flyway")
+    implementation("org.flywaydb:flyway-database-postgresql")
+    // 로그인한 사용자만 API 를 부른다. access token(JWT)을 발급하고 검증한다
+    implementation("org.springframework.boot:spring-boot-starter-security")
+    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
+    runtimeOnly("org.postgresql:postgresql")
+    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
+    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
+    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
+    testImplementation("org.springframework.boot:spring-boot-testcontainers")
+    testImplementation("org.testcontainers:testcontainers-postgresql")
     // 내부 서비스 호출의 서킷 브레이커·동시 호출 상한. 설정은 application.yml 의 resilience4j
     implementation("io.github.resilience4j:resilience4j-spring-boot4:$resilience4jVersion")
     implementation("io.github.resilience4j:resilience4j-circuitbreaker:$resilience4jVersion")
@@ -17,10 +30,14 @@ dependencies {
 }
 
 tasks.withType<Test> {
-    // 테스트 JVM 마다 새 커서 키를 만든다. 키를 저장소에 두지 않는다
+    // 테스트는 모듈 폴더에서 돈다. 저장소 루트에서 돌면 개발자의 .env 를 설정으로 읽는다
+    systemProperty("pocketbank.initdb", rootProject.file("docker/postgres/initdb").absolutePath)
+    // 테스트 JVM 마다 새 커서 키·토큰 서명 키를 만든다. 키를 저장소에 두지 않는다
     doFirst {
         val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
         environment("POCKETBANK_CURSOR_KEY", Base64.getEncoder().encodeToString(key))
+        val signingKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
+        environment("POCKETBANK_AUTH_SIGNING_KEY", Base64.getEncoder().encodeToString(signingKey.encoded))
     }
 }
```

### `channel-service/src/main/java/com/pocketbank/channel/package-info.java`

**왜:** 채널계가 이제 DB 를 갖는다.

```diff
diff --git a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/package-info.java b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/package-info.java
index 161d15b..4e06f1a 100644
--- a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/package-info.java
+++ b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/package-info.java
@@ -2,7 +2,7 @@
  * 채널계 (channel) — 고객 접점. 앱·웹이 호출하는 공개 REST API, 요청 검증, 거래 내역 커서 암호화.
  *
  * <ul>
- *   <li>DB 가 없다. 돈의 변경과 조회는 계정계, 타행 송금은 대외계 내부 API 에 HTTP 로 요청한다
+ *   <li>자기 DB 에는 로그인 사용자와 refresh token 만 둔다. 돈의 변경과 조회는 계정계, 타행 송금은 대외계 내부 API 에 HTTP 로 요청한다
  *   <li>멱등키는 받은 그대로 넘긴다. 같은 키로 다시 보내면 받는 서비스가 첫 결과를 돌려준다
  * </ul>
  */
```

### `channel-service/src/main/resources/application.yml`

**왜:** 채널계 DB 접속(앱 계정·Flyway 소유자 분리, 다른 서비스와 같은 시간 상한), 토큰 설정(access 15분, refresh 14일).

```diff
diff --git a/hyunsu/channel-service/src/main/resources/application.yml b/hyunsu/channel-service/src/main/resources/application.yml
index 2d31e19..f3baa6e 100644
--- a/hyunsu/channel-service/src/main/resources/application.yml
+++ b/hyunsu/channel-service/src/main/resources/application.yml
@@ -6,6 +6,38 @@ spring:
   config:
     import: optional:file:.env[.properties]
 
+  # 사용자·로그인 토큰. 앱은 권한이 좁은 앱 계정, Flyway 는 테이블 소유자 계정으로 접속한다
+  datasource:
+    url: jdbc:postgresql://localhost:${POSTGRES_PORT:55432}/pocketbank_channel
+    username: pocketbank_channel_app
+    password: ${POSTGRES_CHANNEL_APP_PASSWORD}
+    hikari:
+      # 아래 provider_disables_autocommit 과 짝이다
+      auto-commit: false
+      # 이유는 계정계 application.yml 과 같다(락·문장·유휴 트랜잭션 상한을 접속 파라미터로 건다)
+      data-source-properties:
+        options: "-c lock_timeout=3s -c statement_timeout=5s -c idle_in_transaction_session_timeout=10s"
+      connection-timeout: 3000
+      validation-timeout: 1000
+
+  transaction:
+    default-timeout: 10s
+
+  flyway:
+    user: pocketbank_channel
+    password: ${POSTGRES_CHANNEL_PASSWORD}
+
+  jpa:
+    open-in-view: false
+    hibernate:
+      ddl-auto: validate
+    properties:
+      hibernate:
+        jdbc:
+          time_zone: UTC
+        connection:
+          provider_disables_autocommit: true
+
 server:
   # 공개 API. 고객 앱·웹이 부르는 유일한 포트다
   port: ${CHANNEL_SERVICE_PORT:8080}
@@ -21,6 +53,12 @@ sentry:
   environment: ${SENTRY_ENVIRONMENT:local}
 
 pocketbank:
+  auth:
+    # access token 서명 키(RSA 2048, PKCS#8 DER 을 Base64). 환경변수로만 준다(.env.example 참고)
+    signing-key: ${POCKETBANK_AUTH_SIGNING_KEY:}
+    issuer: pocketbank-channel
+    access-token-ttl: 15m
+    refresh-token-ttl: 14d
   cursor:
     # 거래 내역 커서 암호화 키(Base64, 32바이트). 환경변수로만 준다
     key: ${POCKETBANK_CURSOR_KEY:}
```

### `common-web/src/main/java/com/pocketbank/shared/ErrorCode.java`

**왜:** 인증 실패 코드 4개. 없는 아이디와 틀린 비밀번호는 같은 코드로 답한다(가입된 아이디를 캐내지 못하게).

```diff
diff --git a/hyunsu/common-web/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/common-web/src/main/java/com/pocketbank/shared/ErrorCode.java
index 9b23356..cda29f3 100644
--- a/hyunsu/common-web/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/common-web/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -7,6 +7,12 @@ public enum ErrorCode {
     INVALID_REQUEST(HttpStatus.BAD_REQUEST, "요청 형식이 올바르지 않습니다"),
     NOT_FOUND(HttpStatus.NOT_FOUND, "요청한 API 가 없습니다"),
     METHOD_NOT_ALLOWED(HttpStatus.METHOD_NOT_ALLOWED, "지원하지 않는 요청 방식입니다"),
+    // 토큰이 없거나 만료·위조됐다. 어느 쪽인지 알리지 않는다
+    UNAUTHORIZED(HttpStatus.UNAUTHORIZED, "로그인이 필요합니다"),
+    // 없는 아이디와 틀린 비밀번호를 나누지 않는다. 나누면 가입된 아이디를 캐낼 수 있다
+    INVALID_CREDENTIALS(HttpStatus.UNAUTHORIZED, "아이디 또는 비밀번호를 확인해 주세요"),
+    INVALID_REFRESH_TOKEN(HttpStatus.UNAUTHORIZED, "다시 로그인해 주세요"),
+    LOGIN_ID_TAKEN(HttpStatus.CONFLICT, "이미 쓰고 있는 아이디입니다"),
     INVALID_OWNER_NAME(HttpStatus.BAD_REQUEST, "예금주 이름을 확인해 주세요"),
     INVALID_AMOUNT(HttpStatus.BAD_REQUEST, "금액을 확인해 주세요"),
     INVALID_CURSOR(HttpStatus.BAD_REQUEST, "거래 내역을 처음부터 다시 조회해 주세요"),
```

### `compose.yaml`

**왜:** postgres 에 채널계 DB 계정 비밀번호, 채널계 컨테이너에 DB·서명 키. 채널계가 이제 DB 를 기다린다.

```diff
diff --git a/hyunsu/compose.yaml b/hyunsu/compose.yaml
index 738516f..d2613f1 100644
--- a/hyunsu/compose.yaml
+++ b/hyunsu/compose.yaml
@@ -14,6 +14,8 @@ services:
       POSTGRES_INTERBANK_APP_PASSWORD: ${POSTGRES_INTERBANK_APP_PASSWORD:?.env 에 POSTGRES_INTERBANK_APP_PASSWORD 를 넣으세요(.env.example 참고)}
       POSTGRES_NOTIFICATION_PASSWORD: ${POSTGRES_NOTIFICATION_PASSWORD:?.env 에 POSTGRES_NOTIFICATION_PASSWORD 를 넣으세요(.env.example 참고)}
       POSTGRES_NOTIFICATION_APP_PASSWORD: ${POSTGRES_NOTIFICATION_APP_PASSWORD:?.env 에 POSTGRES_NOTIFICATION_APP_PASSWORD 를 넣으세요(.env.example 참고)}
+      POSTGRES_CHANNEL_PASSWORD: ${POSTGRES_CHANNEL_PASSWORD:?.env 에 POSTGRES_CHANNEL_PASSWORD 를 넣으세요(.env.example 참고)}
+      POSTGRES_CHANNEL_APP_PASSWORD: ${POSTGRES_CHANNEL_APP_PASSWORD:?.env 에 POSTGRES_CHANNEL_APP_PASSWORD 를 넣으세요(.env.example 참고)}
       # TZ 는 DB 를 처음 만들 때(initdb)만 서버 설정에 들어간다
       TZ: UTC
       PGTZ: UTC
@@ -139,12 +141,19 @@ services:
       POCKETBANK_ACCOUNT_SERVICE_URL: http://account-service:8081
       POCKETBANK_INTERBANK_SERVICE_URL: http://interbank-service:8082
       POCKETBANK_CURSOR_KEY: ${POCKETBANK_CURSOR_KEY:?.env 에 POCKETBANK_CURSOR_KEY 를 넣으세요(.env.example 참고)}
+      SPRING_DATASOURCE_URL: jdbc:postgresql://postgres:5432/pocketbank_channel
+      POSTGRES_CHANNEL_PASSWORD: ${POSTGRES_CHANNEL_PASSWORD}
+      POSTGRES_CHANNEL_APP_PASSWORD: ${POSTGRES_CHANNEL_APP_PASSWORD}
+      POCKETBANK_AUTH_SIGNING_KEY: ${POCKETBANK_AUTH_SIGNING_KEY:?.env 에 POCKETBANK_AUTH_SIGNING_KEY 를 넣으세요(.env.example 참고)}
       SENTRY_DSN: ${SENTRY_DSN:-}
       SENTRY_ENVIRONMENT: ${SENTRY_ENVIRONMENT:-local}
     volumes:
       - ./channel-service/build/libs:/app:ro
     labels:
       org.springframework.boot.ignore: true
+    depends_on:
+      postgres:
+        condition: service_healthy
     ports:
       - '127.0.0.1:${CHANNEL_SERVICE_PORT:-8080}:8080'
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/AccessTokens.java` (새 파일)

**왜:** access token 발급(sub = 사용자 id). 테스트가 직접 토큰을 만들 수 있게 public.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/AccessTokens.java	2026-12-14 17:10:35
@@ -0,0 +1,40 @@
+package com.pocketbank.channel.auth;
+
+import java.time.Instant;
+import java.util.UUID;
+import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
+import org.springframework.security.oauth2.jwt.JwsHeader;
+import org.springframework.security.oauth2.jwt.JwtClaimsSet;
+import org.springframework.security.oauth2.jwt.JwtEncoder;
+import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
+import org.springframework.stereotype.Component;
+
+// access token 발급. sub 는 사용자 id 다
+@Component
+public class AccessTokens {
+
+    private final JwtEncoder jwtEncoder;
+    private final AuthProperties properties;
+
+    AccessTokens(JwtEncoder jwtEncoder, AuthProperties properties) {
+        this.jwtEncoder = jwtEncoder;
+        this.properties = properties;
+    }
+
+    public String issue(UUID userId, Instant now) {
+        JwtClaimsSet claims = JwtClaimsSet.builder()
+                .issuer(properties.issuer())
+                .subject(userId.toString())
+                .issuedAt(now)
+                .expiresAt(expiresAt(now))
+                .build();
+        return jwtEncoder
+                .encode(JwtEncoderParameters.from(
+                        JwsHeader.with(SignatureAlgorithm.RS256).build(), claims))
+                .getTokenValue();
+    }
+
+    Instant expiresAt(Instant now) {
+        return now.plus(properties.accessTokenTtl());
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/AuthController.java` (새 파일)

**왜:** POST /api/auth/signup·login·refresh·logout. 요청 record 는 toString 에서 비밀번호·토큰을 가린다.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/AuthController.java	2026-12-14 17:10:35
@@ -0,0 +1,79 @@
+package com.pocketbank.channel.auth;
+
+import com.pocketbank.shared.ApiResponse;
+import jakarta.validation.Valid;
+import jakarta.validation.constraints.NotBlank;
+import jakarta.validation.constraints.NotNull;
+import jakarta.validation.constraints.Pattern;
+import org.springframework.http.HttpStatus;
+import org.springframework.web.bind.annotation.PostMapping;
+import org.springframework.web.bind.annotation.RequestBody;
+import org.springframework.web.bind.annotation.RequestMapping;
+import org.springframework.web.bind.annotation.ResponseStatus;
+import org.springframework.web.bind.annotation.RestController;
+
+@RestController
+@RequestMapping("/api/auth")
+class AuthController {
+
+    private final AuthService authService;
+
+    AuthController(AuthService authService) {
+        this.authService = authService;
+    }
+
+    @PostMapping("/signup")
+    @ResponseStatus(HttpStatus.CREATED)
+    ApiResponse<AuthTokens> signUp(@Valid @RequestBody SignUpRequest request) {
+        return ApiResponse.success(authService.signUp(request.loginId(), request.password()));
+    }
+
+    @PostMapping("/login")
+    ApiResponse<AuthTokens> logIn(@Valid @RequestBody LogInRequest request) {
+        return ApiResponse.success(authService.logIn(request.loginId(), request.password()));
+    }
+
+    @PostMapping("/refresh")
+    ApiResponse<AuthTokens> refresh(@Valid @RequestBody RefreshTokenRequest request) {
+        return ApiResponse.success(authService.refresh(request.refreshToken()));
+    }
+
+    @PostMapping("/logout")
+    ApiResponse<Void> logOut(@Valid @RequestBody RefreshTokenRequest request) {
+        authService.logOut(request.refreshToken());
+        return ApiResponse.success(null);
+    }
+
+    // 비밀번호: 공백 없는 ASCII 8~64자. bcrypt 는 72바이트 뒤를 버려 더 긴 비밀번호는 받지 않는다
+    record SignUpRequest(
+            @NotNull @Pattern(regexp = "[a-z0-9]{4,20}") String loginId,
+
+            @NotNull @Pattern(regexp = "[\\x21-\\x7E]{8,64}")
+            String password) {
+
+        @Override
+        public String toString() {
+            return "SignUpRequest[loginId=%s, password=****]".formatted(loginId);
+        }
+    }
+
+    record LogInRequest(
+            @NotNull @Pattern(regexp = "[a-z0-9]{4,20}") String loginId,
+
+            @NotNull @Pattern(regexp = "[\\x21-\\x7E]{8,64}")
+            String password) {
+
+        @Override
+        public String toString() {
+            return "LogInRequest[loginId=%s, password=****]".formatted(loginId);
+        }
+    }
+
+    record RefreshTokenRequest(@NotBlank String refreshToken) {
+
+        @Override
+        public String toString() {
+            return "RefreshTokenRequest[refreshToken=****]";
+        }
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/AuthProperties.java` (새 파일)

**왜:** 서명 키·발급자·만료 시간. 키는 toString 에서 가린다.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/AuthProperties.java	2026-12-14 17:08:49
@@ -0,0 +1,23 @@
+package com.pocketbank.channel.auth;
+
+import jakarta.validation.constraints.NotBlank;
+import jakarta.validation.constraints.NotNull;
+import java.time.Duration;
+import org.springframework.boot.context.properties.ConfigurationProperties;
+import org.springframework.validation.annotation.Validated;
+
+// signingKey: access token 서명 키(RSA, PKCS#8 DER 을 Base64). 공개키는 여기서 끌어낸다
+@Validated
+@ConfigurationProperties("pocketbank.auth")
+record AuthProperties(
+        @NotBlank String signingKey,
+        @NotBlank String issuer,
+        @NotNull Duration accessTokenTtl,
+        @NotNull Duration refreshTokenTtl) {
+
+    @Override
+    public String toString() {
+        return "AuthProperties[issuer=%s, accessTokenTtl=%s, refreshTokenTtl=%s, signingKey=****]"
+                .formatted(issuer, accessTokenTtl, refreshTokenTtl);
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/AuthService.java` (새 파일)

**왜:** 가입·로그인·재발급·로그아웃. bcrypt 계산은 트랜잭션 밖. 없는 아이디도 해시 비교를 한 번 해 응답 시간을 맞춘다. 재발급은 토큰 행을 잠그고, 이미 쓴 토큰이면 그 사용자 refresh 를 모두 끊고 **커밋한 뒤** 401.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/AuthService.java	2026-12-14 17:15:18
@@ -0,0 +1,142 @@
+package com.pocketbank.channel.auth;
+
+import com.pocketbank.shared.BusinessException;
+import com.pocketbank.shared.ErrorCode;
+import java.nio.charset.StandardCharsets;
+import java.security.MessageDigest;
+import java.security.NoSuchAlgorithmException;
+import java.security.SecureRandom;
+import java.time.Clock;
+import java.time.Instant;
+import java.time.temporal.ChronoUnit;
+import java.util.Base64;
+import java.util.HexFormat;
+import java.util.Optional;
+import java.util.UUID;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.dao.DataIntegrityViolationException;
+import org.springframework.security.crypto.password.PasswordEncoder;
+import org.springframework.stereotype.Service;
+import org.springframework.transaction.support.TransactionTemplate;
+
+// 가입·로그인·토큰 재발급·로그아웃. 비밀번호 해시 계산(느리다)은 트랜잭션 밖에서 한다. 그동안 커넥션을 쥐지 않는다
+@Service
+class AuthService {
+
+    private static final Logger log = LoggerFactory.getLogger(AuthService.class);
+    private static final SecureRandom RANDOM = new SecureRandom();
+
+    private final UserRepository users;
+    private final RefreshTokenRepository refreshTokens;
+    private final AccessTokens accessTokens;
+    private final PasswordEncoder passwordEncoder;
+    private final TransactionTemplate transactionTemplate;
+    private final AuthProperties properties;
+    private final Clock clock;
+    // 없는 아이디도 같은 비교를 한 번 한다. 바로 답하면 응답 시간으로 가입된 아이디를 가려낼 수 있다
+    private final String unknownUserHash;
+
+    AuthService(
+            UserRepository users,
+            RefreshTokenRepository refreshTokens,
+            AccessTokens accessTokens,
+            PasswordEncoder passwordEncoder,
+            TransactionTemplate transactionTemplate,
+            AuthProperties properties,
+            Clock clock) {
+        this.users = users;
+        this.refreshTokens = refreshTokens;
+        this.accessTokens = accessTokens;
+        this.passwordEncoder = passwordEncoder;
+        this.transactionTemplate = transactionTemplate;
+        this.properties = properties;
+        this.clock = clock;
+        this.unknownUserHash = passwordEncoder.encode(UUID.randomUUID().toString());
+    }
+
+    AuthTokens signUp(String loginId, String password) {
+        String passwordHash = passwordEncoder.encode(password);
+        Instant now = now();
+        return transactionTemplate.execute(tx -> {
+            UserEntity user = UserEntity.create(loginId, passwordHash, now);
+            try {
+                users.saveAndFlush(user);
+            } catch (DataIntegrityViolationException e) {
+                // 같은 아이디가 동시에 가입하면 늦은 쪽이 유일 제약에 걸린다
+                throw new BusinessException(ErrorCode.LOGIN_ID_TAKEN);
+            }
+            return issue(user.id(), now);
+        });
+    }
+
+    AuthTokens logIn(String loginId, String password) {
+        Optional<UserEntity> user = users.findByLoginId(loginId);
+        boolean matches = passwordEncoder.matches(
+                password, user.map(UserEntity::passwordHash).orElse(unknownUserHash));
+        if (user.isEmpty() || !matches) {
+            throw new BusinessException(ErrorCode.INVALID_CREDENTIALS);
+        }
+        Instant now = now();
+        return transactionTemplate.execute(tx -> issue(user.get().id(), now));
+    }
+
+    // 쓴 refresh token 은 다시 받지 않는다. 이미 쓴 토큰이 또 오면 탈취로 보고 그 사용자의 refresh token 을 모두 끊는다
+    AuthTokens refresh(String refreshToken) {
+        Instant now = now();
+        Refreshed refreshed = transactionTemplate.execute(tx -> {
+            Optional<RefreshTokenEntity> found = refreshTokens.findForUpdateByTokenHash(hash(refreshToken));
+            if (found.isEmpty() || !found.get().isLive(now)) {
+                return Refreshed.REJECTED;
+            }
+            RefreshTokenEntity token = found.get();
+            if (token.isUsed()) {
+                refreshTokens.revokeAll(token.userId(), now);
+                log.warn("refresh token reused, revoked all refresh tokens userId={}", token.userId());
+                return Refreshed.REJECTED;
+            }
+            token.markUsed(now);
+            return new Refreshed(issue(token.userId(), now));
+        });
+        // 함정: 트랜잭션 안에서 예외로 거절하면 위의 일괄 폐기도 롤백된다. 커밋한 뒤에 거절한다
+        if (refreshed.tokens() == null) {
+            throw new BusinessException(ErrorCode.INVALID_REFRESH_TOKEN);
+        }
+        return refreshed.tokens();
+    }
+
+    void logOut(String refreshToken) {
+        Instant now = now();
+        transactionTemplate.executeWithoutResult(
+                tx -> refreshTokens.findForUpdateByTokenHash(hash(refreshToken)).ifPresent(token -> token.revoke(now)));
+    }
+
+    private AuthTokens issue(UUID userId, Instant now) {
+        byte[] random = new byte[32];
+        RANDOM.nextBytes(random);
+        String refreshToken = Base64.getUrlEncoder().withoutPadding().encodeToString(random);
+        Instant refreshExpiresAt = now.plus(properties.refreshTokenTtl());
+        refreshTokens.save(RefreshTokenEntity.issue(userId, hash(refreshToken), now, refreshExpiresAt));
+        return new AuthTokens(
+                accessTokens.issue(userId, now), accessTokens.expiresAt(now), refreshToken, refreshExpiresAt);
+    }
+
+    // TIMESTAMPTZ 는 마이크로초까지만 저장한다
+    private Instant now() {
+        return clock.instant().truncatedTo(ChronoUnit.MICROS);
+    }
+
+    private static String hash(String refreshToken) {
+        try {
+            return HexFormat.of()
+                    .formatHex(
+                            MessageDigest.getInstance("SHA-256").digest(refreshToken.getBytes(StandardCharsets.UTF_8)));
+        } catch (NoSuchAlgorithmException e) {
+            throw new IllegalStateException(e);
+        }
+    }
+
+    private record Refreshed(AuthTokens tokens) {
+        static final Refreshed REJECTED = new Refreshed(null);
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/AuthTokens.java` (새 파일)

**왜:** 응답. 토큰 원문이 로그에 찍히지 않게 toString 을 가린다.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/AuthTokens.java	2026-12-14 17:10:35
@@ -0,0 +1,14 @@
+package com.pocketbank.channel.auth;
+
+import java.time.Instant;
+
+// 로그인·재발급 결과. 토큰 원문이 로그에 찍히지 않게 toString 을 가린다
+record AuthTokens(
+        String accessToken, Instant accessTokenExpiresAt, String refreshToken, Instant refreshTokenExpiresAt) {
+
+    @Override
+    public String toString() {
+        return "AuthTokens[accessTokenExpiresAt=%s, refreshTokenExpiresAt=%s]"
+                .formatted(accessTokenExpiresAt, refreshTokenExpiresAt);
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/JwksController.java` (새 파일)

**왜:** 다른 서비스·FE 서버가 공개키로 검증하도록 JWKS 를 내보낸다.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/JwksController.java	2026-12-14 17:08:49
@@ -0,0 +1,23 @@
+package com.pocketbank.channel.auth;
+
+import com.nimbusds.jose.jwk.JWKSet;
+import com.nimbusds.jose.jwk.RSAKey;
+import java.util.Map;
+import org.springframework.web.bind.annotation.GetMapping;
+import org.springframework.web.bind.annotation.RestController;
+
+// access token 검증용 공개키(JWK Set 표준 형식이라 ApiResponse 로 감싸지 않는다)
+@RestController
+class JwksController {
+
+    private final Map<String, Object> publicKeys;
+
+    JwksController(RSAKey signingKey) {
+        this.publicKeys = new JWKSet(signingKey.toPublicJWK()).toJSONObject();
+    }
+
+    @GetMapping("/.well-known/jwks.json")
+    Map<String, Object> jwks() {
+        return publicKeys;
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/JwtConfig.java` (새 파일)

**왜:** 환경변수의 RSA 개인키로 서명, 그 공개키로 검증(RS256 만, iss 확인).

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/JwtConfig.java	2026-12-14 17:26:29
@@ -0,0 +1,60 @@
+package com.pocketbank.channel.auth;
+
+import com.nimbusds.jose.JOSEException;
+import com.nimbusds.jose.JWSAlgorithm;
+import com.nimbusds.jose.jwk.JWKSet;
+import com.nimbusds.jose.jwk.KeyUse;
+import com.nimbusds.jose.jwk.RSAKey;
+import com.nimbusds.jose.jwk.source.ImmutableJWKSet;
+import java.security.GeneralSecurityException;
+import java.security.KeyFactory;
+import java.security.interfaces.RSAPrivateCrtKey;
+import java.security.interfaces.RSAPublicKey;
+import java.security.spec.PKCS8EncodedKeySpec;
+import java.security.spec.RSAPublicKeySpec;
+import java.util.Base64;
+import org.springframework.boot.context.properties.EnableConfigurationProperties;
+import org.springframework.context.annotation.Bean;
+import org.springframework.context.annotation.Configuration;
+import org.springframework.security.oauth2.jose.jws.SignatureAlgorithm;
+import org.springframework.security.oauth2.jwt.JwtDecoder;
+import org.springframework.security.oauth2.jwt.JwtEncoder;
+import org.springframework.security.oauth2.jwt.JwtValidators;
+import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
+import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
+
+// access token(JWT, RS256). 채널계만 개인키로 서명하고, 검증은 공개키로 한다(다른 서비스는 JWKS 로 받는다)
+@Configuration(proxyBeanMethods = false)
+@EnableConfigurationProperties(AuthProperties.class)
+class JwtConfig {
+
+    @Bean
+    RSAKey signingKey(AuthProperties properties) throws GeneralSecurityException, JOSEException {
+        KeyFactory rsa = KeyFactory.getInstance("RSA");
+        RSAPrivateCrtKey privateKey = (RSAPrivateCrtKey)
+                rsa.generatePrivate(new PKCS8EncodedKeySpec(Base64.getDecoder().decode(properties.signingKey())));
+        RSAPublicKey publicKey = (RSAPublicKey)
+                rsa.generatePublic(new RSAPublicKeySpec(privateKey.getModulus(), privateKey.getPublicExponent()));
+        return new RSAKey.Builder(publicKey)
+                .privateKey(privateKey)
+                .keyUse(KeyUse.SIGNATURE)
+                .algorithm(JWSAlgorithm.RS256)
+                .keyIDFromThumbprint()
+                .build();
+    }
+
+    @Bean
+    JwtEncoder jwtEncoder(RSAKey signingKey) {
+        return new NimbusJwtEncoder(new ImmutableJWKSet<>(new JWKSet(signingKey)));
+    }
+
+    // 서명과 만료(exp·nbf)에 더해 발급자(iss)도 본다
+    @Bean
+    JwtDecoder jwtDecoder(RSAKey signingKey, AuthProperties properties) throws JOSEException {
+        NimbusJwtDecoder decoder = NimbusJwtDecoder.withPublicKey(signingKey.toRSAPublicKey())
+                .signatureAlgorithm(SignatureAlgorithm.RS256)
+                .build();
+        decoder.setJwtValidator(JwtValidators.createDefaultWithIssuer(properties.issuer()));
+        return decoder;
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/RefreshTokenEntity.java` (새 파일)

**왜:** refresh token 행. used_at·revoked_at 만 바뀐다.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/RefreshTokenEntity.java	2026-12-14 17:09:32
@@ -0,0 +1,72 @@
+package com.pocketbank.channel.auth;
+
+import jakarta.persistence.Column;
+import jakarta.persistence.Entity;
+import jakarta.persistence.GeneratedValue;
+import jakarta.persistence.GenerationType;
+import jakarta.persistence.Id;
+import jakarta.persistence.Table;
+import java.time.Instant;
+import java.util.UUID;
+
+// 앱 계정은 used_at·revoked_at 만 바꿀 수 있다. 나머지 열은 updatable = false 라 UPDATE 문에 들어가지 않는다
+@Entity
+@Table(name = "refresh_tokens")
+class RefreshTokenEntity {
+
+    @Id
+    @GeneratedValue(strategy = GenerationType.IDENTITY)
+    @Column(name = "id", updatable = false)
+    private Long id;
+
+    @Column(name = "user_id", nullable = false, updatable = false)
+    private UUID userId;
+
+    @Column(name = "token_hash", nullable = false, updatable = false)
+    private String tokenHash;
+
+    @Column(name = "expires_at", nullable = false, updatable = false)
+    private Instant expiresAt;
+
+    @Column(name = "created_at", nullable = false, updatable = false)
+    private Instant createdAt;
+
+    @Column(name = "used_at")
+    private Instant usedAt;
+
+    @Column(name = "revoked_at")
+    private Instant revokedAt;
+
+    protected RefreshTokenEntity() {}
+
+    static RefreshTokenEntity issue(UUID userId, String tokenHash, Instant now, Instant expiresAt) {
+        RefreshTokenEntity token = new RefreshTokenEntity();
+        token.userId = userId;
+        token.tokenHash = tokenHash;
+        token.createdAt = now;
+        token.expiresAt = expiresAt;
+        return token;
+    }
+
+    UUID userId() {
+        return userId;
+    }
+
+    boolean isLive(Instant now) {
+        return revokedAt == null && now.isBefore(expiresAt);
+    }
+
+    boolean isUsed() {
+        return usedAt != null;
+    }
+
+    void markUsed(Instant now) {
+        usedAt = now;
+    }
+
+    void revoke(Instant now) {
+        if (revokedAt == null) {
+            revokedAt = now;
+        }
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/RefreshTokenRepository.java` (새 파일)

**왜:** 해시로 잠가 읽기(동시 재발급 줄 세우기), 사용자 refresh 일괄 폐기.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/RefreshTokenRepository.java	2026-12-14 17:15:36
@@ -0,0 +1,21 @@
+package com.pocketbank.channel.auth;
+
+import java.time.Instant;
+import java.util.Optional;
+import java.util.UUID;
+import org.springframework.data.jpa.repository.JpaRepository;
+import org.springframework.data.jpa.repository.Lock;
+import org.springframework.data.jpa.repository.Modifying;
+import org.springframework.data.jpa.repository.Query;
+import org.springframework.data.repository.query.Param;
+
+interface RefreshTokenRepository extends JpaRepository<RefreshTokenEntity, Long> {
+
+    // 같은 토큰으로 동시에 온 재발급을 줄 세운다. 둘 다 "아직 안 씀"으로 읽으면 새 토큰이 두 벌 나간다
+    @Lock(jakarta.persistence.LockModeType.PESSIMISTIC_WRITE)
+    Optional<RefreshTokenEntity> findForUpdateByTokenHash(String tokenHash);
+
+    @Modifying
+    @Query("UPDATE RefreshTokenEntity t SET t.revokedAt = :now WHERE t.userId = :userId AND t.revokedAt IS NULL")
+    int revokeAll(@Param("userId") UUID userId, @Param("now") Instant now);
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/SecurityConfig.java` (새 파일)

**왜:** /api/** 는 access token 이 있어야 한다. 401 도 ApiResponse 형식. 세션 없음·CSRF 해제(쿠키 인증이 없다). /api/auth/** 에서는 Bearer 헤더를 읽지 않는다(만료 토큰을 실은 재발급이 막히던 문제, 리뷰에서 발견).

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/SecurityConfig.java	2026-12-14 17:27:33
@@ -0,0 +1,64 @@
+package com.pocketbank.channel.auth;
+
+import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.ErrorCode;
+import org.springframework.context.annotation.Bean;
+import org.springframework.context.annotation.Configuration;
+import org.springframework.http.HttpHeaders;
+import org.springframework.http.MediaType;
+import org.springframework.security.config.Customizer;
+import org.springframework.security.config.annotation.web.builders.HttpSecurity;
+import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
+import org.springframework.security.config.http.SessionCreationPolicy;
+import org.springframework.security.crypto.factory.PasswordEncoderFactories;
+import org.springframework.security.crypto.password.PasswordEncoder;
+import org.springframework.security.oauth2.server.resource.web.BearerTokenResolver;
+import org.springframework.security.oauth2.server.resource.web.DefaultBearerTokenResolver;
+import org.springframework.security.web.AuthenticationEntryPoint;
+import org.springframework.security.web.SecurityFilterChain;
+import org.springframework.security.web.servlet.util.matcher.PathPatternRequestMatcher;
+import org.springframework.security.web.util.matcher.RequestMatcher;
+import tools.jackson.databind.json.JsonMapper;
+
+// 로그인·토큰 재발급·헬스 체크·공개키 말고는 access token 이 있어야 부를 수 있다
+@Configuration(proxyBeanMethods = false)
+class SecurityConfig {
+
+    @Bean
+    SecurityFilterChain apiSecurity(HttpSecurity http, JsonMapper jsonMapper) {
+        AuthenticationEntryPoint unauthorized = (request, response, exception) -> {
+            response.setStatus(ErrorCode.UNAUTHORIZED.status().value());
+            response.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer");
+            response.setContentType(MediaType.APPLICATION_JSON_VALUE);
+            jsonMapper.writeValue(response.getOutputStream(), ApiResponse.failure(ErrorCode.UNAUTHORIZED));
+        };
+        // 함정: Bearer 헤더가 있으면 permitAll 경로에서도 먼저 검증한다. 만료된 access token 을 실은 재발급이 401 로 막힌다
+        RequestMatcher authApi = PathPatternRequestMatcher.withDefaults().matcher("/api/auth/**");
+        DefaultBearerTokenResolver bearerTokens = new DefaultBearerTokenResolver();
+        BearerTokenResolver ignoreOnAuthApi =
+                request -> authApi.matches(request) ? null : bearerTokens.resolve(request);
+        return http
+                // 쿠키가 아니라 Authorization 헤더로만 인증해 브라우저가 자동으로 실어 보내는 요청(CSRF)이 통하지 않는다
+                .csrf(AbstractHttpConfigurer::disable)
+                .sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
+                .httpBasic(AbstractHttpConfigurer::disable)
+                .formLogin(AbstractHttpConfigurer::disable)
+                .logout(AbstractHttpConfigurer::disable)
+                .authorizeHttpRequests(requests -> requests.requestMatchers(
+                                "/api/health", "/api/auth/**", "/.well-known/jwks.json", "/error")
+                        .permitAll()
+                        .anyRequest()
+                        .authenticated())
+                .oauth2ResourceServer(server -> server.jwt(Customizer.withDefaults())
+                        .bearerTokenResolver(ignoreOnAuthApi)
+                        .authenticationEntryPoint(unauthorized))
+                .exceptionHandling(handling -> handling.authenticationEntryPoint(unauthorized))
+                .build();
+    }
+
+    // 저장 형식 앞에 {bcrypt} 처럼 방식이 붙는다. 나중에 방식을 바꿔도 예전 해시를 읽는다
+    @Bean
+    PasswordEncoder passwordEncoder() {
+        return PasswordEncoderFactories.createDelegatingPasswordEncoder();
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/UserEntity.java` (새 파일)

**왜:** 사용자. 모든 열 updatable = false(앱 계정에 UPDATE 권한이 없다).

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/UserEntity.java	2026-12-14 17:09:32
@@ -0,0 +1,45 @@
+package com.pocketbank.channel.auth;
+
+import jakarta.persistence.Column;
+import jakarta.persistence.Entity;
+import jakarta.persistence.Id;
+import jakarta.persistence.Table;
+import java.time.Instant;
+import java.util.UUID;
+
+@Entity
+@Table(name = "users")
+class UserEntity {
+
+    @Id
+    @Column(name = "id", updatable = false)
+    private UUID id;
+
+    @Column(name = "login_id", nullable = false, updatable = false)
+    private String loginId;
+
+    @Column(name = "password_hash", nullable = false, updatable = false)
+    private String passwordHash;
+
+    @Column(name = "created_at", nullable = false, updatable = false)
+    private Instant createdAt;
+
+    protected UserEntity() {}
+
+    static UserEntity create(String loginId, String passwordHash, Instant now) {
+        UserEntity user = new UserEntity();
+        user.id = UUID.randomUUID();
+        user.loginId = loginId;
+        user.passwordHash = passwordHash;
+        user.createdAt = now;
+        return user;
+    }
+
+    UUID id() {
+        return id;
+    }
+
+    String passwordHash() {
+        return passwordHash;
+    }
+}
```

### `channel-service/src/main/java/com/pocketbank/channel/auth/UserRepository.java` (새 파일)

**왜:** 아이디로 찾기.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/java/com/pocketbank/channel/auth/UserRepository.java	2026-12-14 17:09:32
@@ -0,0 +1,10 @@
+package com.pocketbank.channel.auth;
+
+import java.util.Optional;
+import java.util.UUID;
+import org.springframework.data.jpa.repository.JpaRepository;
+
+interface UserRepository extends JpaRepository<UserEntity, UUID> {
+
+    Optional<UserEntity> findByLoginId(String loginId);
+}
```

### `channel-service/src/main/resources/db/migration/V1__create_users_and_refresh_tokens.sql` (새 파일)

**왜:** 사용자(아이디·bcrypt 해시)와 refresh token(SHA-256 해시만). 앱 계정은 users 를 고치지 못하고, refresh_tokens 는 used_at·revoked_at 만 바꾼다. 지울 권한은 없다.

```diff
--- /dev/null	2026-12-14 17:27:54
+++ channel-service/src/main/resources/db/migration/V1__create_users_and_refresh_tokens.sql	2026-12-14 17:11:04
@@ -0,0 +1,31 @@
+-- 로그인 사용자. id 는 access token 의 sub 다
+CREATE TABLE users (
+    id            UUID         NOT NULL,
+    login_id      VARCHAR(20)  NOT NULL,
+    password_hash VARCHAR(100) NOT NULL,
+    created_at    TIMESTAMPTZ  NOT NULL,
+    CONSTRAINT pk_users PRIMARY KEY (id),
+    CONSTRAINT uq_users_login_id UNIQUE (login_id),
+    CONSTRAINT ck_users_login_id CHECK (login_id ~ '^[a-z0-9]{4,20}$')
+);
+
+-- refresh token. 원문은 두지 않고 SHA-256 만 둔다. 한 번 쓰면 used_at 이 찍히고 새 토큰으로 바뀐다
+CREATE TABLE refresh_tokens (
+    id         BIGINT GENERATED ALWAYS AS IDENTITY,
+    user_id    UUID        NOT NULL,
+    token_hash VARCHAR(64) NOT NULL,
+    expires_at TIMESTAMPTZ NOT NULL,
+    created_at TIMESTAMPTZ NOT NULL,
+    used_at    TIMESTAMPTZ,
+    revoked_at TIMESTAMPTZ,
+    CONSTRAINT pk_refresh_tokens PRIMARY KEY (id),
+    CONSTRAINT uq_refresh_tokens_token_hash UNIQUE (token_hash),
+    CONSTRAINT fk_refresh_tokens_user FOREIGN KEY (user_id) REFERENCES users (id),
+    CONSTRAINT ck_refresh_tokens_token_hash CHECK (token_hash ~ '^[0-9a-f]{64}$')
+);
+
+CREATE INDEX ix_refresh_tokens_user ON refresh_tokens (user_id);
+
+GRANT SELECT, INSERT ON users TO pocketbank_channel_app;
+GRANT SELECT, INSERT ON refresh_tokens TO pocketbank_channel_app;
+GRANT UPDATE (used_at, revoked_at) ON refresh_tokens TO pocketbank_channel_app;
```

### `docker/postgres/initdb/04-create-channel-db.sh` (새 파일)

**왜:** 채널계 전용 database·소유자·앱 계정. 다른 서비스 계정은 접속하지 못한다(REVOKE CONNECT).

```diff
--- /dev/null	2026-12-14 17:27:54
+++ docker/postgres/initdb/04-create-channel-db.sh	2026-12-14 17:06:39
@@ -0,0 +1,14 @@
+#!/bin/sh
+# 채널계(channel-service) 전용 database 와 계정(소유자 = Flyway, 앱 = 실행)을 만든다. 사용자·로그인 토큰을 둔다
+# 이미 있는 로컬 볼륨에는 자동으로 돌지 않는다: docker compose exec postgres sh /docker-entrypoint-initdb.d/04-create-channel-db.sh
+set -eu
+psql -v ON_ERROR_STOP=1 \
+    -v owner_password="$POSTGRES_CHANNEL_PASSWORD" \
+    -v app_password="$POSTGRES_CHANNEL_APP_PASSWORD" \
+    --username "$POSTGRES_USER" --dbname "$POSTGRES_DB" <<'SQL'
+CREATE ROLE pocketbank_channel LOGIN PASSWORD :'owner_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
+CREATE ROLE pocketbank_channel_app LOGIN PASSWORD :'app_password' NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION;
+CREATE DATABASE pocketbank_channel OWNER pocketbank_channel;
+REVOKE CONNECT ON DATABASE pocketbank_channel FROM PUBLIC;
+GRANT CONNECT ON DATABASE pocketbank_channel TO pocketbank_channel_app;
+SQL
```

## 테스트

| 테스트 | 변경 |
|---|---|
| `UnauthenticatedAccessTest` 로그인하지_않은_출금은_401이고_계정계를_부르지_않는다 | 추가(재현). 401 본문 `UNAUTHORIZED`·`WWW-Authenticate: Bearer` 확인 |
| `AuthTest` 가입하면_받은_access_token으로_계좌_API를_부른다 | 추가 |
| `AuthTest` 비밀번호는_원문이_아니라_해시로_저장한다 | 추가 |
| `AuthTest` 같은_아이디로는_가입하지_못한다 | 추가(409 `LOGIN_ID_TAKEN`) |
| `AuthTest` 틀린_비밀번호와_없는_아이디는_같은_401로_답한다 | 추가(응답 본문까지 같음) |
| `AuthTest` 로그인하면_새_토큰을_준다 | 추가 |
| `AuthTest` 만료되거나_다른_키로_서명하거나_발급자가_다른_access_token은_401 | 추가 |
| `AuthTest` 공개키_JWKS로_access_token을_검증할_수_있다 | 추가 |
| `AuthTest` refresh_token은_한_번만_쓰고_새_토큰으로_바꾼다 | 추가 |
| `AuthTest` 이미_쓴_refresh_token이_다시_오면_그_사용자의_refresh_token을_모두_끊는다 | 추가 |
| `AuthTest` 같은_refresh_token으로_동시에_재발급하면_한_쪽만_새_토큰을_받는다 | 추가(4건 동시) |
| `AuthTest` 만료된_access_token을_실어_보내도_재발급은_된다 | 추가(리뷰에서 발견, 재현 실패 → 통과) |
| `AuthTest` 로그아웃한_refresh_token은_쓸_수_없다 / 없는_refresh_token은_401 | 추가 |
| `AuthTest` 앱_계정은_사용자와_토큰을_고치거나_지울_수_없다 | 추가 |
| `AccountControllerTest`·`DownstreamResilienceTest` | 테스트마다 access token 을 실어 부름, 채널계 DB 컨테이너 |
| 채널계 `TestcontainersConfiguration` | 추가(채널계 DB) |
| 계정계·대외계·알림 `TestcontainersConfiguration` | 새 초기화 스크립트의 env 두 개 |
| system-test `RunningServices`·두 테스트 | 채널계 DB·서명 키, 띄운 뒤 가입해 받은 토큰을 실어 부름 |

## 검증

- 재현: 토큰 없는 출금이 계정계까지 전달(실패) → 401(통과). 리뷰 반례 "만료 Bearer 를 실은 재발급 401" 도 실패 → 통과
- 돌연변이 4개 모두 잡힘: 발급자 검증 제거, 재사용 폐기를 트랜잭션 안에서 예외로 거절(폐기 롤백), 재발급 잠금 제거(동시 재발급 두 벌), `/api/auth/**` Bearer 무시 제거
- 비판 에이전트 2개: MUST FIX 없음. 반영 — 공개 경로 Bearer 무시, 401 형식 테스트, `DELETE FROM users` 권한 단언, `JwtConfig` 주석 사실대로, `provider_disables_autocommit` 짝 맞춤
- `./gradlew check`: 종료 코드 0 (system-test 포함)

## 검토 결과

- **사용자 결정(2026-12-14)**: 같은 refresh token 으로 정상 사용자가 동시에 재발급하면(탭 여러 개, 프록시 병렬 요청) 늦은 요청이 재사용으로 판정돼 먼저 받은 새 토큰까지 끊긴다. 서버 규칙은 엄격하게 두고 **FE 가 재발급을 한 번에 하나만(single-flight)** 하게 만든다(22-3). 서버 유예는 두지 않는다
- **DEFER(22-2)**: 아직 "내 계좌만" 확인이 없다. 로그인한 누구나 아무 계좌를 부를 수 있다. access token 에 `aud` 가 없다(다른 서비스가 JWKS 로 검증할 때 넣는다)
- **DEFER**: 로그인·가입 횟수 제한이 없다. bcrypt 가 무거워 무차별 대입과 CPU 고갈 대상이다. 외부 공개 전 필수, 10,000 TPS 측정에서는 로그인을 부하 경로에서 뺀다
- **DEFER**: refresh_tokens 정리 작업 없음(앱 계정에 DELETE 권한 없음). 서명 키 교체 경로 없음(키를 바꾸면 모든 access token 무효). 로그아웃·재사용 감지 뒤에도 access token 은 최대 15분(+시계 오차 60초) 유효
- **ALTERNATIVE**: refresh 를 로그인 단위 묶음(family_id)으로 끊으면 다른 기기 세션은 살린다. 지금은 사용자 단위로 모두 끊는다
- **ALTERNATIVE**: 가입 API 는 409 로 가입된 아이디를 알려 준다. 로그인의 시간 맞추기와 별개로 남는 노출이며, 실무에서도 흔히 받아들이는 절충이다(막으려면 속도 제한과 함께)
- **KEEP**: 가입은 지정 UUID 라 JPA `merge` 가 INSERT 전에 SELECT 를 한 번 더 한다. 가입은 드물어 그대로 둔다

## 바뀐 파일

- 운영: 위 diff 의 파일 전부(새 파일 15개 포함)
- 테스트: `channel-service/src/test/java/com/pocketbank/{TestcontainersConfiguration, channel/auth/AuthTest, channel/auth/UnauthenticatedAccessTest, channel/api/AccountControllerTest, channel/api/DownstreamResilienceTest}.java`, 계정계·대외계·알림 `TestcontainersConfiguration`, `system-test` 의 `RunningServices`·`InterbankFailurePropagationTest`·`TransactionNotificationTest`
- `ROADMAP.md`, 이 문서

## 로컬에서 띄우려면

- `.env` 에 `POSTGRES_CHANNEL_PASSWORD`·`POSTGRES_CHANNEL_APP_PASSWORD`·`POCKETBANK_AUTH_SIGNING_KEY` 를 넣는다(`.env.example` 의 명령)
- 이미 있는 DB 볼륨: postgres 컨테이너를 다시 만들어 새 env 를 넣은 뒤 `docker compose exec postgres sh /docker-entrypoint-initdb.d/04-create-channel-db.sh`

## 남은 작업

- 22-2 계좌 소유자 확인("내 계좌만", 남의 계좌는 404)
- 22-3 Next.js + next-auth FE(라우트 핸들러 프록시, 재발급 single-flight, 결제 버튼에서 멱등키)
- 22-3 에서 재발급 single-flight(사용자 결정)
