// 서비스들이 함께 쓰는 웹 공통부: 응답 모양·오류 코드·예외 처리·추적 ID·Sentry. 서비스 간 요청·응답 타입은 두지 않는다
plugins {
    `java-library`
    `java-test-fixtures`
    id("pocketbank.java-conventions")
    id("io.spring.dependency-management")
}

// 나온 지 2주가 넘은 안정판을 고른다
val sentryVersion = "8.64.0"
val shedlockVersion = "7.12.0"

dependencyManagement {
    imports {
        mavenBom(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES)
    }
}

dependencies {
    api("org.springframework.boot:spring-boot-starter-webmvc")
    api("org.springframework.boot:spring-boot-starter-validation")
    api("io.sentry:sentry-spring-boot-4-starter:$sentryVersion")
    // 락 충돌·DB 시간 초과 예외 타입만 쓴다. DB 가 없는 서비스에도 있어도 되는 작은 jar 다
    implementation("org.springframework:spring-tx")
    // 예약 작업 잠금. 잠금 설정(SchedulerLockConfig)은 DB 가 있는 서비스에서만 켜진다
    api("net.javacrumbs.shedlock:shedlock-spring:$shedlockVersion")
    implementation("net.javacrumbs.shedlock:shedlock-provider-jdbc-template:$shedlockVersion")
    // Kafka 를 쓰는 서비스에서만 켜지는 로그 설정(KafkaLogSafetyConfig)
    compileOnly("org.springframework.boot:spring-boot-kafka")
    testFixturesImplementation("org.assertj:assertj-core")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
    testImplementation("org.awaitility:awaitility")
    testImplementation("org.wiremock:wiremock-standalone:3.13.1")
    testImplementation("org.springframework.boot:spring-boot-kafka")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}
