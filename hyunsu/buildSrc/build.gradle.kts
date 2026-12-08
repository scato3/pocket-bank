// 서비스마다 같은 빌드 설정(Java 25·포맷·커버리지·테스트 JVM)을 컨벤션 플러그인 한 곳에 둔다
plugins {
    `kotlin-dsl`
}

repositories {
    gradlePluginPortal()
    mavenCentral()
}

dependencies {
    implementation("org.springframework.boot:spring-boot-gradle-plugin:4.1.2")
    implementation("io.spring.gradle:dependency-management-plugin:1.1.7")
    implementation("com.diffplug.spotless:spotless-plugin-gradle:8.11.0")
}
