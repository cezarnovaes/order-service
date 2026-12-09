package com.cezar.orders.messaging;

/** Thrown by a consumer for a message that no retry can fix. */
public class MalformedEventException extends RuntimeException {

    public MalformedEventException(Throwable cause) {
        super("Event cannot be understood", cause);
    }
}
