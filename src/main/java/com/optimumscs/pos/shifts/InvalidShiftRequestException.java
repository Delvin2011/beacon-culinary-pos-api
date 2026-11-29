package com.optimumscs.pos.shifts;

public class InvalidShiftRequestException extends RuntimeException {
    public InvalidShiftRequestException(String message) {
        super(message);
    }
}