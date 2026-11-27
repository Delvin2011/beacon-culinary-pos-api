package com.optimumscs.pos.inventory;

public class StockRequestNotFoundException extends RuntimeException {
    public StockRequestNotFoundException() {
        super("Stock request not found.");
    }
}
