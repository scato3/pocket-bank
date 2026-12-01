package com.pocketbank.shared;

import org.springframework.boot.jackson.autoconfigure.JsonMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import tools.jackson.databind.MapperFeature;
import tools.jackson.databind.cfg.CoercionAction;
import tools.jackson.databind.cfg.CoercionInputShape;
import tools.jackson.databind.type.LogicalType;

// 요청 JSON 의 값 타입을 바꿔 받지 않는다(레슨 10). 타입이 틀린 값은 형식 오류(400 INVALID_REQUEST)다
// Jackson 기본값은 문자열 "1000" 을 금액으로, 숫자 123 이나 true 를 예금주 이름 "123"·"true" 로 받아들였다(재현: AccountControllerTest)
// 클라이언트 버그(타입을 잘못 보냄)가 조용히 성공하면 원인을 찾기 어렵고, 금액은 특히 해석이 모호하면 받지 않는다
@Configuration(proxyBeanMethods = false)
class StrictJsonConfig {

    @Bean
    JsonMapperBuilderCustomizer strictScalarTypes() {
        return builder -> builder
                // 문자열 → 숫자·불리언, 숫자 → 불리언 같은 스칼라 변환을 막는다
                .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                // 숫자·불리언 → 문자열은 위 설정과 따로라 문자열 필드에 직접 막는다
                .withCoercionConfig(LogicalType.Textual, config -> config.setCoercion(
                                CoercionInputShape.Integer, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                        .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail));
    }
}
