package com.cezar.orders.reporting;

class MalformedEventException extends RuntimeException {

    MalformedEventException(Throwable cause) {
        super("Event cannot be understood", cause);
    }
}
