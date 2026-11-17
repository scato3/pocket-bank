# Gradle (Kotlin DSL) Configuration for Spring Boot Project

> Modified for pocket-bank: this file replaces the original `spring-boot-maven-config.md`
> (sivalabs-agent-skills, MIT). Same principles, expressed for Gradle Kotlin DSL.

## Key principles

Follow these principles when using Gradle for a Spring Boot application:

- Use the **Gradle wrapper** (`./gradlew`) and **Kotlin DSL** (`build.gradle.kts`, `settings.gradle.kts`).
- Use a **Java toolchain** so the build uses the declared JDK regardless of the developer's default JDK.
- Configure the `com.diffplug.spotless` plugin to format code and fail `check` when code is not formatted.
- Configure the built-in `jacoco` plugin and make `check` depend on `jacocoTestCoverageVerification`
  so the build fails below the desired line coverage (default 80%).
- Exclude the `@SpringBootApplication` entry point class from coverage (its `main()` is never run by tests).
- Fix the test and `bootRun` JVM timezone to UTC with `jvmArgs("-Duser.timezone=UTC")`.
- Use `developmentOnly` for `spring-boot-docker-compose` so it is not packaged into the production jar.
- When Actuator is added, enable `springBoot { buildInfo() }` and the `com.gorylenko.gradle-git-properties`
  plugin to expose build and git commit info via `/actuator/info`.
- The build gate is `./gradlew check` (or `./gradlew build`, which includes `check`).

## build.gradle.kts configuration

```kotlin
plugins {
    java
    id("org.springframework.boot") version "<boot-version>"
    id("io.spring.dependency-management") version "<version>"
    jacoco
    id("com.diffplug.spotless") version "<version>"
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    jvmArgs("-Duser.timezone=UTC")
    finalizedBy(tasks.jacocoTestReport)
}

tasks.bootRun {
    jvmArgs("-Duser.timezone=UTC")
}

val jacocoExcludes = listOf("com/example/Application.class")

tasks.jacocoTestReport {
    dependsOn(tasks.test)
    classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
}

tasks.jacocoTestCoverageVerification {
    classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
    violationRules {
        rule {
            limit {
                counter = "LINE"
                minimum = "0.80".toBigDecimal()
            }
        }
    }
}

tasks.check {
    dependsOn(tasks.jacocoTestCoverageVerification)
}

spotless {
    java {
        importOrder()
        removeUnusedImports()
        formatAnnotations()
        palantirJavaFormat("<version>")
    }
}
```

## Common commands

| Command | What it does |
|---|---|
| `./gradlew check` | compile, test, spotless check, coverage verification |
| `./gradlew spotlessApply` | fix formatting |
| `./gradlew bootRun` | run the app (starts `compose.yaml` services via docker compose support) |
| `./gradlew bootJar` | build the executable jar into `build/libs/` |
