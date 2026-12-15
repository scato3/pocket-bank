import java.security.KeyPairGenerator
import java.security.SecureRandom
import java.util.Base64

// 채널계: 공개 REST API. 로그인(사용자·토큰은 채널계 DB), 요청을 검증하고 계정계·대외계에 넘긴다
plugins {
    id("pocketbank.spring-service")
}

val resilience4jVersion = "2.4.0"

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-database-postgresql")
    // 로그인한 사용자만 API 를 부른다. access token(JWT)을 발급하고 검증한다
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    runtimeOnly("org.postgresql:postgresql")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-flyway-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    // 내부 서비스 호출의 서킷 브레이커·동시 호출 상한. 설정은 application.yml 의 resilience4j
    implementation("io.github.resilience4j:resilience4j-spring-boot4:$resilience4jVersion")
    implementation("io.github.resilience4j:resilience4j-circuitbreaker:$resilience4jVersion")
    implementation("io.github.resilience4j:resilience4j-bulkhead:$resilience4jVersion")
    testImplementation("org.wiremock:wiremock-standalone:3.13.1")
}

tasks.withType<Test> {
    // 테스트는 모듈 폴더에서 돈다. 저장소 루트에서 돌면 개발자의 .env 를 설정으로 읽는다
    systemProperty("pocketbank.initdb", rootProject.file("docker/postgres/initdb").absolutePath)
    // 테스트 JVM 마다 새 커서 키·토큰 서명 키를 만든다. 키를 저장소에 두지 않는다
    doFirst {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        environment("POCKETBANK_CURSOR_KEY", Base64.getEncoder().encodeToString(key))
        val signingKey = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair().private
        environment("POCKETBANK_AUTH_SIGNING_KEY", Base64.getEncoder().encodeToString(signingKey.encoded))
    }
}

tasks.bootRun {
    workingDir = rootDir
}
