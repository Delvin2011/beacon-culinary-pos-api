package com.optimumscs.pos.inventory;

public class PurchaseOrderNotFoundException extends RuntimeException {
    public PurchaseOrderNotFoundException() {
        super("Purchase order not found.");
    }
}
