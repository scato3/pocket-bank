/**
 * 채널계 (channel) — 고객 접점. 앱·웹이 호출하는 공개 REST API, 요청 검증, 거래 내역 커서 암호화.
 *
 * <ul>
 *   <li>자기 DB 에는 로그인 사용자와 refresh token 만 둔다. 돈의 변경과 조회는 계정계, 타행 송금은 대외계 내부 API 에 HTTP 로 요청한다
 *   <li>멱등키는 받은 그대로 넘긴다. 같은 키로 다시 보내면 받는 서비스가 첫 결과를 돌려준다
 * </ul>
 */
@ApplicationModule(displayName = "채널계 (channel)")
package com.pocketbank.channel;

import org.springframework.modulith.ApplicationModule;
