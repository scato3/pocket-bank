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

extra["springModulithVersion"] = "2.1.1"

// 원조 com.querydsl 대신 관리가 이어지는 OpenFeign 포크. 실행 시 Hibernate 는 Boot 버전을 쓴다
val querydslVersion = "7.7"

// 나온 지 2주가 넘은 안정판을 고른다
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
        // querydsl-core 가 끌고 오는 reactor-core 는 쓰지 않는다
        exclude(group = "io.projectreactor")
    }
    annotationProcessor("io.github.openfeign.querydsl:querydsl-apt:$querydslVersion:jpa")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testImplementation("org.awaitility:awaitility")
    // 상대 은행 HTTP 를 흉내 낸다(지연·실패·끊김). standalone 은 Jetty 등을 감춰 Boot 의존성과 섞이지 않는다
    testImplementation("org.wiremock:wiremock-standalone:3.13.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.modulith:spring-modulith-bom:${property("springModulithVersion")}")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // 테스트 JVM 마다 새 커서 키를 만든다. 키를 저장소에 두지 않는다
    doFirst {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        environment("POCKETBANK_CURSOR_KEY", Base64.getEncoder().encodeToString(key))
    }
    // .env 에 DSN 이 있어도 테스트 오류가 실제 Sentry 로 가지 않게 한다(환경변수가 .env 보다 우선한다)
    environment("SENTRY_DSN", "")
    jvmArgs("-Duser.timezone=UTC")
    finalizedBy(tasks.jacocoTestReport)
}

tasks.bootRun {
    jvmArgs("-Duser.timezone=UTC")
    // compose 가 띄우는 가짜 상대 은행이 이 jar 를 쓴다
    dependsOn(":fake-bank:bootJar")
}

// main() 은 @SpringBootTest 가 거치지 않아 측정할 수 없고, Q 클래스는 생성 코드라 커버리지에서 뺀다
val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class", "com/pocketbank/**/Q*Entity.class")

tasks.withType<JacocoReportBase>().configureEach {
    classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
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

spotless {
    java {
        importOrder()
        removeUnusedImports()
        formatAnnotations()
        palantirJavaFormat("2.85.0")
    }
}
