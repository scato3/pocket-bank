# 레슨 10 · Sentry 과잉 방어 축소 B (빌드 격리 되돌리기)

- 범위: Sentry 테스트만 따로 돌리던 Gradle 작업(`sentryTest`, 클래스마다 새 JVM)을 없애고 모든 테스트를 기본 `test` 작업 한 JVM에서 돌린다. `SentryDisabledTest`를 지운다
- 근거: 사용자 검토 문서 `docs/changes/10-sentry-review.md`의 15, 16번
  - "빈 DSN이면 꺼진다"는 SDK의 동작이고 우리 코드가 하는 일이 없다.
  - 그 테스트를 실행 순서와 상관없이 통과시키려고 빌드 구조를 바꿨다.
- 상태: 커밋 전. 축소 A는 `9d175f2`로 푸시했다. ①-a(거래번호)도 작업 트리에 함께 있다
- 파일: 설정 1개(`build.gradle.kts`), 테스트 3개(`SentryReportingTest`의 `@Tag`, `ErrorReporterTest` 주석, `SentryDisabledTest` 삭제)

---

## 바뀐 것

- `build.gradle.kts`는 Sentry 도입 이전(`78b0585~1`) 모양으로 돌아갔다. 다른 점은 Sentry 의존성과 테스트 작업의 `SENTRY_DSN=""` 두 가지뿐이다.
  - `SENTRY_DSN=""`는 남긴다. 개발자가 `.env`에 DSN을 채우면 테스트의 500이 실제 Sentry로 간다. 환경변수가 설정 파일보다 우선하므로 실제로 일어나는 일이다(검토 문서의 "같이 남길 것").
- JaCoCo는 다시 `test` 작업 하나의 측정 결과만 본다. 보고서는 `test` 뒤에 따라 돈다(`finalizedBy`).
- `SentryReportingTest`는 기본 `test` 작업에서 돈다.
  - 이 테스트의 컨텍스트(가짜 DSN, 메모리 전송기)가 전역 SDK를 켠 채 남을 수 있다. 그래도 네트워크로는 나가지 않는다.
  - 다음에 DSN 없이 뜨는 컨텍스트가 SDK를 다시 닫는다(`Sentry.preInitConfigurations`).

```diff
diff --git a/hyunsu/build.gradle.kts b/hyunsu/build.gradle.kts
index 0ce35af..96fcf15 100644
--- a/hyunsu/build.gradle.kts
+++ b/hyunsu/build.gradle.kts
@@ -75,32 +75,11 @@ tasks.withType<Test> {
         val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
         environment("POCKETBANK_CURSOR_KEY", Base64.getEncoder().encodeToString(key))
     }
-    // 개발자가 .env 에 DSN 을 채워도 테스트의 500 이 실제 Sentry 로 가지 않게 한다. 환경변수가 .env(설정 파일)보다 우선한다
+    // 개발자가 .env 에 DSN 을 채워도 테스트의 500 이 실제 Sentry 로 가지 않게 한다. 환경변수가 .env(application.yml 의 config.import 로 읽는 설정 파일)보다 우선한다
     environment("SENTRY_DSN", "")
     // 개발자 PC 가 KST 여도 테스트가 UTC 로 돌게
     jvmArgs("-Duser.timezone=UTC")
-}
-
-// Sentry SDK 는 JVM 에 하나뿐인 전역 상태다. Spring 컨텍스트가 뜰 때마다 그 설정으로 다시 초기화되고(빈 DSN 이면 닫힌다. 확인: Sentry.preInitConfigurations),
-// 끝난 뒤에도 켜진 채 남아 같은 JVM 의 다른 테스트로 샌다(확인: SentryReportingTest 뒤에 돈 테스트에서 Sentry.isEnabled() 가 true)
-// 그래서 @Tag("sentry") 테스트는 따로 모아 클래스마다 새 JVM 에서 돌린다. 실행 순서·컨텍스트 캐시와 상관없다
-val sentryTest by tasks.registering(Test::class) {
-    description = "Sentry 전역 상태를 쓰는 테스트를 클래스마다 새 JVM 에서 돌린다"
-    group = "verification"
-    testClassesDirs = sourceSets.test.get().output.classesDirs
-    classpath = sourceSets.test.get().runtimeClasspath
-    useJUnitPlatform { includeTags("sentry") }
-    forkEvery = 1
-    shouldRunAfter(tasks.test)
-}
-
-tasks.test {
-    useJUnitPlatform { excludeTags("sentry") }
-}
-
-// 보고서는 두 테스트 작업의 결과를 합쳐 만든다. 테스트 작업에 finalizedBy 로 걸면 test 만 돌려도 sentryTest 가 따라 돈다
-tasks.check {
-    dependsOn(sentryTest, tasks.jacocoTestReport)
+    finalizedBy(tasks.jacocoTestReport)
 }
 
 tasks.bootRun {
@@ -113,14 +92,13 @@ tasks.bootRun {
 // Q 클래스: QueryDSL 이 만든 코드라 커버리지에서 뺀다(@Generated 라 JaCoCo 가 알아서 빼지만 의도를 드러내려 적는다)
 val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class", "com/pocketbank/**/Q*Entity.class")
 
-// 보고서와 커버리지 검사가 같은 범위를 보게 한 곳에서 뺀다. 두 테스트 작업의 측정 결과를 합친다
+// 보고서와 커버리지 검사가 같은 범위를 보게 한 곳에서 뺀다
 tasks.withType<JacocoReportBase>().configureEach {
     classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
-    executionData(tasks.test.get(), sentryTest.get())
 }
 
 tasks.jacocoTestReport {
-    dependsOn(tasks.test, sentryTest)
+    dependsOn(tasks.test)
 }
 
 tasks.jacocoTestCoverageVerification {
```

## 검증

- **`./gradlew clean check` 두 번 연속:** 두 번 모두 종료 코드 0. `test` 470개 통과(축소 A의 465 + `SentryReportingTest` 5, `SentryDisabledTest` 1개 삭제). 실행 전에 다른 Gradle 실행이 없는 것을 확인했다
- 한 JVM으로 돌아가면 다른 테스트의 스레드 예외가 가짜 전송기로 들어가 `hasSize(1)`이 흔들릴 수 있다는 우려가 있었다(축소 A 검증의 DEFER). 두 번 모두 흔들리지 않았다

- **서브 에이전트 검증:**

| 구분 | 내용 | 처리 |
|---|---|---|
| MUST FIX | 없음. 빌드는 Sentry 도입 전과 세 군데(버전 상수, 의존성, `SENTRY_DSN=""`)만 다르다 | — |
| SHOULD IMPROVE | `SENTRY_DSN=""` 주석의 근거(환경변수 > `.env`)가 `application.yml`의 `config.import`에 달려 있다는 게 드러나지 않는다 | 주석에 적었다 |
| ALTERNATIVE | `SentryReportingTest`에 `@AfterAll Sentry.close()`를 두면 전역 SDK가 뒤 테스트로 새지 않는다 | 지금은 새도 무해하다(가짜 DSN, 메모리 전송기. "Sentry가 꺼져 있다"를 단언하는 테스트가 없다). 그런 테스트를 더할 때 넣는다 |
| KEEP | 한 JVM에서도 `hasSize(1)`이 흔들리지 않는 근거: JUnit이 클래스를 차례로 돌리고(병렬 설정 없음), 이 클래스가 도는 동안 새 컨텍스트가 생기지 않으며, 이벤트는 요청 스레드에서 바로 전송기로 간다 | — |

## 주석 정리

사용자 지적: 운영 코드의 레슨 번호·사용자 결정·진행 이력 주석은 문서로 옮기기로 했는데(레슨 11 전 보완 ④), 그 뒤 쓴 코드에도 계속 넣었다. 이번 세션에 넣은 것을 걷어 냈다.
- `SentryEventScrubber`: `(재현: docs/changes/…)`, `(검토: docs/changes/…)` → `(확인: SDK 8.64.0)`
- `SentryReportingTest`: 재현 문서 경로
- `build.gradle.kts`: "레슨 10 ④ 시점" → 날짜
- `IdempotencyStore`: `(사용자 결정)`

예전 레슨에서 쌓인 것(`AccountService`, `AccountApi`, `application.yml` 등)은 ④ 묶음에서 옮긴다.

## 남은 작업

- ①-a(거래번호) 푸시, 이어서 ①-b HTTP 응답 계약
