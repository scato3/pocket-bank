package com.pocketbank.shared;

import org.apache.catalina.core.StandardHost;
import org.springframework.boot.tomcat.servlet.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

// Tomcat 호스트의 오류 본문 작성기를 JSON 으로 바꾼다(JsonErrorReportValve)
// 호스트는 이 클래스 이름으로 오류 밸브를 만든다(StandardHost.errorReportValveClass). 기본은 HTML 을 쓰는 ErrorReportValve 다
@Configuration(proxyBeanMethods = false)
class TomcatErrorPageConfig {

    @Bean
    WebServerFactoryCustomizer<TomcatServletWebServerFactory> jsonErrorReportValve() {
        return factory -> factory.addContextCustomizers(context -> {
            if (context.getParent() instanceof StandardHost host) {
                host.setErrorReportValveClass(JsonErrorReportValve.class.getName());
            }
        });
    }
}
