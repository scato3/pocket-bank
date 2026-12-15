package com.pocketbank;

import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.DynamicPropertyRegistrar;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;

// H2 를 쓰지 않는다: 락·격리 수준 동작이 달라 동시성 버그가 테스트에서 안 보인다
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    // 제약 테스트는 소유자로 접속한다. 앱 계정은 권한(42501)에서 먼저 막혀 제약까지 가지 않는다
    public static final String CONNECT_AS_OWNER = "pocketbank.test.connect-as-owner=true";

    public static final String APP_USER = "pocketbank_app";
    // 비밀번호는 저장소에 두지 않고 테스트 JVM 마다 새로 만든다
    private static final String APP_PASSWORD = UUID.randomUUID().toString();

    // JVM 에 하나만 띄워 모든 테스트 컨텍스트가 같이 쓴다. 실제로 커밋한 테스트는 데이터를 직접 지운다
    // 함정: 컨테이너를 빈(@Bean)으로 두지 않는다. 빈이면 그 컨텍스트가 닫힐 때(테스트 컨텍스트 캐시에서 밀려날 때 포함)
    // 컨테이너도 멈춰 뒤의 모든 테스트가 DB 를 잃는다. JVM 이 끝나면 Testcontainers 가 정리한다
    static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"))
            // TZ 는 initdb 때 DB timezone 이 된다. 없으면 now()::date 같은 SQL 결과가 이미지 기본값에 달린다
            .withEnv("TZ", "UTC")
            // PGTZ 는 psql 같은 libpq 만 읽는다. JDBC 는 JVM user.timezone 을 쓴다
            .withEnv("PGTZ", "UTC")
            .withEnv("POSTGRES_APP_PASSWORD", APP_PASSWORD)
            // 로컬 compose 와 같은 초기화 스크립트를 모두 돌린다(다른 서비스 database 도 생긴다. 계정계 테스트는 쓰지 않는다)
            .withEnv("POSTGRES_INTERBANK_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_INTERBANK_APP_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_NOTIFICATION_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_NOTIFICATION_APP_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_CHANNEL_PASSWORD", UUID.randomUUID().toString())
            .withEnv("POSTGRES_CHANNEL_APP_PASSWORD", UUID.randomUUID().toString())
            .withCopyFileToContainer(
                    MountableFile.forHostPath(System.getProperty("pocketbank.initdb"), 0755),
                    "/docker-entrypoint-initdb.d");

    public static String appPassword() {
        return APP_PASSWORD;
    }

    public static String jdbcUrl() {
        return POSTGRES.getJdbcUrl();
    }

    // 앱 계정에 권한이 없는 테스트 정리(원장 삭제)용 소유자 접속
    public static DataSource ownerDataSource() {
        return new DriverManagerDataSource(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
    }

    // 거래 이벤트를 받는 브로커
    static final KafkaContainer KAFKA = new KafkaContainer(DockerImageName.parse("apache/kafka:4.2.0"));

    static final GenericContainer<?> REDIS =
            new GenericContainer<>(DockerImageName.parse("redis:8.6-alpine")).withExposedPorts(6379);

    static {
        POSTGRES.start();
        KAFKA.start();
        REDIS.start();
    }

    public static String redisAddress() {
        return "redis://" + REDIS.getHost() + ":" + REDIS.getMappedPort(6379);
    }

    public static String kafkaBootstrapServers() {
        return KAFKA.getBootstrapServers();
    }

    // 운영처럼 앱은 권한이 좁은 계정, Flyway 는 소유자로 접속한다. @ServiceConnection 은 둘을 나누지 못한다
    @Bean
    DynamicPropertyRegistrar containerProperties(Environment environment) {
        boolean asOwner = environment.getProperty("pocketbank.test.connect-as-owner", Boolean.class, false);
        return registry -> {
            registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
            registry.add("spring.datasource.username", () -> asOwner ? POSTGRES.getUsername() : APP_USER);
            registry.add("spring.datasource.password", () -> asOwner ? POSTGRES.getPassword() : APP_PASSWORD);
            registry.add("spring.flyway.user", POSTGRES::getUsername);
            registry.add("spring.flyway.password", POSTGRES::getPassword);
            registry.add("spring.kafka.bootstrap-servers", KAFKA::getBootstrapServers);
            registry.add("pocketbank.account-lock.redis-address", TestcontainersConfiguration::redisAddress);
        };
    }
}
