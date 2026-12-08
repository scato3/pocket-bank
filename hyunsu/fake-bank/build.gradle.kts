// 로컬에서 타행 송금을 끝까지 돌려 보는 가짜 상대 은행. 운영 코드가 아니다
plugins {
    java
    id("org.springframework.boot")
    id("io.spring.dependency-management")
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test> {
    useJUnitPlatform()
}

// compose 가 이 이름으로 jar 를 찾는다
tasks.bootJar {
    archiveFileName = "fake-bank.jar"
}
