package com.pocketbank;

import org.springframework.boot.SpringApplication;

public class TestPocketBankApplication {

    public static void main(String[] args) {
        SpringApplication.from(PocketBankApplication::main)
                .with(TestcontainersConfiguration.class)
                .run(args);
    }
}
