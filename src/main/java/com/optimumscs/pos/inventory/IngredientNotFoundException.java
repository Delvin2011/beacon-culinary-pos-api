package com.optimumscs.pos.inventory;

public class IngredientNotFoundException extends RuntimeException {
    public IngredientNotFoundException() {
        super("Ingredient not found.");
    }
}
