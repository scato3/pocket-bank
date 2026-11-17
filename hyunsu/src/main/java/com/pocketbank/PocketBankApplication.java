package com.pocketbank;

import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication // 이 패키지(com.pocketbank) 아래의 빈을 자동으로 찾아 등록한다
public class PocketBankApplication {

    public static void main(String[] args) {
        // JVM 기본 시간대를 UTC 로 고정한다.
        // 안 하면 서버 OS 시간대(한국 서버면 KST)를 따라가서, LocalDateTime.now() 값이 서버마다 9시간씩 달라진다
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(PocketBankApplication.class, args);
    }
}
