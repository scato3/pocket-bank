// 계정계: 계좌·원장·보류·멱등 기록·영업일·마감·대사. 돈의 정답을 가진 서비스
plugins {
    id("pocketbank.spring-service")
}

// 원조 com.querydsl 대신 관리가 이어지는 OpenFeign 포크. 실행 시 Hibernate 는 Boot 버전을 쓴다
val querydslVersion = "7.7"

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    // 거래 이벤트(알림)를 Kafka 로 보낸다
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("org.flywaydb:flyway-database-postgresql")
    // 계좌 락(AccountLocks)
    implementation("org.redisson:redisson:4.8.0")
    developmentOnly("org.springframework.boot:spring-boot-docker-compose")
    runtimeOnly("org.postgresql:postgresql")
    implementation("io.github.openfeign.querydsl:querydsl-jpa:$querydslVersion") {
        // querydsl-core 가 끌고 오는 reactor-core 는 쓰지 않는다
        exclude(group = "io.projectreactor")
    }
    annotationProcessor("io.github.openfeign.querydsl:querydsl-apt:$querydslVersion:jpa")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-kafka")
    // 알림 서비스 HTTP(받은 거래 조회)를 흉내 낸다
    testImplementation("org.wiremock:wiremock-standalone:3.13.1")
}

// 테스트는 모듈 폴더에서 돈다. 저장소 루트에서 돌면 개발자의 .env 를 설정으로 읽는다
tasks.withType<Test> {
    systemProperty("pocketbank.initdb", rootProject.file("docker/postgres/initdb").absolutePath)
}

// bootRun 은 저장소 루트의 .env·compose.yaml 을 쓴다
tasks.bootRun {
    workingDir = rootDir
}
