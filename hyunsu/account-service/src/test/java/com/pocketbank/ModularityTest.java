package com.pocketbank;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;

class ModularityTest {

    static final ApplicationModules modules = ApplicationModules.of(AccountServiceApplication.class);

    @Test
    void 모듈은_서로의_내부를_쓰지_않고_순환_의존이_없다() {
        modules.verify();
    }

    @Test
    void 모듈_구조를_문서로_남긴다() {
        // 단언 없음. check 때마다 build/spring-modulith-docs 의 모듈 관계도를 다시 만든다
        new Documenter(modules).writeDocumentation();
    }
}
