package com.optimumscs.pos.imports;

import com.optimumscs.pos.inventory.Ingredient;
import com.optimumscs.pos.inventory.IngredientRepository;
import com.optimumscs.pos.inventory.Recipe;
import com.optimumscs.pos.inventory.RecipeLineRequest;
import com.optimumscs.pos.inventory.RecipeRepository;
import com.optimumscs.pos.inventory.RecipeService;
import com.optimumscs.pos.inventory.UpdateRecipeRequest;
import com.optimumscs.pos.menu.ComponentCatalog;
import com.optimumscs.pos.menu.ComponentCatalogRepository;
import com.optimumscs.pos.menu.ComponentCatalogService;
import com.optimumscs.pos.menu.CreateComponentCatalogRequest;
import com.optimumscs.pos.menu.MealCatalog;
import com.optimumscs.pos.menu.MealCatalogRepository;
import com.optimumscs.pos.menu.MealCatalogService;
import com.optimumscs.pos.menu.UpdateMealCatalogRequest;
import jakarta.validation.Validator;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * T3-4: recipes (the owner's Costings and recipes sheet), one row per ingredient of a menu item: PLU ITEM, INGREDIENT,
 * QUANTITY (in the stock item's unit, for one portion), UNIT ON MASTERFILE (optional; checked against the stock
 * item's unit), DTAB (optional; only to tell apart items of the same name in different departments).
 *
 * <p>The system keeps a recipe on a component, written for a batch. A menu item's recipe is kept on a component of
 * the item's name (created through ComponentCatalogService when missing, extra price 0) with a batch of 1 portion,
 * linked to the item through MealCatalogService alongside its other components; its lines are replaced through
 * RecipeService, as the recipe screen does. A light meal then deducts these ingredients when sold. The menu item and
 * every stock item must exist already (import them first). A component of that name whose recipe is for a batch of
 * more than one portion is refused: it is someone's batch recipe, changed on the recipe screen. Counts are per
 * recipe (per menu item), not per row.
 */
@Component
class RecipeImporter implements Importer {
    /** component_catalog.name is NVARCHAR(50); the component screen has no rule for it. */
    private static final int COMPONENT_NAME_MAX = 50;
    private static final Map<String, String> COLUMNS = ImportErrors.columns(
            "name", "PLU ITEM", "batchSize", "PLU ITEM", "quantity", "QUANTITY");

    private final RecipeService recipes;
    private final RecipeRepository recipeRepository;
    private final ComponentCatalogService components;
    private final ComponentCatalogRepository componentRepository;
    private final MealCatalogService meals;
    private final MealCatalogRepository mealRepository;
    private final IngredientRepository ingredientRepository;
    private final Validator validator;

    RecipeImporter(RecipeService recipes, RecipeRepository recipeRepository, ComponentCatalogService components,
                   ComponentCatalogRepository componentRepository, MealCatalogService meals,
                   MealCatalogRepository mealRepository, IngredientRepository ingredientRepository, Validator validator) {
        this.recipes = recipes;
        this.recipeRepository = recipeRepository;
        this.components = components;
        this.componentRepository = componentRepository;
        this.meals = meals;
        this.mealRepository = mealRepository;
        this.ingredientRepository = ingredientRepository;
        this.validator = validator;
    }

    @Override
    public String type() {
        return "recipes";
    }

    @Override
    public List<List<String>> template() {
        return List.of(List.of("PLU ITEM", "INGREDIENT", "QUANTITY", "UNIT ON MASTERFILE"),
                List.of("Toasted cheese", "Bread", "2", "EACH"),
                List.of("Toasted cheese", "Cheddar", "0.040", "KG"));
    }

    /** One menu item's lines from the file, with the row each came from. */
    private static final class Group {
        final MealCatalog meal;
        final int firstRow;
        final Map<Long, BigDecimal> lines = new LinkedHashMap<>();

        Group(MealCatalog meal, int firstRow) {
            this.meal = meal;
            this.firstRow = firstRow;
        }
    }

    @Override
    public void run(CsvFile file, ImportResult result, boolean apply) {
        var item = file.column("PLU ITEM", "ITEM");
        var ingredient = file.column("INGREDIENT", "STOCK ITEM");
        var quantity = file.column("QUANTITY", "QTY");
        var unit = file.column("UNIT ON MASTERFILE", "UNIT");
        var department = file.column("DTAB", "DEPARTMENT");
        if (item == null || ingredient == null || quantity == null) {
            result.error(null, "The file needs PLU ITEM, INGREDIENT and QUANTITY columns.");
            return;
        }
        var mealsByName = mealRepository.findAllWithComponentsBy().stream()
                .collect(Collectors.groupingBy(m -> key(m.getName()), HashMap::new, Collectors.toList()));
        var ingredientsByName = ingredientRepository.findAll().stream()
                .collect(Collectors.groupingBy(i -> key(i.getName()), HashMap::new, Collectors.toList()));

        // Pass 1: every row on its own; the good ones grouped by menu item.
        var groups = new LinkedHashMap<Long, Group>();
        for (var row : file.rows()) {
            result.attempt(row.number(), COLUMNS, () -> {
                var itemName = ImportCells.required(row.cell(item), "PLU ITEM");
                var ingredientName = ImportCells.required(row.cell(ingredient), "INGREDIENT");
                var amount = ImportCells.number(row.cell(quantity), "QUANTITY");
                if (amount.signum() <= 0) {
                    throw new ImportResult.RowProblem("QUANTITY must be more than 0");
                }
                var meal = meal(itemName, row.cell(department), mealsByName);
                var stockItem = stockItem(ingredientName, ingredientsByName);
                var masterfileUnit = row.cell(unit);
                if (!masterfileUnit.isBlank() && !masterfileUnit.equalsIgnoreCase(stockItem.getUnit().name())) {
                    throw new ImportResult.RowProblem("UNIT ON MASTERFILE '" + masterfileUnit + "' isn't the unit of '"
                            + stockItem.getName() + "' (" + stockItem.getUnit() + "): give QUANTITY in " + stockItem.getUnit());
                }
                result.claim(row.number(), meal.getId() + ":" + stockItem.getId(),
                        earlier -> "'" + stockItem.getName() + "' for '" + meal.getName() + "' is also in row " + earlier);
                groups.computeIfAbsent(meal.getId(), id -> new Group(meal, row.number())).lines.put(stockItem.getId(), amount);
            });
        }
        // Pass 2: one recipe per menu item (also after errors, so its own errors are listed too; nothing is saved).
        var componentsByName = componentRepository.findAll().stream()
                .collect(Collectors.groupingBy(c -> key(c.getName()), HashMap::new, Collectors.toList()));
        var recipeOf = new HashMap<String, Integer>();
        for (var group : groups.values()) {
            result.attempt(group.firstRow, COLUMNS, () -> {
                var earlier = recipeOf.putIfAbsent(key(group.meal.getName()), group.firstRow);
                if (earlier != null) {
                    throw new ImportResult.RowProblem("Another menu item called '" + group.meal.getName() + "' has its recipe "
                            + "from row " + earlier + ": items of the same name share one recipe, so rename one");
                }
                save(group, componentsByName, result);
            });
        }
    }

    private void save(Group group, Map<String, List<ComponentCatalog>> componentsByName, ImportResult result) {
        var meal = group.meal;
        var same = componentsByName.getOrDefault(key(meal.getName()), List.of());
        if (same.size() > 1) {
            throw new ImportResult.RowProblem("There are " + same.size() + " components called '" + meal.getName()
                    + "': rename one on the components screen first");
        }
        Recipe existing = null;
        ComponentCatalog component;
        if (same.isEmpty()) {
            if (meal.getName().strip().length() > COMPONENT_NAME_MAX) {
                throw new ImportResult.RowProblem("'" + meal.getName() + "' is longer than " + COMPONENT_NAME_MAX
                        + " characters, the most a recipe's name can be: shorten the menu item's name first");
            }
            var request = new CreateComponentCatalogRequest();
            request.setName(meal.getName());
            request.setExtraPrice(BigDecimal.ZERO);
            ImportErrors.validate(validator, request, COLUMNS);
            component = componentRepository.findById(components.create(request).getId()).orElseThrow();
        } else {
            component = same.get(0);
            existing = recipeRepository.findWithLinesByComponentCatalogId(component.getId()).orElse(null);
            if (existing != null && existing.getBatchSize() != null && existing.getBatchSize() != 1) {
                throw new ImportResult.RowProblem("The component '" + component.getName() + "' has a recipe for a batch of "
                        + existing.getBatchSize() + " portions: change it on the recipe screen");
            }
        }

        link(meal, component);
        if (existing != null && sameLines(existing, group.lines)) {
            result.unchanged();
            return;
        }
        var request = new UpdateRecipeRequest();
        request.setBatchSize(1);
        request.setLines(group.lines.entrySet().stream().map(line -> {
            var lineRequest = new RecipeLineRequest();
            lineRequest.setIngredientId(line.getKey());
            lineRequest.setQuantity(line.getValue());
            return lineRequest;
        }).toList());
        ImportErrors.validate(validator, request, COLUMNS);
        recipes.update(component.getId(), request);
        if (existing == null || existing.getLines().isEmpty()) {
            result.created();
        } else {
            result.updated();
        }
    }

    /** Adds the component to the item's components when it isn't one yet, keeping the others. */
    private void link(MealCatalog meal, ComponentCatalog component) {
        var ids = new ArrayList<>(meal.getComponents().stream().map(c -> c.getComponentCatalog().getId()).toList());
        if (ids.contains(component.getId())) {
            return;
        }
        ids.add(component.getId());
        var request = new UpdateMealCatalogRequest();
        request.setName(meal.getName());
        request.setDescription(meal.getDescription());
        request.setPrice(meal.getPrice());
        request.setCategoryId(meal.getCategory().getId());
        request.setStation(meal.getStation());
        request.setActive(meal.isActive());
        request.setComponentIds(ids);
        ImportErrors.validate(validator, request, COLUMNS);
        meals.update(meal.getId(), request);
    }

    private static boolean sameLines(Recipe recipe, Map<Long, BigDecimal> lines) {
        if (recipe.getLines().size() != lines.size()) {
            return false;
        }
        return recipe.getLines().stream().allMatch(line -> {
            var quantity = lines.get(line.getIngredient().getId());
            return quantity != null && quantity.compareTo(line.getQuantity()) == 0;
        });
    }

    private static MealCatalog meal(String name, String department, Map<String, List<MealCatalog>> byName) {
        var found = byName.getOrDefault(key(name), List.of()).stream()
                .filter(m -> department.isBlank() || m.getCategory().getName().equalsIgnoreCase(department.strip()))
                .toList();
        if (found.isEmpty()) {
            throw new ImportResult.RowProblem("The menu item '" + name + "' doesn't exist"
                    + (department.isBlank() ? "" : " in " + department.strip()) + ": import menu items first");
        }
        if (found.size() > 1) {
            throw new ImportResult.RowProblem("There are " + found.size() + " menu items called '" + name
                    + "': say which department in DTAB");
        }
        return found.get(0);
    }

    private static Ingredient stockItem(String name, Map<String, List<Ingredient>> byName) {
        var found = byName.getOrDefault(key(name), List.of());
        if (found.isEmpty()) {
            throw new ImportResult.RowProblem("The stock item '" + name + "' doesn't exist: import stock items first");
        }
        if (found.size() > 1) {
            throw new ImportResult.RowProblem("There are " + found.size() + " stock items called '" + name
                    + "': rename one in Ingredient Master first");
        }
        return found.get(0);
    }

    private static String key(String name) {
        return name.strip().toLowerCase(Locale.ROOT);
    }
}
