package com.pocketbank;

import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.context.annotation.Bean;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.utility.DockerImageName;

// 테스트용 PostgreSQL 을 도커로 띄운다. H2 를 쓰지 않는 이유: 락·격리 수준 동작이 실제 DB 와 달라서
// 동시성 버그가 테스트에서 안 보인다
@TestConfiguration(proxyBeanMethods = false)
public class TestcontainersConfiguration {

    @Bean
    @ServiceConnection // 컨테이너의 임의 포트·계정을 읽어 DataSource 에 자동 연결. 접속 설정을 손으로 적지 않는다
    PostgreSQLContainer postgresContainer() {
        // compose.yaml 과 같은 이미지: 로컬 실행과 테스트가 같은 DB 버전에서 돈다
        return new PostgreSQLContainer(DockerImageName.parse("postgres:18-alpine"));
    }
}
