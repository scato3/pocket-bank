package com.pocketbank;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;

class ModularityTest {

    @Test
    void 모듈은_서로의_내부를_쓰지_않고_순환_의존이_없다() {
        ApplicationModules.of(NotificationServiceApplication.class).verify();
    }
}
