import java.security.SecureRandom
import java.util.Base64

// 채널계: 공개 REST API. 요청을 검증하고 계정계·대외계에 넘긴다. DB 가 없다
plugins {
    id("pocketbank.spring-service")
}

val resilience4jVersion = "2.4.0"

dependencies {
    // 내부 서비스 호출의 서킷 브레이커·동시 호출 상한. 설정은 application.yml 의 resilience4j
    implementation("io.github.resilience4j:resilience4j-spring-boot4:$resilience4jVersion")
    implementation("io.github.resilience4j:resilience4j-circuitbreaker:$resilience4jVersion")
    implementation("io.github.resilience4j:resilience4j-bulkhead:$resilience4jVersion")
    testImplementation("org.wiremock:wiremock-standalone:3.13.1")
}

tasks.withType<Test> {
    // 테스트 JVM 마다 새 커서 키를 만든다. 키를 저장소에 두지 않는다
    doFirst {
        val key = ByteArray(32).also { SecureRandom().nextBytes(it) }
        environment("POCKETBANK_CURSOR_KEY", Base64.getEncoder().encodeToString(key))
    }
}

tasks.bootRun {
    workingDir = rootDir
}
