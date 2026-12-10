package com.pocketbank.notification;

// 메시지 자체가 잘못됐다(빠진 값·허용하지 않는 값)
class InvalidTransactionEventException extends RuntimeException {

    InvalidTransactionEventException(String message) {
        super(message);
    }
}
