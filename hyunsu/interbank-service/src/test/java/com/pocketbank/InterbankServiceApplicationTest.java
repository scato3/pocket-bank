package com.pocketbank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.Test;
import org.springframework.aop.support.AopUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.resttestclient.autoconfigure.AutoConfigureRestTestClient;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Import;
import org.springframework.test.web.servlet.client.RestTestClient;

// 대외계 database 에 Flyway·ddl-auto validate 까지 통과해 앱이 뜨는지 본다(계정 권한·스키마가 어긋나면 여기서 실패한다)
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
class InterbankServiceApplicationTest {

    @Autowired
    RestTestClient restTestClient;

    @Autowired
    ApplicationContext context;

    @Test
    void 앱이_뜨고_헬스_체크가_UP이다() {
        restTestClient
                .get()
                .uri("/api/health")
                .exchange()
                .expectStatus()
                .isOk()
                .expectBody()
                .jsonPath("$.data.status")
                .isEqualTo("UP");
    }

    // 자동 설정 순서가 어긋나면 DB 가 있어도 예약 작업 잠금이 조용히 꺼진다
    @Test
    void 예약_작업은_잠금_프록시를_거친다() {
        assertThat(context.getBeansOfType(LockProvider.class)).hasSize(1);
        assertThat(AopUtils.isAopProxy(context.getBean("interbankTransferRecoveryJob")))
                .isTrue();
        assertThat(AopUtils.isAopProxy(context.getBean("holdReconciliationJob")))
                .isTrue();
    }
}
