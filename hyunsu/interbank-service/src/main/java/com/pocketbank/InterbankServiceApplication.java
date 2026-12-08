package com.pocketbank;

import java.util.TimeZone;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class InterbankServiceApplication {

    public static void main(String[] args) {
        // 서버 OS 시간대(KST 등)를 따르지 않게 UTC 로 고정한다
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        SpringApplication.run(InterbankServiceApplication.class, args);
    }
}
