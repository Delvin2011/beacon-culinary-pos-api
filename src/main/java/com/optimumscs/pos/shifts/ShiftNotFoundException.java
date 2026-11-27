package com.optimumscs.pos.shifts;

public class ShiftNotFoundException extends RuntimeException {
    public ShiftNotFoundException() {
        super("Shift not found.");
    }
}
