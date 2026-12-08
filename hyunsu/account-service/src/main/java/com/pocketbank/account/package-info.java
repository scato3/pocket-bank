/**
 * 계정계 (account) — 계좌 · 잔액 · 원장 · 보류. 돈의 "정답"을 가진 모듈.
 *
 * <ul>
 *   <li>다른 서비스(채널계 · 대외계)는 내부 HTTP API(account.api)로만 부른다. DB 를 직접 보지 않는다
 *   <li>api 는 정문인 AccountApi 만 쓴다. 하위 패키지(domain)를 직접 쓰면 ModularityTest 가 실패한다
 *   <li>누가 부르는지 모른다. 송금 건 같은 다른 서비스의 상태를 갖지 않는다
 * </ul>
 */
@ApplicationModule(displayName = "계정계 (account)")
package com.pocketbank.account;

import org.springframework.modulith.ApplicationModule;
