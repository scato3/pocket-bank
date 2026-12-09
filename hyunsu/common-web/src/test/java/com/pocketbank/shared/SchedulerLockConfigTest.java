package com.pocketbank.shared;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import javax.sql.DataSource;
import net.javacrumbs.shedlock.core.LockProvider;
import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;

// 예약 작업 잠금은 DB 가 있는 서비스(계정계·대외계)에서만 켜진다. 채널계는 DB 가 없어 켜지면 뜨지 않는다
class SchedulerLockConfigTest {

    final ApplicationContextRunner runner =
            new ApplicationContextRunner().withConfiguration(AutoConfigurations.of(SchedulerLockConfig.class));

    @Test
    void DB가_있으면_잠금_제공자를_만든다() {
        runner.withBean(DataSource.class, () -> mock(DataSource.class))
                .run(context -> assertThat(context).hasSingleBean(LockProvider.class));
    }

    @Test
    void DB가_없으면_켜지지_않는다() {
        runner.run(context -> assertThat(context).hasNotFailed().doesNotHaveBean(LockProvider.class));
    }
}
