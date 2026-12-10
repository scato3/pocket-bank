// 세 서비스의 실행 jar 를 실제 프로세스로 띄워 서비스 사이(HTTP·DB 분리·장애 격리)를 본다. 운영 코드가 없다
plugins {
    id("pocketbank.java-conventions")
    id("io.spring.dependency-management")
}

dependencyManagement {
    imports {
        mavenBom(org.springframework.boot.gradle.plugin.SpringBootPlugin.BOM_COORDINATES)
    }
}

dependencies {
    testImplementation("org.junit.jupiter:junit-jupiter")
    testImplementation("org.assertj:assertj-core")
    testImplementation("com.jayway.jsonpath:json-path")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-kafka")
    testImplementation("org.awaitility:awaitility")
    testImplementation("org.wiremock:wiremock-standalone:3.13.1")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

val serviceJars = listOf("account-service", "interbank-service", "channel-service", "notification-service")

tasks.test {
    // 서비스 jar·DB 초기화 스크립트를 입력으로 둔다. 경로만 넘기면 Gradle 이 바뀐 줄 몰라 서비스 코드를 고쳐도 이 테스트를 건너뛴다
    serviceJars.forEach { inputs.files(project(":$it").tasks.named("bootJar")) }
    inputs.dir(rootProject.file("docker/postgres/initdb"))
    // 서비스 jar 와 같은 JDK 로 띄운다
    val launcher = javaToolchains.launcherFor { languageVersion = JavaLanguageVersion.of(25) }
    doFirst {
        systemProperty("pocketbank.java", launcher.get().executablePath.asFile.absolutePath)
        serviceJars.forEach { name ->
            val jar = project(":$name").tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar")
            systemProperty("pocketbank.jar.$name", jar.get().archiveFile.get().asFile.absolutePath)
        }
        systemProperty("pocketbank.initdb", rootProject.file("docker/postgres/initdb").absolutePath)
        systemProperty("pocketbank.logs", layout.buildDirectory.dir("service-logs").get().asFile.absolutePath)
    }
}
