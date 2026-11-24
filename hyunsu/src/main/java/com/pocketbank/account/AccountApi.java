package com.pocketbank.account;

import com.pocketbank.account.domain.AccountService;
import org.springframework.stereotype.Component;

// 계정계의 정문
// 트랜잭션 경계는 서비스 메서드가 갖고 여기서는 전달만 한다. 여기에 클래스 단위 readOnly 를 걸면
// open 이 읽기 전용 트랜잭션에 합류해 nextval 이 실패한다 (AccountApiTest 가 확인)
@Component
public class AccountApi {

    private final AccountService accountService;

    AccountApi(AccountService accountService) {
        this.accountService = accountService;
    }

    public AccountResult open(String ownerName) {
        return accountService.open(ownerName);
    }
}
