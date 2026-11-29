package com.optimumscs.pos.menu;

public class ComponentCatalogNotFoundException extends RuntimeException {
    public ComponentCatalogNotFoundException() {
        super("Component catalog entry not found.");
    }
}
