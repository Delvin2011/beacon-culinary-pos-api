package com.optimumscs.pos.menu;

public class DailyPlanItemNotFoundException extends RuntimeException {
    public DailyPlanItemNotFoundException() {
        super("Daily plan item not found.");
    }
}
