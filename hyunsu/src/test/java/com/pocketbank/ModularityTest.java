package com.pocketbank;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;

class ModularityTest {

    static final ApplicationModules modules = ApplicationModules.of(PocketBankApplication.class);

    @Test
    void 모듈은_서로의_내부를_쓰지_않고_순환_의존이_없다() {
        // package-info 의 allowedDependencies 밖 의존도 잡는다
        // 없으면 채널계가 계정계 Repository 를 직접 불러 잔액을 바꾸는 코드가 리뷰 없이 들어온다
        modules.verify();
    }

    @Test
    void 계정계와_대외계는_다른_업무_모듈에_의존하지_않는다() {
        var classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.pocketbank");

        // 계정계가 채널계를 알면 채널계를 바꿀 때마다 돈 코드가 흔들린다
        noClasses()
                .that()
                .resideInAPackage("com.pocketbank.account..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("com.pocketbank.channel..", "com.pocketbank.external..")
                // allowEmptyShould 를 두지 않는다: 패키지 이름 오타로 검사 대상이 0개가 되면 실패해야 한다
                .check(classes);

        // 대외계가 계정계를 직접 바꾸면 외부 장애가 곧 잔액 장애가 된다
        noClasses()
                .that()
                .resideInAPackage("com.pocketbank.external..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("com.pocketbank.account..", "com.pocketbank.channel..")
                .allowEmptyShould(true) // 대외계 클래스는 아직 없다(13번 레슨부터). 첫 클래스가 생기면 이 줄을 지운다
                .check(classes);
    }

    @Test
    void 모듈_구조를_문서로_남긴다() {
        // 단언 없음. ./gradlew check 때마다 build/spring-modulith-docs 의 모듈 관계도를 현재 구조로 다시 만든다
        new Documenter(modules).writeDocumentation();
    }
}
