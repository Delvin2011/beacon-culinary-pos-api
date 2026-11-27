package com.optimumscs.pos.inventory;

public class GrvNotFoundException extends RuntimeException {
    public GrvNotFoundException() {
        super("GRV not found.");
    }
}
