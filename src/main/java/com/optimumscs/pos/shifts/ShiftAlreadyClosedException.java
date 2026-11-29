package com.optimumscs.pos.shifts;

public class ShiftAlreadyClosedException extends RuntimeException {
    public ShiftAlreadyClosedException() {
        super("Shift is already closed.");
    }
}
