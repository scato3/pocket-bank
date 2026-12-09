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

// 실제 앱 구성에서 예약 작업 잠금이 켜지는지 본다. 자동 설정 순서가 어긋나면 DB 가 있어도 조용히 꺼진다
// 컨텍스트를 AccountControllerTest 와 같은 구성으로 두어 다시 띄우지 않는다
@SpringBootTest(webEnvironment = RANDOM_PORT)
@Import(TestcontainersConfiguration.class)
@AutoConfigureRestTestClient
class SchedulerLockWiringTest {

    @Autowired
    ApplicationContext context;

    @Test
    void 예약_작업은_잠금_프록시를_거친다() {
        assertThat(context.getBeansOfType(LockProvider.class)).hasSize(1);
        assertThat(AopUtils.isAopProxy(context.getBean("businessDaySwitchJob"))).isTrue();
        assertThat(AopUtils.isAopProxy(context.getBean("reconciliationJob"))).isTrue();
    }
}
