# 레슨 17 · 서비스 간 호출 보호 (Resilience4j 서킷 브레이커 · 벌크헤드)

- 상태: 푸시

## 문제 (재현)

16 C에서 서비스를 나눠 계정계는 격리됐지만, 고객은 채널계를 거친다.

- 시스템 테스트(`InterbankFailurePropagationTest`, 16 C에서 `@Disabled`): 상대 은행이 5초씩 늦으면 채널계를 거친 타행 송금 4건이 채널계 요청 스레드 4개를 모두 잡는다 → 채널계를 거친 다른 계좌의 거래 내역 조회가 1초 안에 답하지 못한다. 이번에 켜서 다시 실패 확인
- `DownstreamResilienceTest`(처음 버전: 읽기 상한 300ms, 지연 1초): 계정계가 계속 늦어도 5번째 호출이 다시 314ms를 기다림 / 대외계 송금 두 번째도 대외계로 넘어감 → 실패 확인. 최종 테스트(읽기 상한 1초, 지연 2초)는 아래 돌연변이로 같은 실패를 확인했다

## 대안 검토

| 방법 | 푸는 것 | 못 푸는 것 | 이 프로젝트 |
|---|---|---|---|
| **벌크헤드(세마포어, 서비스마다 동시 호출 상한)** | 한 서비스가 느려도 요청 스레드를 다 가져가지 못한다. 위 재현을 바로 막는다 | 느린 서비스로 가는 요청 자체는 계속 기다린다 | **선택** |
| **서킷 브레이커** | 실패·느린 호출이 쌓이면 잠시 부르지 않고 바로 실패. 회복되면 시험 호출 뒤 자동으로 다시 부른다 | 열리기 전(창이 찰 때까지)의 동시 요청은 막지 못한다 → 벌크헤드와 함께 쓴다 | **선택** |
| 가상 스레드(`spring.threads.virtual.enabled`) | 요청 스레드 수 고갈 자체가 없어진다 | 느린 서비스로 가는 동시 호출·커넥션이 계속 쌓이고, 빨리 실패하지 않는다 | 벌크헤드는 여전히 필요하다. 처리량 레슨에서 따로 본다 |
| Spring Framework 7 `@ConcurrencyLimit` | 의존성 없이 동시 실행 상한 | 서킷 브레이커가 없다 | Resilience4j 하나로 둘 다 |
| 재시도(Retry) | 일시 오류를 고객 모르게 넘긴다 | 결과 모름인 POST를 다시 보내면 응답 시간·부하가 늘고 장애 중엔 부하를 키운다 | 넣지 않는다. 고객 앱이 같은 멱등키로 다시 보낸다 |
| 읽기 상한만 줄이기 | 기다리는 시간이 준다 | 동시 요청이 몰리면 여전히 스레드가 다 찬다. 대외계는 정상에도 수 초라 많이 줄일 수 없다 | 따로는 부족하다 |

라이브러리: `resilience4j-spring-boot4` 2.4.0(2026-03, Boot 4 전용 모듈). 애노테이션(`@CircuitBreaker`) 대신 레지스트리에서 꺼내 코드로 감쌌다. AOP 의존성이 없고, 어느 호출이 보호되는지 `DownstreamClient` 한 곳에서 보인다.

## 운영 코드·설정 (git diff 그대로, 테스트 코드 제외)

### `channel-service/build.gradle.kts`

```diff
diff --git a/hyunsu/channel-service/build.gradle.kts b/hyunsu/channel-service/build.gradle.kts
index 4768958..a43a2e8 100644
--- a/hyunsu/channel-service/build.gradle.kts
+++ b/hyunsu/channel-service/build.gradle.kts
@@ -6,7 +6,13 @@ plugins {
     id("pocketbank.spring-service")
 }
 
+val resilience4jVersion = "2.4.0"
+
 dependencies {
+    // 내부 서비스 호출의 서킷 브레이커·동시 호출 상한. 설정은 application.yml 의 resilience4j
+    implementation("io.github.resilience4j:resilience4j-spring-boot4:$resilience4jVersion")
+    implementation("io.github.resilience4j:resilience4j-circuitbreaker:$resilience4jVersion")
+    implementation("io.github.resilience4j:resilience4j-bulkhead:$resilience4jVersion")
     testImplementation("org.wiremock:wiremock-standalone:3.13.1")
 }
 
```

**왜:** Resilience4j 2.4.0(Boot 4 전용 모듈 `resilience4j-spring-boot4`, 2026-03). 서킷 브레이커·벌크헤드 모듈은 스타터가 끌어오지만 코드에서 직접 쓰는 API라 적어 둔다. 애노테이션 대신 레지스트리에서 꺼내 코드로 감싸 AOP 의존성이 없다.

### `channel-service/src/main/resources/application.yml`

```diff
diff --git a/hyunsu/channel-service/src/main/resources/application.yml b/hyunsu/channel-service/src/main/resources/application.yml
index e7edb43..2d31e19 100644
--- a/hyunsu/channel-service/src/main/resources/application.yml
+++ b/hyunsu/channel-service/src/main/resources/application.yml
@@ -34,3 +34,37 @@ pocketbank:
     connect-timeout: 1s
     # 대외계가 계정계 보류(5초) + 상대 은행(1초 + 3초) + 계정계 확정(5초)을 순서대로 기다릴 수 있다
     read-timeout: 20s
+
+# 내부 서비스 호출 보호(DownstreamClient)
+resilience4j:
+  circuitbreaker:
+    configs:
+      default:
+        sliding-window-type: COUNT_BASED
+        sliding-window-size: 20
+        minimum-number-of-calls: 10
+        failure-rate-threshold: 50
+        slow-call-rate-threshold: 50
+        wait-duration-in-open-state: 10s
+        permitted-number-of-calls-in-half-open-state: 3
+        # 결과 모름(응답 없음·5xx)만 실패로 센다. 그 밖의 예외(업무 거절 등)는 서비스가 답했으니 성공으로 센다
+        record-exceptions: org.springframework.web.client.RestClientException
+        # 상한에 걸려 보내지 않은 호출은 세지 않는다. 성공으로 세면 몰린 시간에 실패율이 묽어진다
+        ignore-exceptions: io.github.resilience4j.bulkhead.BulkheadFullException
+    instances:
+      account-service:
+        # 정상이어도 커넥션 풀 대기(3초)와 락 대기(3초)가 겹칠 수 있다. 그보다 길면 느린 호출이다
+        slow-call-duration-threshold: 8s
+      interbank-service:
+        # 정상 최악(보류 5초 + 상대 은행 4초 + 확정 5초 + 대외계 커넥션 풀 대기 3초)보다 길면 느린 호출이다
+        slow-call-duration-threshold: 18s
+  bulkhead:
+    instances:
+      # 요청 스레드 200개(Tomcat 기본) 가운데 한 서비스가 쓸 수 있는 수. 차면 기다리지 않고 거절한다
+      # 합이 요청 스레드보다 작아야 한다. 어긋나면 앱이 뜨지 않는다(DownstreamClients)
+      account-service:
+        max-concurrent-calls: 100
+        max-wait-duration: 0
+      interbank-service:
+        max-concurrent-calls: 40
+        max-wait-duration: 0
```

**왜:** - 서킷: 최근 20번 중 절반이 실패하거나 느리면 10초 열고, 그 뒤 3번 시험. 결과 모름(`RestClientException`)만 실패로 센다. 업무 거절을 실패로 세면 잔액 부족이 몰리는 날 서킷이 열려 정상 고객까지 막히고, 무시(ignore)로 두면 반쯤 열린 서킷의 시험 호출이 업무 거절일 때 시험이 끝나지 않아 성공으로 센다. 상한에 걸린 호출은 보내지 않았으니 세지 않는다(성공으로 세면 실패율이 묽어진다)
- 느린 호출 기준: 정상 최악 경로의 합보다 길게(계정계 8초, 대외계 18초). 측정값은 아니다
- 벌크헤드: 계정계 100, 대외계 40. 합이 요청 스레드(200)보다 작아야 한다. 처음 150+50은 계정계가 느릴 때(대외계도 함께 느림) 스레드가 다 차 거절할 스레드도 없었다(비판 리뷰). `max-wait-duration: 0`은 기본값이지만 의도를 드러낸다

### `channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java`

```diff
diff --git a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java
index b255ac9..60ae7f5 100644
--- a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java
+++ b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClient.java
@@ -3,23 +3,37 @@ package com.pocketbank.channel.client;
 import com.pocketbank.shared.ApiResponse;
 import com.pocketbank.shared.IdempotencyKeyHeader;
 import com.pocketbank.shared.ServiceClients;
+import io.github.resilience4j.bulkhead.Bulkhead;
+import io.github.resilience4j.circuitbreaker.CircuitBreaker;
+import java.io.IOException;
 import java.net.URI;
 import java.util.function.Function;
+import java.util.function.Supplier;
 import org.springframework.core.ParameterizedTypeReference;
+import org.springframework.web.client.HttpClientErrorException;
+import org.springframework.web.client.HttpServerErrorException;
+import org.springframework.web.client.ResourceAccessException;
 import org.springframework.web.client.RestClient;
+import org.springframework.web.client.RestClientException;
 import org.springframework.web.util.UriBuilder;
 
 // 내부 서비스 하나를 부르는 창구. 받은 ApiResponse 의 data 만 꺼낸다(업무 오류·결과 모름의 구분은 ServiceClients)
+// 서킷 브레이커(실패·느린 호출이 쌓이면 잠시 부르지 않는다)와 동시 호출 상한(한 서비스가 요청 스레드를 다 쥐지 않게)을 거친다
 public class DownstreamClient {
 
     private final RestClient restClient;
+    private final CircuitBreaker circuitBreaker;
+    private final Bulkhead bulkhead;
 
-    DownstreamClient(DownstreamProperties.Endpoint endpoint) {
+    DownstreamClient(DownstreamProperties.Endpoint endpoint, CircuitBreaker circuitBreaker, Bulkhead bulkhead) {
         this.restClient = ServiceClients.create(endpoint.baseUrl(), endpoint.connectTimeout(), endpoint.readTimeout());
+        this.circuitBreaker = circuitBreaker;
+        this.bulkhead = bulkhead;
     }
 
     public <T> T get(Function<UriBuilder, URI> uri, ParameterizedTypeReference<ApiResponse<T>> type) {
-        return ServiceClients.data(restClient.get().uri(uri).retrieve().body(type));
+        return call(
+                () -> ServiceClients.data(restClient.get().uri(uri).retrieve().body(type)));
     }
 
     // idempotencyKey 가 null 이면 헤더를 싣지 않는다(상태 변경처럼 다시 보내도 결과가 같은 요청)
@@ -28,13 +42,37 @@ public class DownstreamClient {
             String idempotencyKey,
             Object body,
             ParameterizedTypeReference<ApiResponse<T>> type) {
-        RestClient.RequestBodySpec request = restClient.post().uri(uri);
-        if (idempotencyKey != null) {
-            request.header(IdempotencyKeyHeader.NAME, idempotencyKey);
-        }
-        if (body != null) {
-            request.body(body);
+        return call(() -> {
+            RestClient.RequestBodySpec request = restClient.post().uri(uri);
+            if (idempotencyKey != null) {
+                request.header(IdempotencyKeyHeader.NAME, idempotencyKey);
+            }
+            if (body != null) {
+                request.body(body);
+            }
+            return ServiceClients.data(request.retrieve().body(type));
+        });
+    }
+
+    // 서킷이 열렸거나 상한이 차면 요청을 보내지 않고 거절한다(DownstreamRejectionHandler)
+    private <T> T call(Supplier<T> request) {
+        return circuitBreaker.executeSupplier(() -> bulkhead.executeSupplier(() -> withoutRequestDetails(request)));
+    }
+
+    // 함정: RestClient 예외 메시지에는 요청 주소(경로의 계좌번호)와 응답 일부가 들어 있다. 서킷 라이브러리는 DEBUG 로 예외를 찍는다
+    // 결과 모름의 종류(5xx·규격 밖 4xx·I/O)는 그대로 두고 메시지만 지운다
+    private static <T> T withoutRequestDetails(Supplier<T> request) {
+        try {
+            return request.get();
+        } catch (HttpServerErrorException e) {
+            throw new HttpServerErrorException(e.getStatusCode());
+        } catch (HttpClientErrorException e) {
+            throw new HttpClientErrorException(e.getStatusCode());
+        } catch (ResourceAccessException e) {
+            throw new ResourceAccessException(
+                    "I/O error calling downstream service", e.getCause() instanceof IOException io ? io : null);
+        } catch (RestClientException e) {
+            throw new RestClientException("downstream response not usable");
         }
-        return ServiceClients.data(request.retrieve().body(type));
     }
 }
```

**왜:** - 모든 호출을 서킷(바깥)·상한(안쪽)으로 감싼다. 요청을 만들고 보내는 코드가 모두 람다 안이라 허가 전에는 아무것도 보내지 않는다 → 거절은 "보내지 않음"이 확실하다
- `withoutRequestDetails`: RestClient 예외 메시지에 요청 주소(경로의 계좌번호)가 있어, Resilience4j DEBUG 로그(`CircuitBreakerStateMachine`)에 계좌번호가 남았다(테스트로 재현). 5xx·규격 밖 4xx·I/O 종류는 지킨다(공통 처리기의 Sentry 판단과 서킷 집계가 종류를 본다)

### `channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClients.java`

```diff
diff --git a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClients.java b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClients.java
index dc78b03..2f8e0bc 100644
--- a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClients.java
+++ b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamClients.java
@@ -1,21 +1,89 @@
 package com.pocketbank.channel.client;
 
+import com.pocketbank.shared.ErrorReporter;
+import io.github.resilience4j.bulkhead.Bulkhead;
+import io.github.resilience4j.bulkhead.BulkheadRegistry;
+import io.github.resilience4j.circuitbreaker.CircuitBreaker;
+import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
+import io.sentry.SentryLevel;
+import java.util.Arrays;
+import java.util.Map;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.beans.factory.SmartInitializingSingleton;
+import org.springframework.beans.factory.annotation.Value;
 import org.springframework.boot.context.properties.EnableConfigurationProperties;
 import org.springframework.context.annotation.Bean;
 import org.springframework.context.annotation.Configuration;
 
-// 계정계·대외계를 따로 둔다. 서로 다른 시간 상한을 쓰고, 한쪽 장애가 다른 쪽 호출 설정에 섞이지 않는다
+// 계정계·대외계를 따로 둔다. 시간 상한·서킷·동시 호출 상한이 서비스마다 따로라 한쪽 장애가 다른 쪽 호출을 막지 않는다
+// 서킷·상한 값은 application.yml 의 resilience4j.*.instances.<이름>
 @Configuration(proxyBeanMethods = false)
 @EnableConfigurationProperties(DownstreamProperties.class)
 class DownstreamClients {
 
+    static final String ACCOUNT_SERVICE = "account-service";
+    static final String INTERBANK_SERVICE = "interbank-service";
+
+    private static final Logger log = LoggerFactory.getLogger(DownstreamClients.class);
+
     @Bean
-    AccountServiceClient accountServiceClient(DownstreamProperties properties) {
-        return new AccountServiceClient(properties.accountService());
+    AccountServiceClient accountServiceClient(
+            DownstreamProperties properties,
+            CircuitBreakerRegistry circuitBreakers,
+            BulkheadRegistry bulkheads,
+            ErrorReporter errorReporter) {
+        return new AccountServiceClient(
+                properties.accountService(),
+                watched(circuitBreakers.circuitBreaker(ACCOUNT_SERVICE), errorReporter),
+                bulkheads.bulkhead(ACCOUNT_SERVICE));
     }
 
     @Bean
-    InterbankServiceClient interbankServiceClient(DownstreamProperties properties) {
-        return new InterbankServiceClient(properties.interbankService());
+    InterbankServiceClient interbankServiceClient(
+            DownstreamProperties properties,
+            CircuitBreakerRegistry circuitBreakers,
+            BulkheadRegistry bulkheads,
+            ErrorReporter errorReporter) {
+        return new InterbankServiceClient(
+                properties.interbankService(),
+                watched(circuitBreakers.circuitBreaker(INTERBANK_SERVICE), errorReporter),
+                bulkheads.bulkhead(INTERBANK_SERVICE));
+    }
+
+    // 서킷이 열리면 그 서비스로 가는 고객 요청이 모두 503 이다. 정상에서 열릴 때 한 번 알리고, 상태가 바뀔 때마다 로그를 남긴다
+    // 함정: 시험 호출이 실패해 다시 열리는 것(HALF_OPEN → OPEN)까지 알리면 장애 내내 대기 시간마다 알림이 간다
+    private static CircuitBreaker watched(CircuitBreaker circuitBreaker, ErrorReporter errorReporter) {
+        circuitBreaker.getEventPublisher().onStateTransition(event -> {
+            String service = event.getCircuitBreakerName();
+            log.warn("downstream circuit {} service={}", event.getStateTransition(), service);
+            if (event.getStateTransition() == CircuitBreaker.StateTransition.CLOSED_TO_OPEN) {
+                errorReporter.reportAlert(
+                        "downstream circuit opened",
+                        SentryLevel.ERROR,
+                        "downstream-circuit-open:" + service,
+                        Map.of("service", service));
+            }
+        });
+        return circuitBreaker;
+    }
+
+    // 함정: 상한 합이 요청 스레드 수 이상이면 두 서비스가 함께 느릴 때(계정계가 느리면 대외계도 느리다) 요청 스레드가 다 찬다
+    // 그러면 거절할 스레드도 없어 모든 API 가 기다린다. 설정이 어긋나면 앱을 띄우지 않는다
+    @Bean
+    SmartInitializingSingleton requireRequestThreadHeadroom(
+            BulkheadRegistry bulkheads, @Value("${server.tomcat.threads.max:200}") int requestThreads) {
+        return () -> requireHeadroom(
+                requestThreads, bulkheads.bulkhead(ACCOUNT_SERVICE), bulkheads.bulkhead(INTERBANK_SERVICE));
+    }
+
+    static void requireHeadroom(int requestThreads, Bulkhead... bulkheads) {
+        int limits = Arrays.stream(bulkheads)
+                .mapToInt(b -> b.getBulkheadConfig().getMaxConcurrentCalls())
+                .sum();
+        if (limits >= requestThreads) {
+            throw new IllegalStateException("downstream bulkhead limits (" + limits
+                    + ") must be less than request threads (" + requestThreads + ")");
+        }
     }
 }
```

**왜:** - 서비스마다 서킷·상한을 레지스트리에서 꺼내 넘긴다
- 서킷이 정상에서 열릴 때(`CLOSED_TO_OPEN`)만 Sentry 알림, fingerprint에 서비스 이름. 다시 열릴 때마다 알리면 장애 내내 대기 시간마다 알림, 이름이 없으면 두 서비스가 한 이슈로 묶인다(비판 리뷰)
- `requireRequestThreadHeadroom`: 상한 합이 요청 스레드 수 이상이면 앱을 띄우지 않는다. 값이 주석으로만 묶여 있으면 Tomcat 스레드를 줄일 때 조용히 깨진다

### `channel-service/src/main/java/com/pocketbank/channel/client/AccountServiceClient.java`

```diff
diff --git a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/AccountServiceClient.java b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/AccountServiceClient.java
index 228b940..9af8277 100644
--- a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/AccountServiceClient.java
+++ b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/AccountServiceClient.java
@@ -1,9 +1,12 @@
 package com.pocketbank.channel.client;
 
+import io.github.resilience4j.bulkhead.Bulkhead;
+import io.github.resilience4j.circuitbreaker.CircuitBreaker;
+
 // 계정계 내부 API(/internal/accounts)
 public class AccountServiceClient extends DownstreamClient {
 
-    AccountServiceClient(DownstreamProperties.Endpoint endpoint) {
-        super(endpoint);
+    AccountServiceClient(DownstreamProperties.Endpoint endpoint, CircuitBreaker circuitBreaker, Bulkhead bulkhead) {
+        super(endpoint, circuitBreaker, bulkhead);
     }
 }
```

**왜:** 생성자에 서킷·상한을 받는다.

### `channel-service/src/main/java/com/pocketbank/channel/client/InterbankServiceClient.java`

```diff
diff --git a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/InterbankServiceClient.java b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/InterbankServiceClient.java
index 498a340..1eb9ca7 100644
--- a/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/InterbankServiceClient.java
+++ b/hyunsu/channel-service/src/main/java/com/pocketbank/channel/client/InterbankServiceClient.java
@@ -1,9 +1,12 @@
 package com.pocketbank.channel.client;
 
+import io.github.resilience4j.bulkhead.Bulkhead;
+import io.github.resilience4j.circuitbreaker.CircuitBreaker;
+
 // 대외계 내부 API(/internal/accounts/{no}/interbank-transfers)
 public class InterbankServiceClient extends DownstreamClient {
 
-    InterbankServiceClient(DownstreamProperties.Endpoint endpoint) {
-        super(endpoint);
+    InterbankServiceClient(DownstreamProperties.Endpoint endpoint, CircuitBreaker circuitBreaker, Bulkhead bulkhead) {
+        super(endpoint, circuitBreaker, bulkhead);
     }
 }
```

**왜:** 생성자에 서킷·상한을 받는다.

### `channel-service/src/main/java/com/pocketbank/channel/client/DownstreamRejectionHandler.java` (새)

```diff
diff --git a/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamRejectionHandler.java b/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamRejectionHandler.java
new file mode 100644
index 0000000..a0ec417
--- /dev/null
+++ b/channel-service/src/main/java/com/pocketbank/channel/client/DownstreamRejectionHandler.java
@@ -0,0 +1,57 @@
+package com.pocketbank.channel.client;
+
+import com.pocketbank.shared.ApiResponse;
+import com.pocketbank.shared.ErrorCode;
+import io.github.resilience4j.bulkhead.BulkheadFullException;
+import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
+import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
+import java.time.Duration;
+import org.slf4j.Logger;
+import org.slf4j.LoggerFactory;
+import org.springframework.core.Ordered;
+import org.springframework.core.annotation.Order;
+import org.springframework.http.HttpHeaders;
+import org.springframework.http.MediaType;
+import org.springframework.http.ResponseEntity;
+import org.springframework.web.bind.annotation.ExceptionHandler;
+import org.springframework.web.bind.annotation.RestControllerAdvice;
+
+// 서킷이 열렸거나 동시 호출 상한이 차서 내부 서비스에 보내지 않은 요청(SERVICE_BUSY)
+// Retry-After(초): 서킷은 열린 상태 대기 시간 전체(남은 시간이 아니라 상한), 상한은 1초
+// 예상한 보호 동작이라 건마다 알리지 않는다(서킷이 열릴 때 한 번 알린다: DownstreamClients). 몰리면 초당 수백 건이라 DEBUG 다
+@RestControllerAdvice
+@Order(Ordered.HIGHEST_PRECEDENCE)
+class DownstreamRejectionHandler {
+
+    private static final Logger log = LoggerFactory.getLogger(DownstreamRejectionHandler.class);
+
+    private final CircuitBreakerRegistry circuitBreakers;
+
+    DownstreamRejectionHandler(CircuitBreakerRegistry circuitBreakers) {
+        this.circuitBreakers = circuitBreakers;
+    }
+
+    @ExceptionHandler(CallNotPermittedException.class)
+    ResponseEntity<ApiResponse<Void>> handleCircuitOpen(CallNotPermittedException e) {
+        long waitMillis = circuitBreakers
+                .circuitBreaker(e.getCausingCircuitBreakerName())
+                .getCircuitBreakerConfig()
+                .getWaitIntervalFunctionInOpenState()
+                .apply(1);
+        return notSent(e, Duration.ofMillis(waitMillis));
+    }
+
+    @ExceptionHandler(BulkheadFullException.class)
+    ResponseEntity<ApiResponse<Void>> handleBulkheadFull(BulkheadFullException e) {
+        return notSent(e, Duration.ofSeconds(1));
+    }
+
+    private static ResponseEntity<ApiResponse<Void>> notSent(RuntimeException e, Duration retryAfter) {
+        log.debug("downstream call not sent: {}", e.getMessage());
+        long seconds = Math.max(1, (retryAfter.toMillis() + 999) / 1000);
+        return ResponseEntity.status(ErrorCode.SERVICE_BUSY.status())
+                .contentType(MediaType.APPLICATION_JSON)
+                .header(HttpHeaders.RETRY_AFTER, String.valueOf(seconds))
+                .body(ApiResponse.failure(ErrorCode.SERVICE_BUSY));
+    }
+}
```

**왜:** - 서킷 열림·상한 초과는 보내지 않은 요청이라 503 `SERVICE_BUSY` + `Retry-After`. 없으면 공통 처리기의 `Exception` 처리로 가서 500 + Sentry(거절마다)
- 처음에는 `BusinessException(SERVICE_BUSY)`로 바꿔 던졌다 → `BusinessException`은 4xx만 받도록 막혀 있어 500. 채널계에만 있는 예외라 채널계 처리기에 둔다. `@Order`가 없으면 공통 처리기가 먼저 잡는다
- 몰리면 초당 수백 건이라 로그는 DEBUG
- Retry-After는 서킷 대기 시간 전체(남은 시간 아님), 상한은 1초

### `common-web/src/main/java/com/pocketbank/shared/ErrorCode.java`

```diff
diff --git a/hyunsu/common-web/src/main/java/com/pocketbank/shared/ErrorCode.java b/hyunsu/common-web/src/main/java/com/pocketbank/shared/ErrorCode.java
index 8ed1224..9b23356 100644
--- a/hyunsu/common-web/src/main/java/com/pocketbank/shared/ErrorCode.java
+++ b/hyunsu/common-web/src/main/java/com/pocketbank/shared/ErrorCode.java
@@ -42,8 +42,12 @@ public enum ErrorCode {
     IDEMPOTENCY_KEY_REUSED(HttpStatus.UNPROCESSABLE_CONTENT, "같은 멱등키로 다른 요청을 보낼 수 없습니다"),
     // 요청 하나가 트랜잭션 하나라 롤백이 보장돼 다시 보내도 된다. 여러 트랜잭션으로 나뉘는 흐름에는 쓰지 않는다
     CONCURRENT_TRANSACTION(HttpStatus.CONFLICT, "처리 중인 다른 거래가 있습니다. 잠시 후 다시 시도해 주세요"),
-    // DB 시간 상한(문장·트랜잭션)을 넘겼거나(통째로 롤백) 다른 우리 서비스가 답하지 않았다(멱등키로 다시 보내면 첫 결과를 받는다)
-    SERVICE_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "지금은 처리할 수 없습니다. 잠시 후 다시 시도해 주세요"),
+    // 이번 요청은 처리되지 않았다: 한 트랜잭션짜리 요청이 DB 시간 상한을 넘겨 통째로 롤백됐거나, 서킷·동시 호출 상한에 걸려 보내지 않았다
+    // 함정: 앞서 같은 키로 보낸 요청의 결과까지 말하지 않는다(그 요청은 결과 모름이었을 수 있다). 다시 보낼 때도 같은 멱등키를 쓴다
+    SERVICE_BUSY(HttpStatus.SERVICE_UNAVAILABLE, "지금은 처리할 수 없습니다. 잠시 후 같은 요청으로 다시 시도해 주세요"),
+    // 다른 우리 서비스가 답하지 않았다. 처리됐을 수 있다
+    // 함정: 실패로 안내하면 고객이 새 멱등키로 다시 보내 두 번 처리된다. 같은 키로 다시 보내면 첫 결과를 받는다
+    OUTCOME_UNKNOWN(HttpStatus.SERVICE_UNAVAILABLE, "처리 결과를 확인하지 못했습니다. 같은 요청으로 다시 보내 주세요"),
     // 내부 API 전용(대외계 ↔ 계정계). 대외계 복구 작업이 "보류 없음"을 확인하며 무효로 표시한 보류 번호로 늦게 묶으려 했다
     HOLD_VOIDED(HttpStatus.CONFLICT, "취소된 보류 번호입니다"),
     INTERNAL_ERROR(HttpStatus.INTERNAL_SERVER_ERROR, "일시적인 오류가 발생했습니다");
```

**왜:** 사용자 결정: 503 두 가지를 나눈다. `SERVICE_BUSY`는 이번 요청이 처리되지 않은 게 확실(DB 롤백·보내지 않음), 새 `OUTCOME_UNKNOWN`은 처리됐을 수 있다. 같은 응답이면 고객 앱이 둘 다 실패로 읽고 새 멱등키로 다시 보내 두 번 송금될 수 있다. `SERVICE_BUSY`의 "처리 안 됨"은 이번 시도에만 맞아(앞서 같은 키로 보낸 요청은 결과 모름이었을 수 있다) 문구에 "같은 요청으로"를 넣었다(비판 리뷰). 선택지 설명은 "보내지 않음에 새 코드"였지만 기존 `SERVICE_BUSY`가 이미 처리 안 됨 뜻이라 결과 모름 쪽에 새 코드를 만들었다

### `common-web/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java`

```diff
diff --git a/hyunsu/common-web/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java b/hyunsu/common-web/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
index 0bdf953..4cb804f 100644
--- a/hyunsu/common-web/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
+++ b/hyunsu/common-web/src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
@@ -65,7 +65,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         return failure(ErrorCode.SERVICE_BUSY);
     }
 
-    // 다른 우리 서비스가 답하지 않았다(타임아웃·끊김·5xx). 처리됐는지 모르지만 돈이 움직이는 요청은 멱등키가 있어 다시 보내도 된다
+    // 다른 우리 서비스가 답하지 않았다(타임아웃·끊김·5xx). 처리됐는지 모른다
     // 받는 쪽 5xx 는 그 서비스가 이미 Sentry 로 보냈다. 끊김·시간 초과·읽지 못한 응답은 받는 쪽에 기록이 없어 여기서 보낸다
     // 예외 메시지에는 주소(계좌번호)가 있어 로그에는 클래스 이름만 남긴다. Sentry 쪽은 SentryEventScrubber 가 메시지를 지운다
     @ExceptionHandler(RestClientException.class)
@@ -74,7 +74,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         if (!(e instanceof HttpServerErrorException)) {
             errorReporter.reportHttpUnexpected(e, MDC.get(TraceIdFilter.MDC_KEY));
         }
-        return failure(ErrorCode.SERVICE_BUSY);
+        return failure(ErrorCode.OUTCOME_UNKNOWN);
     }
 
     @ExceptionHandler(Exception.class)
@@ -87,7 +87,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     protected ResponseEntity<Object> handleMethodArgumentNotValid(
             MethodArgumentNotValidException ex, HttpHeaders headers, HttpStatusCode status, WebRequest request) {
         List<ErrorCode> codes = ex.getBindingResult().getAllErrors().stream()
-                .map(GlobalExceptionHandler::codeOf)
+                .map(GlobalExceptionHandler::codeOfError)
                 .toList();
         List<String> violations = ex.getBindingResult().getAllErrors().stream()
                 .map(GlobalExceptionHandler::describe)
@@ -103,7 +103,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
         for (ParameterValidationResult result : ex.getParameterValidationResults()) {
             for (MessageSourceResolvable error : result.getResolvableErrors()) {
                 if (error instanceof ObjectError objectError) {
-                    codes.add(codeOf(objectError));
+                    codes.add(codeOfError(objectError));
                     violations.add(describe(objectError));
                 } else {
                     ConstraintViolation<?> violation = result.unwrap(error, ConstraintViolation.class);
@@ -139,7 +139,7 @@ class GlobalExceptionHandler extends ResponseEntityExceptionHandler {
     }
 
     // 본문 타입 오류는 HttpMessageNotReadableException 으로 따로 온다. @ModelAttribute 를 쓰면 바인딩 오류가 섞여 unwrap 이 실패한다
-    private static ErrorCode codeOf(ObjectError error) {
+    private static ErrorCode codeOfError(ObjectError error) {
         return codeOf(error.unwrap(ConstraintViolation.class));
     }
 
```

**왜:** - 다른 우리 서비스 응답 없음(`RestClientException`)은 `OUTCOME_UNKNOWN`
- `codeOf(ObjectError)` → `codeOfError`: 같은 이름 메서드 두 개를 메서드 참조(`::codeOf`)로 쓰면 IDE 컴파일러가 모호하다고 표시했다(Gradle javac는 통과). 동작은 같다

### `system-test/build.gradle.kts`

```diff
diff --git a/hyunsu/system-test/build.gradle.kts b/hyunsu/system-test/build.gradle.kts
index 313c173..2d65140 100644
--- a/hyunsu/system-test/build.gradle.kts
+++ b/hyunsu/system-test/build.gradle.kts
@@ -22,7 +22,9 @@ dependencies {
 val serviceJars = listOf("account-service", "interbank-service", "channel-service")
 
 tasks.test {
-    serviceJars.forEach { dependsOn(":$it:bootJar") }
+    // 서비스 jar·DB 초기화 스크립트를 입력으로 둔다. 경로만 넘기면 Gradle 이 바뀐 줄 몰라 서비스 코드를 고쳐도 이 테스트를 건너뛴다
+    serviceJars.forEach { inputs.files(project(":$it").tasks.named("bootJar")) }
+    inputs.dir(rootProject.file("docker/postgres/initdb"))
     // 서비스 jar 와 같은 JDK 로 띄운다
     val launcher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
     doFirst {
```

**왜:** 16 C부터 있던 빌드 버그. 서비스 jar 경로만 시스템 속성으로 넘겨 Gradle이 jar 내용 변경을 몰랐다 → 서비스 코드만 바꾸고 `check`를 돌리면 시스템 테스트가 UP-TO-DATE로 건너뛰었다(돌연변이를 넣었는데 1초 만에 BUILD SUCCESSFUL로 발견). jar·초기화 스크립트를 입력으로 둔다. `inputs.files(태스크)`가 작업 의존도 만들어 `dependsOn`을 대신한다

### `ROADMAP.md`

```diff
diff --git a/hyunsu/ROADMAP.md b/hyunsu/ROADMAP.md
index f26fe28..4fabcce 100644
--- a/hyunsu/ROADMAP.md
+++ b/hyunsu/ROADMAP.md
@@ -17,7 +17,7 @@
 2. 지급 보류(12a)와 가짜 외부 은행 HTTP 타행 송금 최소 구현(13~15)
 3. 채널계·계정계·대외계 MSA 분리, 서비스별 DB 소유권 분리(16)
 4. ShedLock으로 예약 작업 중복 실행 막기 ✅ (16d)
-5. Resilience4j와 서비스 간 장애 대응(17)
+5. Resilience4j와 서비스 간 장애 대응(17) ✅
 6. Transactional Outbox와 Kafka 이벤트 처리(20·21)
 7. Redisson 분산락
 8. Spring Batch 외부 은행 정산 파일 대사
@@ -551,11 +551,13 @@ HTTP 타행 송금(13~15)에서 "결과 모름 · 재시도 · 보상"을 먼저
   - ✅ common-web 자동 설정(DB 있는 서비스만), 서비스별 `shedlock` 테이블(V29·대외계 V2), 작업 4개에 잠금. 앱 시작 때 전환은 잠금 밖·마감만 잠그고 바로 풀기, 복구 한 회차 4분 상한. `16d-scheduler-lock.md`
   - 미뤄 둔 것: 작업이 안 돈 날 알림(Sentry Crons), 복구 병렬 처리(`SKIP LOCKED`)
 
-### 17. 서비스 간 호출 — 타임아웃 · 서킷 브레이커 ⬜
+### 17. 서비스 간 호출 — 타임아웃 · 서킷 브레이커 ✅
 - 개념: `RestClient` 타임아웃, 서킷 브레이커(Resilience4j), 결과 모름 처리를 서비스 경계에서도
 - 재현: 계정계가 느려지면 채널계 요청이 줄줄이 쌓여 채널계도 죽는다
   - 16 C에서 이미 재현됨: 상대 은행이 느리면 채널계가 대외계를 기다리며 요청 스레드를 모두 쥐어, 채널계를 거친 계좌 조회가 막힌다(`system-test` `InterbankFailurePropagationTest`의 꺼 둔 테스트를 켜면 실패)
 - 통과 기준: 계정계가 느리면 채널계는 빠르게 실패 응답하고, 회복되면 자동으로 다시 호출한다
+  - ✅ 채널계 → 계정계·대외계에 서비스별 서킷 브레이커·벌크헤드(Resilience4j 2.4.0, 상한 100·40 < 요청 스레드 200, 앱 시작 때 확인). 거절은 보내지 않은 것이라 `SERVICE_BUSY` + Retry-After, 내부 서비스 응답 없음은 새 코드 `OUTCOME_UNKNOWN`(사용자 결정: 두 503 구분). 꺼 둔 시스템 테스트를 켬. 시스템 테스트가 서비스 jar 변경에 다시 돌게. `17-resilience.md`
+  - 미뤄 둔 것: 대외계 → 상대 은행·계정계 서킷, 조회·쓰기 서킷 분리, 지표, 대외계 내부 응답의 DB 시간 초과 코드, Retry-After를 남은 시간으로
 
 ### 18. 서비스 간 인증 ⬜
 - 개념: 내부 API 보호 (토큰·서명), 외부에서 내부 서비스 직접 호출 차단
```

**왜:** 진행 순서 5번과 레슨 17을 완료로, 한 일과 미뤄 둔 것.

## 테스트 변경

| 모듈 | 파일 | 변경 |
|---|---|---|
| channel | `DownstreamResilienceTest` (새) | 계정계가 계속 늦으면(읽기 상한 1초, 지연 2초) 4번은 `OUTCOME_UNKNOWN`, 서킷이 열려 5번째 GET은 500ms 안에 `SERVICE_BUSY`·`Retry-After: 2`, 입금 POST도 보내지 않음(계정계에 간 GET 4건·POST 0건). 2.1초 뒤 시험 호출도 늦으면 다시 열리되 알림은 처음 한 번(fingerprint에 서비스 이름), 회복되면 200. Resilience4j DEBUG 로그에 계좌번호 없음 / 받는 쪽 5xx는 Sentry로 다시 보내지 않고 응답 없음은 보낸다 / 업무 거절(422) 5번은 서킷을 열지 않는다 / 대외계 동시 호출 1건이 차 있으면 다음 송금은 500ms 안에 `SERVICE_BUSY`·`Retry-After: 1`, 대외계에는 1건만, 서킷 창에도 1건만. 기준은 테스트에서만 작게(창 4건, 열림 2초, 상한 1). 테스트마다 서킷을 비운다 |
| channel | `AccountControllerTest` | 계정계가 늦거나 5xx면 `OUTCOME_UNKNOWN` |
| common-web | `GlobalExceptionHandlerTest` | 다른 서비스 무응답 → `OUTCOME_UNKNOWN` |
| channel | `DownstreamClientsTest` (새) | 상한 합이 요청 스레드보다 작으면 통과, 같거나 크면(150+50 vs 200, 140 vs 100) 거부 |
| system-test | `InterbankFailurePropagationTest` | `@Disabled` 해제: 채널계를 거친 조회가 1초 안에 답하고, 송금 4건 중 상한(1)을 넘은 3건은 `SERVICE_BUSY`. 계정계 격리 테스트는 송금을 대외계에 직접 보내 대외계 스레드 4개를 실제로 다 잡는다(채널계 상한이 생겨 채널계를 거치면 대외계 스레드가 다 차지 않는다). 직접 보낸 송금 4건이 모두 200(상대 은행까지 감)인지도 본다 |
| system-test | `RunningServices` | 채널계를 상한 계정계 2·대외계 1로 띄운다(요청 스레드 4개, 운영 200개 중 100·40과 비슷한 비율). 실행 인자, 대외계 주소 |

## 검증

- `./gradlew cleanTest check` 종료 코드 0. 테스트 644개(common-web 50, account 455, interbank 70, channel 61, system-test 4, fake-bank 4). 꺼 둔 테스트 없음. 마지막 코드 변경 뒤에 돌린 결과
- 재현 → 통과: 시스템 테스트 `채널계 조회가 1초 안에 답하지 못했다` → 통과 / 서킷·상한·알림 fingerprint·DEBUG 로그 계좌번호가 각각 실패 → 통과
- 돌연변이(모두 잡힘, 되돌림)
  - 상한 제거 → 채널계 상한 테스트 실패, 시스템 테스트 실패(빌드 입력을 고친 뒤 확인)
  - 서킷 제거 → 서킷 테스트 실패
  - `record-exceptions` 제거(모든 예외를 실패로) → 업무 거절 테스트 실패
  - 다시 열릴 때도 알림 → 서킷 테스트 실패(알림 2번)
  - 주소 지우기 제거 → 서킷 테스트 실패(로그에 계좌번호)
  - POST를 보호에서 뺌 → 서킷 테스트 실패(입금이 계정계로 감)
  - `ignore-exceptions` 제거 → 상한 테스트 실패(서킷 창에 2건)
  - 주소 지우기에서 5xx 분기만 제거 → 5xx Sentry 중복 테스트 실패
  - 서킷 거절의 Retry-After를 상수 1로 → 서킷 테스트 실패(기대 2)
  - 두 503 코드는 테스트마다 코드를 따로 단언한다(응답 없음 = `OUTCOME_UNKNOWN`, 거절 = `SERVICE_BUSY`)
- 테스트를 고치며 찾은 것: 서킷은 컨텍스트에 하나라 앞 테스트(업무 거절 5건 = 성공 5건)가 창에 남아 다음 테스트에서 실패 2건 만에 열렸다 → 테스트마다 서킷을 비운다. 처음에 "WireMock이 지연 응답을 마친 뒤 요청을 기록한다"로 잘못 진단해 기다림을 넣었다가, 비판 리뷰의 지적으로 로그를 다시 보고 원인을 바로잡았다
- 서브 에이전트 리뷰 1(일반)
  - MUST FIX: 없음
  - 반영: 업무 거절을 무시에서 성공으로 / 시간 단언 여유 / 시스템 테스트 503 건수 / `base-config: default`·버전 주석 등 지움
- 비판 리뷰 2개(반례만 찾기)
  - 반영
    - 상한 합 150+50 = Tomcat 200: 계정계가 느리면 대외계도 느려 둘이 함께 차고, 거절할 스레드도 없어 16 A 장애가 다시 생긴다 → 100+40, 앱 시작 때 합 확인
    - Resilience4j DEBUG 로그에 계좌번호(예외 메시지의 URL) → 예외 메시지 지움
    - 열림 알림 fingerprint가 서비스 공통 + HALF_OPEN→OPEN마다 알림 → 서비스별 fingerprint, 정상에서 열릴 때만
    - 거절마다 WARN → DEBUG
    - 느린 호출 기준이 정상 최악보다 짧음(대외계 15초 < 14초 + 커넥션 풀 대기 3초) → 계정계 8초, 대외계 18초
    - POST가 서킷을 거치는지 증명하는 테스트 없음 → 입금 POST 안 보냄 확인
    - `ignore-exceptions` 테스트 없음 → 서킷 창 건수 확인
    - 계정계 격리 시스템 테스트가 상한 때문에 대외계 스레드를 다 잡지 못해 이름과 다른 상황 → 대외계에 직접 보냄
    - "같은 비율" 설명 틀림(운영 25%, 테스트 50%) → 비율을 맞추고 설명 고침
    - 보고서 재현 수치가 최종 테스트와 다름 → 처음 버전 값임을 밝히고 최종 테스트는 돌연변이로 확인
    - 테스트·yml에서 코드를 말로 다시 적은 주석, 같은 설명의 반복 → 지움
  - 반영하지 않음(근거)
    - 직접 쓰는 API 의존성 두 줄, `max-wait-duration: 0`: 의도를 드러내려고 둔다
  - DEFER(시나리오는 여기에 남긴다)
    - 인스턴스 이름이 문자열로 여러 곳: yml 이름에 오타가 나면 레지스트리가 기본 설정(상한 25)으로 조용히 만든다
    - 서비스당 서킷 하나: 엔드포인트 하나만 고장 나도(새 enum을 채널계가 못 읽음, 배포 순서로 경로 없음) 그 서비스의 모든 호출이 10초 동안 503. 인증 없는 내부 5xx를 반복해 열 수 있다면 DoS 수단(그런 입력이 있는지는 확인 안 함). 조회·쓰기로 서킷을 나누는 것을 다음에 검토
    - 대외계 송금과 상태 조회가 서킷·상한을 같이 씀: 느린 송금 40건이 차면 상태 조회도 503 / 빠른 조회 폴링이 느린 호출 비율을 묽힘 / 반쯤 열림의 시험 3건이 느린 송금이면 최대 20초 동안 조회도 막힘(`max-wait-duration-in-half-open-state` 미설정)
    - 회복(CLOSED)은 로그로만 남아 Sentry 이슈가 자동으로 닫히지 않는다
  - 사용자 결정: "보내지 않음(확실)"과 "결과 모름"이 같은 503 `SERVICE_BUSY` 응답이라 고객 앱이 구분하지 못한다 → 두 코드로 나눈다(위)
- 비판 리뷰 2개(코드 분리 뒤 다시)
  - 반영: `SERVICE_BUSY`의 "처리 안 됨"은 이번 시도에만 맞다 → 문구·주석에 같은 요청(같은 키)으로 / 결과 모름 문구가 조회 API에 맞지 않음 → 일반 문구로 / 서킷 Retry-After 계산을 테스트가 못 가림(대기 1초 = 상한 1초) → 테스트 대기 2초 / 5xx 분기를 지워도 사는 돌연변이 → Sentry 중복 테스트 / 시스템 테스트가 직접 보낸 송금이 받아들여졌는지 안 봄 → 200 확인 / 보고서·ROADMAP 낡음, 마지막 변경 뒤 `check` 안 돌림 → 다시 씀·다시 돌림 / 반복·재서술 주석 지움
  - DEFER
    - 하위 서비스의 `SERVICE_BUSY`(롤백 확실)도 채널계에서는 5xx라 `OUTCOME_UNKNOWN`이 되고 서킷 실패로 센다. 보수적인 쪽이라 둔다
    - 대외계는 단계마다 커밋해 DB 시간 초과가 롤백을 뜻하지 않는데, 공통 처리기가 `SERVICE_BUSY`로 답한다(내부 API 계약이 틀림). 고객에게는 채널계가 5xx를 결과 모름으로 바꿔 지금은 안전하다. 채널계가 503 본문의 코드를 읽기 시작하면 고쳐야 한다
    - Retry-After는 남은 시간이 아니라 대기 시간 전체(반쯤 열림에서 시험 슬롯이 차 거절돼도 10초). `OUTCOME_UNKNOWN`에는 Retry-After가 없다
    - 하위 서비스의 DB 시간 초과(`SERVICE_BUSY`)는 WARN뿐이라 채널계를 거치면 Sentry 어디에도 남지 않는다(16 C 이전부터)

- 그 밖: `GlobalExceptionHandler`의 같은 이름 메서드 `codeOf(ObjectError)`·`codeOf(ConstraintViolation)` 가운데 앞의 것을 `codeOfError`로 바꿨다. 메서드 참조(`::codeOf`)에서 IDE 컴파일러가 모호하다고 표시했다(Gradle의 javac는 통과). 동작은 같다

## 바뀐 파일

- common-web: `ErrorCode`, `GlobalExceptionHandler`
- channel-service: `build.gradle.kts`, `application.yml`, `client/DownstreamClient`·`DownstreamClients`·`AccountServiceClient`·`InterbankServiceClient`, `client/DownstreamRejectionHandler`(새)
- system-test: `build.gradle.kts`, `RunningServices`, `InterbankFailurePropagationTest`
- 테스트: `DownstreamResilienceTest`(새), `DownstreamClientsTest`(새), channel `AccountControllerTest`, common-web `GlobalExceptionHandlerTest`
- 문서: 이 문서, `ROADMAP.md`

## 남은 작업

- 대외계 → 상대 은행, 대외계 → 계정계 호출에도 서킷: 지금은 시간 상한뿐이다
- 조회·쓰기 서킷 분리, 반쯤 열림 대기 상한
- 서킷·상한 상태를 지표로(Actuator·Micrometer), 느린 호출 기준 실측
- Retry-After를 남은 시간으로, 결과 모름에도
