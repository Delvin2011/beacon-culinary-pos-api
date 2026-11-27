package com.optimumscs.pos.admin;

public class InvalidPinException extends RuntimeException {
    public InvalidPinException() {
        super("Invalid PIN.");
    }
}
