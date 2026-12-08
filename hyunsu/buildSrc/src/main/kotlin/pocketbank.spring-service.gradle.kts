// 서비스 하나(실행 jar). common-web 과 Spring Modulith 를 함께 쓴다
plugins {
    id("pocketbank.java-conventions")
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

dependencyManagement {
    imports {
        mavenBom("org.springframework.modulith:spring-modulith-bom:2.1.1")
    }
}

dependencies {
    implementation(project(":common-web"))
    implementation("org.springframework.modulith:spring-modulith-starter-core")
    testImplementation(testFixtures(project(":common-web")))
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-resttestclient")
    testImplementation("org.springframework.modulith:spring-modulith-starter-test")
    testImplementation("org.awaitility:awaitility")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.bootRun {
    jvmArgs("-Duser.timezone=UTC")
}

// compose 와 시스템 테스트가 이 이름으로 jar 를 찾는다
tasks.bootJar {
    archiveFileName = "${project.name}.jar"
}

// main() 은 @SpringBootTest 가 거치지 않아 측정할 수 없고, Q 클래스는 생성 코드라 커버리지에서 뺀다
val jacocoExcludes = listOf("com/pocketbank/*Application.class", "com/pocketbank/**/Q*Entity.class")

tasks.withType<JacocoReportBase>().configureEach {
    classDirectories.setFrom(classDirectories.files.map { fileTree(it) { exclude(jacocoExcludes) } })
}
