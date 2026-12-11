// 대외계: 타행 송금 흐름(송금 건·복구 작업)과 상대 은행 통신. 돈은 계정계 보류 API 로만 움직인다
plugins {
    id("pocketbank.spring-service")
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    // 정산 파일 대사. 작업 실행 기록(JobRepository)을 이 서비스 DB 에 둔다
    implementation("org.springframework.boot:spring-boot-starter-batch-jdbc")
    developmentOnly("org.springframework.boot:spring-boot-docker-compose")
    runtimeOnly("org.postgresql:postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    // 상대 은행·계정계 HTTP 를 흉내 낸다(지연·실패·끊김). standalone 은 Jetty 등을 감춰 Boot 의존성과 섞이지 않는다
    testImplementation("org.wiremock:wiremock-standalone:3.13.1")
}

// 테스트는 모듈 폴더에서 돈다. 저장소 루트에서 돌면 개발자의 .env 를 설정으로 읽는다
tasks.withType<Test> {
    systemProperty("pocketbank.initdb", rootProject.file("docker/postgres/initdb").absolutePath)
}

// bootRun 은 저장소 루트의 .env·compose.yaml 을 쓴다
tasks.bootRun {
    workingDir = rootDir
    // compose 가 띄우는 가짜 상대 은행이 이 jar 를 쓴다
    dependsOn(":fake-bank:bootJar")
}
