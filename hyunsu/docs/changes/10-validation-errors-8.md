# 레슨 10 · ④-b Sentry 테스트 격리

- 범위: Sentry SDK의 전역 상태가 다른 테스트로 새지 않게, Sentry 테스트를 별도 Gradle 작업에서 클래스마다 새 JVM으로 돌린다. DSN이 비었을 때의 동작도 테스트한다
- 상태: 커밋 전. ④-a(Sentry 도입, `10-validation-errors-7.md`)도 아직 커밋 전이라 아래 diff에는 ④-a의 `build.gradle.kts` 변경(의존성, `SENTRY_DSN=""`)도 함께 보인다
- 사용자 결정(커밋 전 검토 12개 항목 중 11, 12번): 테스트 격리부터 한다. 필요하면 별도 Gradle Test 작업과 JVM을 쓴다. 남은 항목은 ④-c(`ErrorReporter`), ④-d(정제 정책 강화)에서 한다
- 파일: 설정 1개(`build.gradle.kts`), 테스트 2개(`SentryReportingTest`, `SentryDisabledTest` 새 파일)

---

## 재현: 전역 상태가 다음 테스트로 샌다

임시 테스트(`Sentry.isEnabled()`가 false인지 확인)를 `SentryReportingTest`와 같은 JVM에서 뒤에 돌렸다.

```
SentryReportingTest     tests=3 failures=0
ZzSentryLeakProbeTest   Expecting value to be false but was true
```

- Sentry SDK는 JVM 하나에 하나뿐이다. Spring 컨텍스트가 뜰 때마다 그 컨텍스트의 설정으로 다시 초기화된다. 빈 DSN이면 SDK가 닫힌다(`Sentry.preInitConfigurations`).
- 컨텍스트가 끝나도 SDK는 켜진 채로 남는다. 그래서 결과가 실행 순서와 컨텍스트 캐시에 따라 달라진다. 예를 들어 다른 테스트의 500이 앞 테스트의 가짜 전송기로 들어가고, "DSN이 없으면 꺼져 있다"는 확인도 순서에 따라 결과가 바뀐다.
- 고친 뒤 같은 임시 테스트를 메인 `test` 작업에서 돌리자 통과했다. 확인 후 임시 테스트는 지웠다. 이 테스트는 앞에 무엇이 돌았는지에 따라 결과가 바뀌어 상시 검사로 두기 어렵다.

## 구조

| 작업 | 대상 | JVM |
|---|---|---|
| `test` | `@Tag("sentry")`를 뺀 나머지(461개) | 하나를 같이 쓴다 |
| `sentryTest` | `@Tag("sentry")`(`SentryReportingTest`, `SentryDisabledTest`) | 클래스마다 새 JVM(`forkEvery = 1`). 두 클래스의 PID가 84213, 84377로 달랐다 |

- `check`가 `sentryTest`를 부른다. `test`만 돌려도 `sentryTest`는 따라 돌지 않는다(`./gradlew test --dry-run`으로 확인).
- JaCoCo 보고서와 커버리지 검사는 두 작업의 측정 결과를 합친다. `forkEvery`로 JVM이 여러 개 떠도 같은 `sentryTest.exec`에 이어 쓴다.
- 처음에는 보고서를 각 테스트 작업에 `finalizedBy`로 걸었다. 그러자 `test`만 돌려도 보고서가 `sentryTest`를 끌고 왔다(서브 에이전트 지적). 그래서 `check`에서 보고서를 부르도록 바꿨다.

| 방식 | 판단 |
|---|---|
| **별도 작업 + 클래스마다 새 JVM** | **채택.** 실행 순서나 컨텍스트 캐시와 상관없다. 대가로 JVM과 Testcontainers가 클래스마다 한 번씩 더 뜬다(지금 2개) |
| 테스트가 끝날 때 `Sentry.close()`(JUnit 확장) | 캐시에서 다시 꺼낸 컨텍스트가 닫힌 SDK를 다시 열지 않는다. 그 점을 따로 다뤄야 해서 DEFER |
| 같은 JVM에서 클래스 순서 고정 | 컨텍스트 캐시가 남아 근본 해결이 아니다 |

```diff
diff --git a/hyunsu/build.gradle.kts b/hyunsu/build.gradle.kts
index 7ed35c0..0ce35af 100644
--- a/hyunsu/build.gradle.kts
+++ b/hyunsu/build.gradle.kts
@@ -31,6 +31,10 @@ extra["springModulithVersion"] = "2.1.1"
 // 7.8·7.8.2 는 2026-11-26 발표라 레슨 7 시점(2026-11-27)에 너무 새것이었다
 val querydslVersion = "7.7"
 
+// Spring Boot 4 용 스타터(sentry-spring-boot-4-starter, 확인: Maven Central). 8.66.0 은 레슨 10 ④ 시점(2026-12-01)에
+// 6일 된 것이라 20일 된 8.64.0(2026-11-11)을 쓴다
+val sentryVersion = "8.64.0"
+
 dependencies {
     implementation("org.springframework.boot:spring-boot-starter-data-jpa")
     implementation("org.springframework.boot:spring-boot-starter-flyway")
@@ -47,6 +51,7 @@ dependencies {
     testImplementation("org.testcontainers:testcontainers-postgresql")
     testImplementation("org.springframework.boot:spring-boot-resttestclient")
     implementation("org.springframework.modulith:spring-modulith-starter-core")
+    implementation("io.sentry:sentry-spring-boot-4-starter:$sentryVersion")
     implementation("io.github.openfeign.querydsl:querydsl-jpa:$querydslVersion") {
         // querydsl-core 가 리액티브 조회용으로 reactor-core 를 끌고 온다(확인: dependencyInsight). JPA 조회는 쓰지 않는다
         exclude(group = "io.projectreactor")
@@ -70,9 +75,32 @@ tasks.withType<Test> {
         val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
         environment("POCKETBANK_CURSOR_KEY", Base64.getEncoder().encodeToString(key))
     }
+    // 개발자가 .env 에 DSN 을 채워도 테스트의 500 이 실제 Sentry 로 가지 않게 한다. 환경변수가 .env(설정 파일)보다 우선한다
+    environment("SENTRY_DSN", "")
     // 개발자 PC 가 KST 여도 테스트가 UTC 로 돌게
     jvmArgs("-Duser.timezone=UTC")
-    finalizedBy(tasks.jacocoTestReport)
+}
+
+// Sentry SDK 는 JVM 에 하나뿐인 전역 상태다. Spring 컨텍스트가 뜰 때마다 그 설정으로 다시 초기화되고(빈 DSN 이면 닫힌다. 확인: Sentry.preInitConfigurations),
+// 끝난 뒤에도 켜진 채 남아 같은 JVM 의 다른 테스트로 샌다(확인: SentryReportingTest 뒤에 돈 테스트에서 Sentry.isEnabled() 가 true)
+// 그래서 @Tag("sentry") 테스트는 따로 모아 클래스마다 새 JVM 에서 돌린다. 실행 순서·컨텍스트 캐시와 상관없다
+val sentryTest by tasks.registering(Test::class) {
+    description = "Sentry 전역 상태를 쓰는 테스트를 클래스마다 새 JVM 에서 돌린다"
+    group = "verification"
+    testClassesDirs = sourceSets.test.get().output.classesDirs
+    classpath = sourceSets.test.get().runtimeClasspath
+    useJUnitPlatform { includeTags("sentry") }
+    forkEvery = 1
+    shouldRunAfter(tasks.test)
+}
+
+tasks.test {
+    useJUnitPlatform { excludeTags("sentry") }
+}
+
+// 보고서는 두 테스트 작업의 결과를 합쳐 만든다. 테스트 작업에 finalizedBy 로 걸면 test 만 돌려도 sentryTest 가 따라 돈다
+tasks.check {
+    dependsOn(sentryTest, tasks.jacocoTestReport)
 }
 
 tasks.bootRun {
@@ -85,13 +113,14 @@ tasks.bootRun {
 // Q 클래스: QueryDSL 이 만든 코드라 커버리지에서 뺀다(@Generated 라 JaCoCo 가 알아서 빼지만 의도를 드러내려 적는다)
 val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class", "com/pocketbank/**/Q*Entity.class")
 
-// 보고서와 커버리지 검사가 같은 범위를 보게 한 곳에서 뺀다
+// 보고서와 커버리지 검사가 같은 범위를 보게 한 곳에서 뺀다. 두 테스트 작업의 측정 결과를 합친다
 tasks.withType<JacocoReportBase>().configureEach {
     classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
+    executionData(tasks.test.get(), sentryTest.get())
 }
 
 tasks.jacocoTestReport {
-    dependsOn(tasks.test)
+    dependsOn(tasks.test, sentryTest)
 }
 
 tasks.jacocoTestCoverageVerification {
```

## 테스트 변경

| 파일 | 변경 |
|---|---|
| `SentryReportingTest` | `@Tag("sentry")`. 전역 상태 설명 주석은 `build.gradle.kts` 한 곳으로 옮겼다 |
| `SentryDisabledTest`(새 파일) | `sentry.dsn=`(빈 값)으로 500을 낸다. 응답은 그대로 500 `INTERNAL_ERROR`이고 `X-Trace-Id`가 있다. `Sentry.isEnabled()`는 false이고, 가짜 전송기에 이벤트도 다른 항목도 0건이다 |

## 검증

- **재현 → 수정:** 위 임시 테스트가 같은 JVM에서는 실패했고, 분리 뒤 메인 작업에서는 통과했다.
- **`./gradlew check --rerun-tasks`:** 종료 코드 0. `test` 461개, `sentryTest` 4개 통과
- **실패한 실행 기록:** 중간에 두 번 실패했다.
  - 한 번은 `sentryTest`의 Gradle 내부 결과 파일(`build/test-results/sentryTest/binary/in-progress-results-generic.bin`)이 사라져 `NoSuchFileException`이 났다.
  - 한 번은 커버리지 검사가 `test.exec` 0바이트를 읽었다.
  - 서브 에이전트 분석으로는 같은 `build/`를 쓰는 다른 Gradle 실행이 겹쳤을 가능성이 크다. 이 파일은 워커 JVM이 아니라 Gradle 빌드 프로세스가 관리하고, JaCoCo 파일은 JVM이 끝날 때 채워진다. 원인은 직접 확인하지 못했다.
  - 그 뒤 `--rerun-tasks`로 연속 세 번 통과했다.

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음 | — |
| SHOULD IMPROVE | `finalizedBy(jacocoTestReport)` 때문에 `test`만 돌려도 `sentryTest`가 돈다 | `check`가 보고서를 부르게 바꿨다 |
| SHOULD IMPROVE | "자기 JVM에서 돈다" 설명이 세 곳에 있다 | `build.gradle.kts`에만 둔다 |
| SHOULD IMPROVE | 괄호 속 "빈 DSN이면 닫힌다"의 근거가 없다 | 확인한 소스(`Sentry.preInitConfigurations`)를 적었다 |
| ALTERNATIVE | `SentryDisabledTest`가 `SentryReportingTest`의 중첩 클래스(가짜 컨트롤러, 전송기)를 가져다 쓴다 | 쓰는 곳이 둘뿐이다. 세 번째가 생기면 `SentryTestSupport`로 뺀다 |
| ALTERNATIVE | `executionData(tasks.test.get(), …)`의 `.get()`이 작업을 설정 단계에서 미리 만든다 | 이 크기에서는 차이가 없다 |
| DEFER | `Sentry.close()` 확장으로 JVM 분리 없이 격리하기 | 위 표 참고 |
| KEEP | `includeTags`는 `withType`의 `useJUnitPlatform()` 뒤에도 살아 있다(태그 붙은 2개 클래스만 돌았다), `testClassesDirs`·`classpath` 직접 지정, `shouldRunAfter(test)` | — |

## 바뀐 파일

```
 M .env.example
 M ROADMAP.md
 M build.gradle.kts
 M docs/changes/10-validation-errors.md
 M src/main/java/com/pocketbank/shared/GlobalExceptionHandler.java
 M src/main/resources/application.yml
?? docs/changes/10-validation-errors-7.md
?? src/main/java/com/pocketbank/shared/SentryEventScrubber.java
?? src/test/java/com/pocketbank/shared/SentryDisabledTest.java
?? src/test/java/com/pocketbank/shared/SentryReportingTest.java
```

## 남은 작업

- ④-c `ErrorReporter`: 추적 ID를 명시적으로 넘기고 `report_source`를 붙인다. Sentry 호출이 실패해도 응답에 영향이 없게 한다. 전송 실패 테스트를 추가한다
- ④-d 정제 정책 강화: message·extra·contexts·tags에 허용 목록을 적용하고, 프레임과 `mechanism`의 자유 칸을 지운다. 요청 문맥이 없으면 transaction도 지운다. 정제에 실패하면 이벤트를 버린다. `report_source`가 없는 이벤트는 버리고, 자동 수집 통합과 쓰지 않는 수집 경로는 끈다
