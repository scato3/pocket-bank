package com.pocketbank.shared;

import java.util.Map;
import org.springframework.boot.EnvironmentPostProcessor;
import org.springframework.boot.SpringApplication;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

// 모든 서비스에 Sentry 개인정보 설정을 강제한다. yml·환경변수(SENTRY_*)보다 앞에 두어 어느 서비스도 켜지 못한다
// 함정: Breadcrumb 를 켜면 요청 URI(계좌번호)가 쌓인다. 나머지 개인정보는 SentryEventScrubber 가 지운다
// traces-sample-rate 는 강제하지 못한다(주면 추적이 켜지고 트랜잭션은 beforeSend 를 지나지 않는다). 설정하지 않는다
class SentrySafetySettings implements EnvironmentPostProcessor {

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        environment
                .getPropertySources()
                .addFirst(new MapPropertySource(
                        "pocketbankSentrySafety",
                        Map.of("sentry.send-default-pii", "false", "sentry.max-breadcrumbs", "0")));
    }
}
