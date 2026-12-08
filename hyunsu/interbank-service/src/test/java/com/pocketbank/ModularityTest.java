package com.pocketbank;

import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;

class ModularityTest {

    static final ApplicationModules modules = ApplicationModules.of(InterbankServiceApplication.class);

    @Test
    void 모듈은_서로의_내부를_쓰지_않고_순환_의존이_없다() {
        // 대외계(external)는 송금(transfer)을 모른다. 송금만 대외계를 부른다
        modules.verify();
    }

    @Test
    void 모듈_구조를_문서로_남긴다() {
        new Documenter(modules).writeDocumentation();
    }
}
