// 모든 Java 모듈: Java 25, 포맷 검사, 줄 커버리지 80%, 테스트 JVM 은 UTC
plugins {
    java
    jacoco
    id("com.diffplug.spotless")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

// 함정: Spring 이 @PathVariable·@RequestParam 이름을 매개변수 이름에서 읽는다. Boot 플러그인이 없는 모듈(common-web)도 켜야 한다
tasks.withType<JavaCompile>().configureEach {
    options.compilerArgs.add("-parameters")
}

tasks.withType<Test> {
    useJUnitPlatform()
    // .env 에 DSN 이 있어도 테스트 오류가 실제 Sentry 로 가지 않게 한다(환경변수가 .env 보다 우선한다)
    environment("SENTRY_DSN", "")
    jvmArgs("-Duser.timezone=UTC")
    finalizedBy(tasks.jacocoTestReport)
}

tasks.jacocoTestReport {
    dependsOn(tasks.test)
}

tasks.jacocoTestCoverageVerification {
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

// 포맷이 어긋나면 check 가 실패한다. 고치려면 ./gradlew spotlessApply
spotless {
    java {
        importOrder()
        removeUnusedImports()
        formatAnnotations()
        palantirJavaFormat("2.85.0")
    }
}
