# 레슨 2 · 검토 반영 (묶음 2-b: 테스트 빈틈 채우기)

- 검증: `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 30개 통과(실패 0)
- 상태: 커밋 전 (작업 트리 diff)
- 이번 묶음은 대부분 테스트 코드 변경이라, 테스트 코드 diff는 이 문서에 넣지 않는다. 운영·빌드 파일 diff만 싣는다

---

## 1. `build.gradle.kts`

```diff
@@ -68,7 +68,9 @@ tasks.bootRun {
     jvmArgs("-Duser.timezone=UTC")
 }
 
-// main() 진입점: @SpringBootTest 는 main() 을 거치지 않고 앱을 띄워서 측정할 수 없다. 로직이 없으므로 제외
+// main() 진입점: @SpringBootTest 는 main() 을 거치지 않고 앱을 띄워서 측정할 수 없다
+// main() 에는 TimeZone.setDefault(UTC) 가 있지만, 테스트 JVM 은 jvmArgs("-Duser.timezone=UTC") 로 같은 효과를 얻는다
+// (그래서 main() 의 시간대 설정을 지워도 테스트는 실패하지 않는다. 운영 실행에서만 의미가 있다)
 val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class")
 
 tasks.jacocoTestReport {
```

**왜:** 설정은 그대로이고 주석만 고쳤다. 원래 주석은 `main()`에 "로직이 없다"고 했지만, 실제로는 `TimeZone.setDefault(UTC)`라는 운영 동작이 들어 있다. 테스트는 Gradle의 `jvmArgs`로 같은 효과를 얻기 때문에, `main()`의 시간대 설정을 지워도 테스트가 실패하지 않는다. 이 사실을 주석에 그대로 적었다.

---

## 테스트 코드 변경 (코드는 생략, 무엇을 왜 바꿨는지만)

| 파일 | 바꾼 것 | 왜 |
|---|---|---|
| `AccountEntityTest.java` | 전각 공백(U+3000) 제거 테스트, BMP 밖 문자(U+20000) 50자 허용·51자 거부 테스트 추가 | 엔티티를 `trim()`·`length()`로 되돌려도 기존 테스트가 통과했다. 새 테스트로 그 실수를 잡는다 |
| `HealthControllerTest.java` | 시각이 `Instant.parse`로 읽히는지 추가 확인 | `endsWith("Z")`만으로는 `"abcZ"`도 통과했다 |
| `ModularityTest.java` | 계정계 규칙에서 `allowEmptyShould(true)` 제거, 문서 생성 테스트에 "검증 테스트가 아님" 주석 | 계정계 클래스가 이제 있으므로, 검사 대상이 0개가 되면(패키지 이름 오타 등) 실패해야 한다 |

변이 실험(직접 실행): `AccountEntity`를 잠시 `trim()`·`length()`로 바꾸자 새 테스트 2개만 실패했다(9개 중 2개). 확인 후 엔티티는 원래대로 되돌렸다(diff 없음).

## 검증

- `./gradlew check --rerun-tasks` 종료 코드 0, 테스트 30개 통과
- 서브 에이전트 검증: 이스케이프 문자, `hasSize(100)`, `allowEmptyShould` 제거, 스키마 검증 주석, `build.gradle.kts` 주석 모두 맞다고 확인. 주석 표현 3건(`trim()` 설명, 이모지 범위, UTF8 조건)과 의미 없는 `isNotNull()` 단언 1건을 고쳤다

## 바뀐 파일

```
 M build.gradle.kts
 M src/test/java/com/pocketbank/ModularityTest.java
 M src/test/java/com/pocketbank/account/domain/AccountEntityTest.java
 M src/test/java/com/pocketbank/health/api/HealthControllerTest.java
?? docs/changes/02-review-fixes-2.md
```

## 남은 작업

- 묶음 3: 문서·ROADMAP 정리
