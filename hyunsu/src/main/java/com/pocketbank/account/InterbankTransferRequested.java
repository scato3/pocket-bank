package com.pocketbank.account;

// 타행 송금 요청(보류)의 결과. created 는 이 호출이 송금 건을 새로 만들었는지다
// 함정: 상대 은행에는 created 인 호출만 보낸다. 같은 키로 다시 온 PENDING 은 이미 보냈을 수 있어, 다시 보내다 연결이 실패해
// 실패로 닫으면 상대가 입금한 돈의 보류가 풀린다. 그 송금은 조회로 닫는다
public record InterbankTransferRequested(InterbankTransferResult transfer, boolean created) {}
