# 레슨 8 · 전수 검토 개선 R4 — 설정·빌드 정리, `@AutoConfigureTestDatabase` 제거

- 범위: 미사용 의존성, Boot 기본값과 같은 설정, JaCoCo 설정 중복, 빈 `.gitkeep` 정리. DB 슬라이스 테스트 9곳의 `@AutoConfigureTestDatabase(replace = NONE)` 제거와 실제 Testcontainers PostgreSQL을 쓰는지 확인하는 테스트
- 상태: 커밋 전
- 파일: 설정 2개(`build.gradle.kts`, `application.yml`), 삭제 1개(`.gitkeep`), 테스트 11개(애너테이션 한 줄 삭제 9개 + 확인 테스트·접근자 2개). 한도를 넘은 이유: 같은 애너테이션 한 줄을 모든 DB 슬라이스 테스트에서 지우는 일이라 나누면 일부만 남아 규칙이 섞인다. 동작 변화는 없다

---

## 판단과 근거

### 1. `@AutoConfigureTestDatabase(replace = NONE)` 9곳 → 제거

- **먼저 확인한 것:** Boot 4.1.2 소스(`spring-boot-jdbc-test-4.1.2-sources.jar`)에서 기본값은 `Replace.NON_TEST`다. 설명: "자동 구성되었고 **테스트 DB**에 붙는 DataSource는 바꾸지 않는다. `@ServiceConnection`으로 붙인 Testcontainers DB는 테스트 DB로 본다."
- 예전 주석 "없으면 H2로 바뀐다"는 Boot 2 시절 동작이다(그때 기본값은 `ANY`). 지금은 낡은 설명이라 함께 지웠다.
- **확인 방법:** 제거 **전에** `@DataJpaTest`에서 "DataSource의 DB 이름이 PostgreSQL이고, JDBC URL이 Testcontainers 컨테이너의 URL과 같다"는 테스트를 넣어 통과를 확인했다. 그다음 9곳에서 지우고 `./gradlew check --rerun-tasks`로 다시 돌려 그 테스트와 나머지 전부가 통과했다.
- **이 확인 테스트가 잡는 범위(정확히):** 지금은 임베디드 DB(H2 등)가 클래스패스에 없어, 교체가 시도되면 컨텍스트가 먼저 실패한다. 이 테스트는 나중에 임베디드 DB가 전이 의존성으로 들어와 **조용히** 바뀌는 경우를 잡는다. `@JdbcTest`와 `@DataJpaTest`는 같은 경로로 DB를 고르므로 한 곳(`AccountRepositoryTest`)에만 둔다.
- **대안:** 애너테이션을 남겨 의도를 드러내는 방법. 기본값과 같은 설정을 반복하면 "왜 필요한가"를 계속 설명해야 하고 낡은 주석이 생긴다(실제로 생겼다). 확인 테스트 하나가 의도를 더 정확히 지킨다.

### 2. `testcontainers-junit-jupiter` 의존성 → 제거

`@Testcontainers`·`@Container`를 쓰는 곳이 없다. 컨테이너는 static 필드 + `@ServiceConnection`으로만 쓴다. 지운 뒤 `testRuntimeClasspath`에 남아 있지 않은 것(전이 의존성으로도 없음)을 확인했다.

### 3. `spring.flyway.locations: classpath:db/migration` → 제거

Boot 4.1.2 `FlywayProperties`의 기본값과 같다(서브 에이전트가 소스로 확인). 마이그레이션이 적용되는 것은 모든 DB 테스트가 통과해 확인했다.

### 4. JaCoCo 제외 설정 중복 → 한 곳으로

보고서(`jacocoTestReport`)와 커버리지 검사(`jacocoTestCoverageVerification`)에 같은 `classDirectories` 설정이 두 번 있었다. 둘의 공통 타입 `JacocoReportBase`에 `configureEach`로 한 번 건다. 한쪽만 고쳐 보고서와 검사가 다른 범위를 보는 일이 없어진다.
- 처음에는 `withType<…> { }`로 썼다가 서브 에이전트 지적(태스크를 설정 단계에서 바로 만드는 eager 방식)으로 `configureEach`(lazy)로 바꿨다.
- 바꾼 뒤에도 보고서에 `PocketBankApplication`과 Q 클래스가 빠져 있는 것을 확인했다. 커버리지 98%(2,088줄 중 27줄 미실행)로 80% 기준을 넘는다.

### 5. 루트 `.gitkeep` → 삭제

0바이트이고, 파일이 많은 디렉터리라 빈 디렉터리를 지킬 이유가 없다.

```diff
diff --git a/hyunsu/build.gradle.kts b/hyunsu/build.gradle.kts
index c18604e..7ed35c0 100644
--- a/hyunsu/build.gradle.kts
+++ b/hyunsu/build.gradle.kts
@@ -44,7 +44,6 @@ dependencies {
     testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
     testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
     testImplementation("org.springframework.boot:spring-boot-testcontainers")
-    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
     testImplementation("org.testcontainers:testcontainers-postgresql")
     testImplementation("org.springframework.boot:spring-boot-resttestclient")
     implementation("org.springframework.modulith:spring-modulith-starter-core")
@@ -86,13 +85,16 @@ tasks.bootRun {
 // Q 클래스: QueryDSL 이 만든 코드라 커버리지에서 뺀다(@Generated 라 JaCoCo 가 알아서 빼지만 의도를 드러내려 적는다)
 val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class", "com/pocketbank/**/Q*Entity.class")
 
+// 보고서와 커버리지 검사가 같은 범위를 보게 한 곳에서 뺀다
+tasks.withType<JacocoReportBase>().configureEach {
+    classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
+}
+
 tasks.jacocoTestReport {
     dependsOn(tasks.test)
-    classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
 }
 
 tasks.jacocoTestCoverageVerification {
-    classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
     violationRules {
         rule {
             limit {
diff --git a/hyunsu/src/main/resources/application.yml b/hyunsu/src/main/resources/application.yml
index d2bb9aa..7f84232 100644
--- a/hyunsu/src/main/resources/application.yml
+++ b/hyunsu/src/main/resources/application.yml
@@ -27,9 +27,6 @@ spring:
         connection:
           provider_disables_autocommit: true
 
-  flyway:
-    locations: classpath:db/migration
-
   # .env(커밋하지 않음)를 설정으로 읽는다. 없으면 환경변수만 본다. bootRun 이 docker compose 와 같은 .env 를 쓰게 한다
   config:
     import: optional:file:.env[.properties]
```

---

## 테스트 변경

| 파일 | 변경 |
|---|---|
| DB 슬라이스 테스트 9개(`AccountApiTest`, `AccountTableConstraintTest`, `JournalTableConstraintTest`, `AccountConcurrencyTest`, `AccountRepositoryTest`, `AccountServiceTest`, `JournalEntryRepositoryTest`, `LedgerReconciliationTest`, `TransactionHistoryQueryTest`) | `@AutoConfigureTestDatabase(replace = NONE)`와 import 삭제 |
| `AccountRepositoryTest` | `테스트_DB는_Testcontainers_PostgreSQL이다` 추가: DB 이름 `PostgreSQL`, JDBC URL이 컨테이너 URL과 같음 |
| `TestcontainersConfiguration` | `jdbcUrl()` 공개 접근자(위 확인용) |

## 검증

| 확인 | 결과 |
|---|---|
| 제거 전 확인 테스트 | 통과(지금도 컨테이너에 붙어 있다) |
| 9곳 제거 후 `./gradlew check --rerun-tasks` | 종료 코드 0, 테스트 223개 통과(222 + 확인 테스트 1) |
| JaCoCo 제외 유지 | 보고서에 `com.pocketbank`(PocketBankApplication) 패키지·Q 클래스 없음 |
| 의존성 제거 | `testRuntimeClasspath`에 `testcontainers-junit-jupiter` 없음 |

**검토 결과** (서브 에이전트)

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. DB를 쓰는 테스트 11개 모두 `@Import(TestcontainersConfiguration.class)`가 있다(없는 2개는 `@WebMvcTest`라 DB를 안 쓴다) | — |
| SHOULD IMPROVE | 확인 테스트가 두 슬라이스에 똑같이 있다. 같은 경로라 한 곳이면 된다 | `AccountRepositoryTest` 한 곳만 |
| SHOULD IMPROVE | 접근자 주석에 쓰는 클래스 이름을 적어 두면 옮길 때 틀린다 | 이름 뺌 |
| SHOULD IMPROVE | 확인 테스트가 잡는 범위를 정확히 적을 것 | 주석에 "임베디드 DB가 조용히 들어오는 경우" |
| ALTERNATIVE | `withType { }`(eager) 대신 `configureEach`(lazy) | 반영 |
| KEEP | Flyway 기본 위치가 지운 값과 같음(소스 확인), `junit-platform-launcher`·jacoco 의존 관계는 필요 | — |

## 바뀐 파일

```
D  .gitkeep
 M ROADMAP.md
 M build.gradle.kts
 M src/main/resources/application.yml
 M src/test/java/com/pocketbank/TestcontainersConfiguration.java
 M src/test/java/com/pocketbank/account/AccountApiTest.java
 M src/test/java/com/pocketbank/account/AccountTableConstraintTest.java
 M src/test/java/com/pocketbank/account/JournalTableConstraintTest.java
 M src/test/java/com/pocketbank/account/domain/AccountConcurrencyTest.java
 M src/test/java/com/pocketbank/account/domain/AccountRepositoryTest.java
 M src/test/java/com/pocketbank/account/domain/AccountServiceTest.java
 M src/test/java/com/pocketbank/account/domain/JournalEntryRepositoryTest.java
 M src/test/java/com/pocketbank/account/domain/LedgerReconciliationTest.java
 M src/test/java/com/pocketbank/account/domain/TransactionHistoryQueryTest.java
?? docs/changes/08-review-fixes-4.md
```

## 남은 작업

R5 테스트 공용 컨텍스트(전후 컨텍스트 수·전체 시간 측정) → R6 테스트 헬퍼·신뢰성
