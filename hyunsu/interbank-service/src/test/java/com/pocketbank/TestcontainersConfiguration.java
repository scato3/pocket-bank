package com.pocketbank;

import java.util.UUID;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

// 로컬 compose 와 같은 초기화 스크립트로 대외계 database·계정을 만들고, 앱은 앱 계정·Flyway 는 소유자로 접속한다
// 계정계 테스트와 컨테이너를 나눠 쓰지 않는다(서비스마다 자기 DB 만 안다)
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    static final String DATABASE = "pocketbank_interbank";
    static final String APP_USER = "pocketbank_interbank_app";
    // 계정계 앱 계정. 이 계정이 대외계 DB 에 들어오지 못하는지 본다
    static final String ACCOUNT_APP_USER = "pocketbank_app";

    private static final String OWNER_PASSWORD = UUID.randomUUID().toString();
    private static final String APP_PASSWORD = UUID.randomUUID().toString();
    private static final String ACCOUNT_APP_PASSWORD = UUID.randomUUID().toString();

    // static 하나로 공유한다. 컨텍스트 하나가 닫히면 컨테이너도 멈추므로 @DirtiesContext 금지
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            .withEnv("TZ", "UTC")
            .withEnv("PGTZ", "UTC")
            .withEnv("POSTGRES_APP_PASSWORD", ACCOUNT_APP_PASSWORD)
            .withEnv("POSTGRES_INTERBANK_PASSWORD", OWNER_PASSWORD)
            .withEnv("POSTGRES_INTERBANK_APP_PASSWORD", APP_PASSWORD)
            .withCopyFileToContainer(
                    MountableFile.forHostPath(System.getProperty("pocketbank.initdb"), 0755),
                    "/docker-entrypoint-initdb.d");

    @Bean
    PostgreSQLContainer postgresContainer() {
        return POSTGRES;
    }

    @Bean
    DynamicPropertyRegistrar databaseProperties(PostgreSQLContainer postgres) {
        return registry -> {
            registry.add("spring.datasource.url", () -> jdbcUrl(DATABASE));
            registry.add("spring.datasource.username", () -> APP_USER);
            registry.add("spring.datasource.password", () -> APP_PASSWORD);
            registry.add("spring.flyway.user", () -> "pocketbank_interbank");
            registry.add("spring.flyway.password", () -> OWNER_PASSWORD);
        };
    }

    static String jdbcUrl(String database) {
        return "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getFirstMappedPort() + "/" + database;
    }

    static String appPassword() {
        return APP_PASSWORD;
    }

    static String accountAppPassword() {
        return ACCOUNT_APP_PASSWORD;
    }
}
