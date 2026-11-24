package com.pocketbank;

import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.noClasses;

import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.core.importer.ImportOption;
import org.junit.jupiter.api.Test;
import org.springframework.modulith.core.ApplicationModules;
import org.springframework.modulith.docs.Documenter;

// 계정계 · 채널계 · 대외계의 경계를 검증한다. DB · 스프링 컨텍스트 없이 컴파일된 클래스만 분석하므로 빠르다
class ModularityTest {

    // com.pocketbank 바로 아래 패키지(account, channel, external, health, shared)를 각각 하나의 모듈로 인식한다
    static final ApplicationModules modules = ApplicationModules.of(PocketBankApplication.class);

    @Test
    void 모듈은_서로의_내부를_쓰지_않고_순환_의존이_없다() {
        // 검사 내용 1) 다른 모듈의 하위 패키지(내부) 타입을 쓰면 실패
        //          2) 모듈끼리 서로 의존하는 순환(A → B → A)이 있으면 실패
        //          3) package-info 의 allowedDependencies 에 없는 모듈을 쓰면 실패
        // 안 하면: 채널계가 계정계 Repository 를 직접 불러 잔액을 바꾸는 코드가 리뷰 없이 들어온다
        modules.verify();
    }

    @Test
    void 계정계와_대외계는_다른_업무_모듈에_의존하지_않는다() {
        // 메인 코드만 분석한다 (테스트 코드는 제외)
        var classes = new ClassFileImporter()
                .withImportOption(ImportOption.Predefined.DO_NOT_INCLUDE_TESTS)
                .importPackages("com.pocketbank");

        // 계정계는 누가 자신을 부르는지 몰라야 한다. 계정계가 채널계를 알면, 채널계를 바꿀 때마다 돈 코드가 흔들린다
        noClasses()
                .that()
                .resideInAPackage("com.pocketbank.account..")
                .should()
                .dependOnClassesThat()
                .resideInAnyPackage("com.pocketbank.channel..", "com.pocketbank.external..")
                // allowEmptyShould 를 두지 않는다: 계정계 클래스가 이제 있으므로, 검사 대상이 0개가 되면(패키지 이름 오타 등) 실패해야 한다
                // 두면: 규칙이 아무것도 검사하지 않는데도 통과해서, 경계 검사가 꺼진 걸 모르게 된다
                .check(classes);

        // 대외계는 외부 통신만 한다. 대외계가 계정계를 직접 바꾸면, 외부 장애가 곧 잔액 장애가 된다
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
        // 검증 테스트가 아니다: 단언 없이 build/spring-modulith-docs 에 모듈 관계도(PlantUML)를 만들기만 한다
        // 테스트로 둔 이유: ./gradlew check 때마다 문서가 현재 구조로 다시 만들어진다
        new Documenter(modules).writeDocumentation();
    }
}
