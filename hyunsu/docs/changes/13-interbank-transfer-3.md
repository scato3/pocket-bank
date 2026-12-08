# 레슨 13 · 타행 송금 ③ 로컬 가짜 상대 은행

- 범위: 로컬에서 타행 송금을 끝까지(송금 → 응답 유실 → 복구 조회) 돌려 보는 가짜 상대 은행. Gradle 하위 프로젝트 `fake-bank` + compose 서비스. 테스트는 그대로 WireMock
- 상태: 푸시
- 규격: `14-interbank-recovery.md`의 "상대 은행 규격"(송금 멱등, 조회 404 `NOT_FOUND` 본문, 처리 마감 10분)
- 직접 정한 것: 처리 결과는 메모리에만 둔다(다시 띄우면 지워진다). 응답 지연·거절 계좌는 환경변수로 바꾼다

---

## 쓰는 법

```
./gradlew bootRun                                   # :fake-bank:bootJar → compose(postgres, fake-bank) → 은행 앱
FAKE_BANK_RESPONSE_DELAY=5s ./gradlew bootRun       # 처리는 하고 응답을 5초 늦춘다 → 은행 앱은 3초에 끊고 202 UNKNOWN
                                                    # 1분 뒤 복구 작업이 조회해 SUCCEEDED 로 닫는다
받는 계좌번호가 9999 로 끝나면 거절 → 422 INTERBANK_TRANSFER_REJECTED
```

## 코드

```kotlin
// 로컬에서 타행 송금을 끝까지 돌려 보는 가짜 상대 은행. 운영 코드가 아니다
plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// compose 가 이 이름으로 jar 를 찾는다
tasks.bootJar {
    archiveFileName = "fake-bank.jar"
}
```

```java
package com.pocketbank.fakebank;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

// 상대 은행 규격: 송금(같은 요청 번호는 한 번만 처리하고 같은 결과), 조회(없으면 404 NOT_FOUND), 처리 마감
// 처리 결과는 메모리에만 둔다. 다시 띄우면 지워져 그 전 송금은 조회에서 NOT_FOUND 가 된다
@RestController
class FakeBankController {

    private static final Logger log = LoggerFactory.getLogger(FakeBankController.class);

    private final Map<String, String> processed = new ConcurrentHashMap<>();
    private final FakeBankProperties properties;
    private final Clock clock;

    FakeBankController(FakeBankProperties properties, Clock clock) {
        this.properties = properties;
        this.clock = clock;
    }

    @PostMapping("/transfers")
    BankResponse transfer(@RequestBody BankRequest request) throws InterruptedException {
        String status = processed.computeIfAbsent(request.requestId(), id -> decide(request));
        log.info("transfer requestId={} status={}", request.requestId(), status);
        Thread.sleep(properties.responseDelay());
        return new BankResponse(status);
    }

    @GetMapping("/transfers/{requestId}")
    ResponseEntity<BankResponse> inquire(@PathVariable String requestId) {
        String status = processed.get(requestId);
        if (status == null) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(new BankResponse("NOT_FOUND"));
        }
        return ResponseEntity.ok(new BankResponse(status));
    }

    private String decide(BankRequest request) {
        if (Instant.now(clock).isAfter(request.requestedAt().plus(properties.processingCutoff()))) {
            return "REJECTED";
        }
        if (request.accountNumber().endsWith(properties.rejectSuffix())) {
            return "REJECTED";
        }
        return "COMPLETED";
    }

    record BankRequest(
            String requestId, String bankCode, String accountNumber, BigDecimal amount, Instant requestedAt) {}

    record BankResponse(String status) {}
}
```

```java
package com.pocketbank.fakebank;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

// responseDelay: 처리한 뒤 응답을 늦춘다. 은행 앱의 읽기 상한(3초)보다 길면 "입금은 됐는데 응답을 못 받음"이 된다
// rejectSuffix: 이 문자열로 끝나는 계좌번호는 거절한다(없는 계좌)
// processingCutoff: requestedAt 에서 이만큼 지난 요청은 처리하지 않는다(규격 10분)
@ConfigurationProperties(prefix = "fake-bank")
record FakeBankProperties(Duration responseDelay, String rejectSuffix, Duration processingCutoff) {}
```

```yaml
server:
  port: 8080

fake-bank:
  response-delay: ${FAKE_BANK_RESPONSE_DELAY:0s}
  reject-suffix: ${FAKE_BANK_REJECT_SUFFIX:9999}
  processing-cutoff: 10m
```

`FakeBankApplication`: 메인 클래스와 `Clock` 빈

```diff
diff --git a/hyunsu/build.gradle.kts b/hyunsu/build.gradle.kts
index bb0b248..ab0c3e3 100644
--- a/hyunsu/build.gradle.kts
+++ b/hyunsu/build.gradle.kts
@@ -81,6 +81,8 @@ tasks.withType<Test> {
 
 tasks.bootRun {
     jvmArgs("-Duser.timezone=UTC")
+    // compose 가 띄우는 가짜 상대 은행이 이 jar 를 쓴다
+    dependsOn(":fake-bank:bootJar")
 }
 
 // main() 은 @SpringBootTest 가 거치지 않아 측정할 수 없고, Q 클래스는 생성 코드라 커버리지에서 뺀다
diff --git a/hyunsu/compose.yaml b/hyunsu/compose.yaml
index ec9382c..b7c73a2 100644
--- a/hyunsu/compose.yaml
+++ b/hyunsu/compose.yaml
@@ -1,4 +1,4 @@
-# 로컬 PostgreSQL. ./gradlew bootRun 이 띄운다. 접속 정보는 application.yml 이 .env 에서 읽는다
+# 로컬 PostgreSQL 과 가짜 상대 은행. ./gradlew bootRun 이 띄운다. 접속 정보는 application.yml 이 .env 에서 읽는다
 services:
   postgres:
     # 테스트(TestcontainersConfiguration)와 같은 이미지여야 한다
@@ -29,5 +29,20 @@ services:
       # 이 컴퓨터에서만 열어 둔다
       - '127.0.0.1:${POSTGRES_PORT:-55432}:5432'
 
+  # 가짜 상대 은행(타행 송금). jar 는 ./gradlew bootRun 이 먼저 만든다(:fake-bank:bootJar)
+  # 응답 지연: FAKE_BANK_RESPONSE_DELAY=5s 로 띄우면 "입금은 됐는데 응답을 못 받음"이 되고 복구 작업이 조회로 닫는다
+  fake-bank:
+    image: 'eclipse-temurin:25-jre'
+    command: ['java', '-jar', '/app/fake-bank.jar']
+    environment:
+      FAKE_BANK_RESPONSE_DELAY: ${FAKE_BANK_RESPONSE_DELAY:-0s}
+      FAKE_BANK_REJECT_SUFFIX: ${FAKE_BANK_REJECT_SUFFIX:-9999}
+    volumes:
+      - ./fake-bank/build/libs:/app:ro
+    labels:
+      org.springframework.boot.ignore: true
+    ports:
+      - '127.0.0.1:18080:8080'
+
 volumes:
   pgdata:
diff --git a/hyunsu/settings.gradle.kts b/hyunsu/settings.gradle.kts
index 5244e71..36843ef 100644
--- a/hyunsu/settings.gradle.kts
+++ b/hyunsu/settings.gradle.kts
@@ -1 +1,4 @@
 rootProject.name = "pocket-bank"
+
+// 로컬 실행용 가짜 상대 은행(타행 송금 규격: docs/changes/14-interbank-recovery.md)
+include("fake-bank")
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `FakeBankControllerTest` (새, 스프링 컨텍스트 없이 MockMvc) | 송금 완료·조회 완료, 같은 요청 번호는 처음 결과, 거절 계좌·처리 마감 지난 요청은 REJECTED, 없는 요청 번호는 404 + `NOT_FOUND` |

## 검증

- `./gradlew check` 종료 코드 0, 테스트 546개 통과(은행 앱 542 + 가짜 은행 4)
- jar를 직접 띄워 HTTP로 확인: 송금 `{"status":"COMPLETED"}`, 조회 200 COMPLETED, 없는 번호 404 `{"status":"NOT_FOUND"}`
- `docker compose config --services`: `postgres`, `fake-bank`
- 확인 안 함: `./gradlew bootRun`으로 compose가 `eclipse-temurin:25-jre`를 받아 가짜 은행을 띄우고 은행 앱과 끝까지 도는 것(로컬 `.env`·이미지 받기가 필요해 실행하지 않았다)
- 서브 에이전트 리뷰는 하지 않았다. 운영 코드가 아닌 로컬 도구다

## 바뀐 파일

- 새: `fake-bank/` (빌드, 앱, 컨트롤러, 설정, 테스트)
- `settings.gradle.kts`(하위 프로젝트), `build.gradle.kts`(`bootRun`이 가짜 은행 jar를 먼저 만든다), `compose.yaml`(가짜 은행 서비스)
- 문서: `docs/changes/13-interbank-transfer-3.md`, `ROADMAP.md`

## 남은 작업

- 진행 순서 3번: 채널계·계정계·대외계 MSA 분리와 서비스별 DB 소유권
- 15 반환 보상은 진행 순서상 Kafka 뒤(반환 통지를 이벤트로 받는다)
