// 알림 서비스(notification-service). 설명은 com.pocketbank.notification 의 package-info
plugins {
    id("pocketbank.spring-service")
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    runtimeOnly("org.postgresql:postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-kafka")
}

// 테스트는 모듈 폴더에서 돈다. 저장소 루트에서 돌면 개발자의 .env 를 설정으로 읽는다
tasks.withType<Test> {
    systemProperty("pocketbank.initdb", rootProject.file("docker/postgres/initdb").absolutePath)
}

// bootRun 은 저장소 루트의 .env 를 쓴다
tasks.bootRun {
    workingDir = rootDir
}
