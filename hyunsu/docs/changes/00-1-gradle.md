# 00-1. 빌드 도구를 Maven에서 Gradle(Kotlin DSL)로 전환

- 검증: `./gradlew check` 종료 코드 0. 테스트 1개 통과, 라인 커버리지 100%(18줄 중 18줄), spotless 통과
- 로컬 실행 확인: `./gradlew bootRun`을 실행하면 compose로 PostgreSQL 18.7이 뜨고(임의 포트), `GET /api/health`가 `{"status":"UP",...Z}`를 응답
- 테스트 실패 → 통과 과정: 해당 없음. 기능이 아니라 빌드 도구를 바꾼 작업이라, 같은 테스트가 Maven 때와 똑같이 통과하는지(회귀 없음)로 확인했다

---

## 1. 한눈에 보기

| 변경 | 이유 (한 줄) |
|---|---|
| `pom.xml`, `mvnw`, `.mvn/` 삭제 → `build.gradle.kts`, `settings.gradle.kts`, `gradlew`, `gradle/` 추가 | 요즘 Spring 신규 프로젝트의 기본값(Initializr 기본이 Gradle)이고, Kotlin 프로젝트에서 흔히 쓰는 도구 |
| Maven 플러그인 설정을 Gradle로 옮김 | spotless·jacoco·UTC 설정을 그대로 유지 |
| 커밋 기준 `./mvnw verify` → `./gradlew check` | Gradle에서 테스트·포맷·커버리지 검사를 한 번에 돌리는 작업 |
| spring-boot 스킬의 Maven 문서 → Gradle 문서 | 스킬이 Maven 기준으로 안내하지 않게 |
| `.gitignore` | `target/` 대신 `build/`, `.gradle` |

> `build.gradle.kts`의 `plugins` 앞부분, `dependencies` 목록, `gradle/wrapper/`, `gradlew`는 Initializr 기본 생성물이라 생략했어요. 아래는 직접 추가한 부분만이에요.

---

## 2. 파일별 변경

### 2-1. `build.gradle.kts` — 직접 추가한 부분

```kotlin
plugins {
    // ... Initializr 기본 (java, spring boot, dependency-management)
    jacoco                                            // 커버리지 측정. Gradle 내장이라 버전 없음
    id("com.diffplug.spotless") version "8.11.0"      // 포맷 검사
}

dependencies {
    // ... Initializr 기본
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
}

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs("-Duser.timezone=UTC")                    // 테스트 JVM 시간대 고정
    finalizedBy(tasks.jacocoTestReport)               // 테스트가 끝나면 리포트 생성
}

tasks.bootRun {
    jvmArgs("-Duser.timezone=UTC")                    // bootRun도 UTC
}

val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class")

tasks.jacocoTestCoverageVerification {
    classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
    violationRules {
        rule { limit { counter = "LINE"; minimum = "0.80".toBigDecimal() } }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)   // check에 커버리지 검사 연결
}

spotless {
    java {
        importOrder(); removeUnusedImports(); formatAnnotations()
        palantirJavaFormat("2.85.0")
    }
}
```

**Maven 설정과 1:1 대응**

| 하는 일 | Maven (`pom.xml`) | Gradle (`build.gradle.kts`) |
|---|---|---|
| 테스트 JVM 시간대 | surefire `<argLine>@{argLine} -Duser.timezone=UTC</argLine>` | `jvmArgs("-Duser.timezone=UTC")` |
| 앱 실행 JVM 시간대 | spring-boot-maven-plugin `<jvmArguments>` | `tasks.bootRun { jvmArgs(...) }` |
| 커버리지 기준 | jacoco `check` execution을 `verify` 단계에 붙임 | `tasks.check { dependsOn(jacocoTestCoverageVerification) }` |
| 포맷 검사 | spotless `check` goal을 `compile` 단계에 붙임 | spotless 플러그인이 `check`에 자동으로 연결 |
| 로컬 전용 의존성 | `<scope>runtime</scope><optional>true</optional>` | `developmentOnly(...)` |

**왜 이렇게 했나**
- **`@{argLine}` 함정이 사라졌어요.** Maven에서는 JaCoCo 설정을 덮어쓰지 않으려고 `@{argLine}`을 붙여야 했어요. Gradle의 jacoco 플러그인은 테스트 작업에 에이전트를 따로 붙이기 때문에 `jvmArgs`를 그냥 추가하면 돼요.
- **`developmentOnly`**: docker compose 지원은 로컬 개발에서만 필요해요. 이렇게 선언하면 `bootRun`에서는 쓰이고 운영용 jar(`bootJar`)에는 들어가지 않아요.
- **`check`를 기준으로 삼은 이유**: `test`는 테스트만 돌려요. `check`는 테스트, 포맷 검사, 커버리지 검사를 모두 돌려요. Maven의 `verify`와 같은 위치예요.

### 2-2. spring-boot 스킬 (`.claude/skills/spring-boot/`)

| 파일 | 변경 |
|---|---|
| `references/spring-boot-maven-config.md` | 삭제 → `spring-boot-gradle-config.md`로 교체 (같은 원칙을 Gradle 문법으로) |
| `SKILL.md` | 빌드 설정 안내를 Gradle 문서로 연결. 남아 있는 Maven XML 예시는 Gradle로 옮겨 쓴다는 규칙 추가 |
| `references/spring-boot-docker-compose.md` | 의존성 예시를 `developmentOnly(...)`로 |
| `references/spring-boot-rest-api-testing.md` | Testcontainers 의존성 표기를 Gradle 기준으로 |
| `SOURCE.txt` | 원본 대비 수정 내역 기록 (MIT 라이선스는 수정을 허용하지만, 원본과 다르다는 걸 남겨 둠) |

### 2-3. 기타

- `CLAUDE.md`: 빌드 도구는 Gradle Kotlin DSL이고 `pom.xml`은 만들지 않아요. 커밋 조건은 `./gradlew check` 종료 코드 0이에요.
- `ROADMAP.md`, `compose.yaml` 주석: 명령어를 `./gradlew check`, `./gradlew bootRun`으로 바꿨어요.
- `.gitignore`: Initializr의 Gradle용 기본값 + `.env`

---

## 3. 면접 예상 질문

**Q1. Maven과 Gradle의 차이는?**
> 둘 다 의존성 관리와 빌드를 맡는 도구예요. Maven은 XML로 선언하고 정해진 라이프사이클(`compile` → `test` → `package` → `verify`)을 따라서, 누가 만들어도 구조가 비슷해요. Gradle은 Kotlin이나 Groovy 코드로 작업(task) 간 의존 그래프를 정의해서 자유도가 높아요. 증분 빌드, 빌드 캐시, 데몬 덕분에 큰 프로젝트에서 더 빨라요. 대신 빌드 스크립트가 복잡해지기 쉬워요.

**Q2. Gradle의 `implementation`과 `api`, `compileOnly`, `runtimeOnly`, `developmentOnly`의 차이는?**
> `implementation`은 컴파일과 실행에 모두 쓰지만, 이 모듈을 의존하는 다른 모듈에는 노출하지 않아요. `api`는 노출해요(`java-library` 플러그인 필요). `compileOnly`는 컴파일 때만 써요(예: Lombok). `runtimeOnly`는 실행 때만 써요(예: JDBC 드라이버). `developmentOnly`는 Spring Boot가 추가한 것으로, `bootRun`에서만 쓰고 운영 jar에는 넣지 않아요.

**Q3. Java toolchain을 쓰는 이유는?**
> `JavaLanguageVersion.of(25)`로 선언하면 개발자 PC의 기본 JDK가 무엇이든 Gradle이 JDK 25로 컴파일하고 테스트해요. "내 PC에서는 되는데"라는 문제를 줄여요.

**Q4. Gradle wrapper를 커밋하는 이유는? `gradle-wrapper.jar`는 바이너리인데 커밋해도 되나요?**
> 누가 빌드하든 같은 Gradle 버전(여기서는 9.9.1)을 쓰게 하려는 거예요. `gradle-wrapper.jar`는 그 버전을 내려받아 실행하는 작은 실행기라서 커밋하는 게 표준이에요. `gradle-wrapper.properties`의 `validateDistributionUrl`과 배포 URL로 받는 대상을 고정해요.

**Q5. `./gradlew build`, `check`, `test`의 차이는?**
> `test`는 테스트만 실행해요. `check`는 `test`에 더해 `check`에 연결된 검증 작업(여기서는 spotless, 커버리지 검사)까지 실행해요. `build`는 `check`에 jar 생성(`assemble`)까지 더한 거예요.

**Q6. 빌드 도구를 바꿀 때 무엇을 확인해야 하나요?**
> 의존성 버전이 같은지(여기서는 둘 다 Spring Boot BOM으로 관리돼서 같아요), 테스트 JVM 옵션이 옮겨졌는지, 품질 게이트(포맷, 커버리지)가 실제로 실패를 막는지, CI 명령어와 결과물 경로(`target/` → `build/libs/`)가 바뀌었는지 확인해요. 이번에는 `check` 통과, 커버리지 리포트 생성, `bootRun` 실행까지 확인했어요.
