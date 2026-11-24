plugins {
    java
    id("org.springframework.boot") version "4.1.2"
    id("io.spring.dependency-management") version "1.1.7"
    // 테스트 커버리지 측정 (Gradle 내장 플러그인이라 버전을 적지 않는다)
    jacoco
    // 코드 포맷 검사. check 단계에서 어긋나면 실패. 고치려면 ./gradlew spotlessApply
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

// Spring Modulith 버전 (Initializr가 Boot 4.1.2에 맞춰 고른 값)
extra["springModulithVersion"] = "2.1.1"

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
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    // 실제 포트로 API를 호출하는 테스트 클라이언트 (Spring Framework 7 RestTestClient)
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
    // 모듈(계정계·채널계·대외계) 경계를 선언하는 어노테이션(@ApplicationModule)과 런타임 지원
    implementation("org.springframework.modulith:spring-modulith-starter-core")
    // 모듈 경계를 테스트로 검증 (ApplicationModules.verify, ArchUnit 포함)
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

dependencyManagement {
    imports {
        // Modulith 관련 라이브러리 버전을 한 곳(BOM)에서 맞춘다
        mavenBom("org.springframework.modulith:spring-modulith-bom:${property("springModulithVersion")}")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
    // 테스트 JVM 시간대를 UTC로 고정. 개발자 PC가 KST여도 테스트 결과가 같게
    jvmArgs("-Duser.timezone=UTC")
    // 테스트가 끝나면 커버리지 리포트를 만든다
    finalizedBy(tasks.jacocoTestReport)
}

tasks.bootRun {
    // ./gradlew bootRun 으로 띄울 때도 JVM 시간대를 UTC로 고정
    jvmArgs("-Duser.timezone=UTC")
}

// main() 진입점: @SpringBootTest 는 main() 을 거치지 않고 앱을 띄워서 측정할 수 없다
// main() 에는 TimeZone.setDefault(UTC) 가 있지만, 테스트 JVM 은 jvmArgs("-Duser.timezone=UTC") 로 같은 효과를 얻는다
// (그래서 main() 의 시간대 설정을 지워도 테스트는 실패하지 않는다. 운영 실행에서만 의미가 있다)
val jacocoExcludes = listOf("com/pocketbank/PocketBankApplication.class")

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
                minimum = "0.80".toBigDecimal() // 라인 커버리지 80% 미만이면 빌드 실패
            }
        }
    }
}

tasks.check {
    // ./gradlew check (build 에 포함) 할 때 커버리지 기준도 검사한다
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
