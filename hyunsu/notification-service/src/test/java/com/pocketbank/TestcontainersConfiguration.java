package com.pocketbank;

import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

// 로컬 compose 와 같은 초기화 스크립트로 알림 database·계정을 만들고, 앱은 앱 계정·Flyway 는 소유자로 접속한다
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    private static final String OWNER_PASSWORD = UUID.randomUUID().toString();
    private static final String APP_PASSWORD = UUID.randomUUID().toString();

    // JVM 에 하나만 띄운다. 빈으로 두지 않는 이유는 계정계 TestcontainersConfiguration 과 같다(컨텍스트가 닫힐 때 멈춘다)
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            .withEnv("TZ", "UTC")
            .withEnv("PGTZ", "UTC")
            .withEnv("POSTGRES_APP_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_INTERBANK_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_INTERBANK_APP_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_NOTIFICATION_PASSWORD", OWNER_PASSWORD)
            .withEnv("POSTGRES_NOTIFICATION_APP_PASSWORD", APP_PASSWORD)
            .withEnv("POSTGRES_CHANNEL_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_CHANNEL_APP_PASSWORD", UUID.randomUUID().toString())
            .withCopyFileToContainer(
                    MountableFile.forHostPath(System.getProperty("pocketbank.initdb"), 0755),
                    "/docker-entrypoint-initdb.d");

    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.0"));

    static {
        POSTGRES.start();
        KAFKA.start();
    }

    public static String kafkaBootstrapServers() {
        return KAFKA.getBootstrapServers();
    }

    // 앱 계정에 없는 권한(테이블 잠금)이 필요한 테스트용 소유자 접속
    public static DataSource ownerDataSource() {
        return new DriverManagerDataSource(
                "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getFirstMappedPort()
                        + "/pocketbank_notification",
                "pocketbank_notification",
                OWNER_PASSWORD);
    }

    @Bean
    DynamicPropertyRegistrar containerProperties() {
        return registry -> {
            String url = "jdbc:postgresql://" + POSTGRES.getHost() + ":" + POSTGRES.getFirstMappedPort()
                    + "/pocketbank_notification";
            registry.add("spring.datasource.url", () -> url);
            registry.add("spring.datasource.username", () -> "pocketbank_notification_app");
            registry.add("spring.datasource.password", () -> APP_PASSWORD);
            registry.add("spring.flyway.user", () -> "pocketbank_notification");
            registry.add("spring.flyway.password", () -> OWNER_PASSWORD);
            registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
        };
    }
}
