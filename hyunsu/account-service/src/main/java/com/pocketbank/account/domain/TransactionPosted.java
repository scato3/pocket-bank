package com.pocketbank.account.domain;

import java.util.UUID;

// 원장에 거래(전표) 하나가 들어갔다. 트랜잭션 안에서 나는 앱 내부 이벤트다
record TransactionPosted(UUID transactionId) {}
