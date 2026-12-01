import java.security.SecureRandom
import java.util.Base64

plugins {
    java
    id("org.springframework.boot") version "4.1.2"
    id("io.spring.dependency-management") version "1.1.7"
    jacoco
    // 포맷이 어긋나면 check 가 실패한다. 고치려면 ./gradlew spotlessApply
    id("com.diffplug.spotless") version "8.11.0"
}

group = "com.pocketbank"
version = "0.0.1-SNAPSHOT"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

// Initializr 가 Boot 4.1.2 에 맞춰 고른 값
extra["springModulithVersion"] = "2.1.1"

// 복잡한 조회(조인·동적 조건)는 QueryDSL 로 쓴다. 원조 com.querydsl 대신 관리가 이어지는 OpenFeign 포크
// 7.7(2026-09-23 발표): Hibernate 7.4.10 으로 빌드됐고 Hibernate 의존성은 optional 이라 실행은 Boot 의 7.4.13 을 쓴다
// 7.8·7.8.2 는 2026-11-26 발표라 레슨 7 시점(2026-11-27)에 너무 새것이었다
val querydslVersion = "7.7"

// Spring Boot 4 용 스타터(sentry-spring-boot-4-starter, 확인: Maven Central). 8.66.0 은 레슨 10 ④ 시점(2026-12-01)에
// 6일 된 것이라 20일 된 8.64.0(2026-11-11)을 쓴다
val sentryVersion = "8.64.0"

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.flywaydb:flyway-database-postgresql")
    developmentOnly("org.springframework.boot:spring-boot-docker-compose")
    runtimeOnly("org.postgresql:postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-starter-validation-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
    implementation("org.springframework.modulith:spring-modulith-starter-core")
    implementation("io.sentry:sentry-spring-boot-4-starter:$sentryVersion")
    implementation("io.github.openfeign.querydsl:querydsl-jpa:$querydslVersion") {
        // querydsl-core 가 리액티브 조회용으로 reactor-core 를 끌고 온다(확인: dependencyInsight). JPA 조회는 쓰지 않는다
        exclude(group = "io.projectreactor")
    }
    // 엔티티마다 Q 클래스(QAccountEntity 등)를 컴파일할 때 만든다. jakarta.persistence-api 는 이 jar 가 함께 가져온다
    annotationProcessor("io.github.openfeign.querydsl:querydsl-apt:$querydslVersion:jpa")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.modulith:spring-modulith-bom:${property("springModulithVersion")}")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // 테스트 JVM 마다 새 커서 키를 만든다. 키를 저장소에 두지 않는다(doFirst 라 테스트 캐시 입력이 바뀌지 않는다)
    doFirst {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        environment("POCKETBANK_CURSOR_KEY", Base64.getEncoder().encodeToString(key))
    }
    // 개발자가 .env 에 DSN 을 채워도 테스트의 500 이 실제 Sentry 로 가지 않게 한다. 환경변수가 .env(설정 파일)보다 우선한다
    environment("SENTRY_DSN", "")
    // 개발자 PC 가 KST 여도 테스트가 UTC 로 돌게
    jvmArgs("-Duser.timezone=UTC")
}

// Sentry SDK 는 JVM 에 하나뿐인 전역 상태다. Spring 컨텍스트가 뜰 때마다 그 설정으로 다시 초기화되고(빈 DSN 이면 닫힌다. 확인: Sentry.preInitConfigurations),
// 끝난 뒤에도 켜진 채 남아 같은 JVM 의 다른 테스트로 샌다(확인: SentryReportingTest 뒤에 돈 테스트에서 Sentry.isEnabled() 가 true)
// 그래서 @Tag("sentry") 테스트는 따로 모아 클래스마다 새 JVM 에서 돌린다. 실행 순서·컨텍스트 캐시와 상관없다
val sentryTest by tasks.registering(Test::class) {
    description = "Sentry 전역 상태를 쓰는 테스트를 클래스마다 새 JVM 에서 돌린다"
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    useJUnitPlatform { includeTags("sentry") }
    forkEvery = 1
    shouldRunAfter(tasks.test)
}

tasks.test {
    useJUnitPlatform { excludeTags("sentry") }
}

// 보고서는 두 테스트 작업의 결과를 합쳐 만든다. 테스트 작업에 finalizedBy 로 걸면 test 만 돌려도 sentryTest 가 따라 돈다
tasks.check {
    dependsOn(sentryTest, tasks.jacocoTestReport)
}

tasks.bootRun {
    jvmArgs("-Duser.timezone=UTC")
}

// main() 진입점: @SpringBootTest 는 main() 을 거치지 않고 앱을 띄워서 측정할 수 없다
// main() 에는 TimeZone.setDefault(UTC) 가 있지만, 테스트 JVM 은 jvmArgs("-Duser.timezone=UTC") 로 같은 효과를 얻는다
// (그래서 main() 의 시간대 설정을 지워도 테스트는 실패하지 않는다. 운영 실행에서만 의미가 있다)
// Q 클래스: QueryDSL 이 만든 코드라 커버리지에서 뺀다(@Generated 라 JaCoCo 가 알아서 빼지만 의도를 드러내려 적는다)
val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class", "com/pocketbank/**/Q*Entity.class")

// 보고서와 커버리지 검사가 같은 범위를 보게 한 곳에서 뺀다. 두 테스트 작업의 측정 결과를 합친다
tasks.withType<JacocoReportBase>().configureEach {
    classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
    executionData(tasks.test.get(), sentryTest.get())
}

tasks.jacocoTestReport {
    dependsOn(tasks.test, sentryTest)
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

spotless {
    java {
        importOrder()
        removeUnusedImports()
        formatAnnotations()
        palantirJavaFormat("2.85.0")
    }
}
