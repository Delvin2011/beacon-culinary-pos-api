package com.optimumscs.pos.imports;

import com.optimumscs.pos.menu.CatalogCategory;
import com.optimumscs.pos.menu.CatalogCategoryRepository;
import com.optimumscs.pos.menu.CatalogCategoryService;
import com.optimumscs.pos.menu.CatalogGroup;
import com.optimumscs.pos.menu.CreateCatalogCategoryRequest;
import com.optimumscs.pos.menu.CreateMealCatalogRequest;
import com.optimumscs.pos.menu.MealCatalog;
import com.optimumscs.pos.menu.MealCatalogRepository;
import com.optimumscs.pos.menu.MealCatalogService;
import com.optimumscs.pos.menu.UpdateMealCatalogRequest;
import jakarta.validation.Validator;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * T3-4: menu items (the owner's PLU Template), through MealCatalogService and CatalogCategoryService (the menu
 * screens). ITEM, SELLING PRICE VAT INCL, DTAB (the department: a subcategory, created when missing), GROUP (optional:
 * SET MEALS, LIGHT MEALS or BEVERAGES, the fixed group a new department goes under; LIGHT MEALS when blank). A blank
 * GROUP finds the department in any group when only one has it. A row matches an item by name within its department,
 * ignoring case; its description, station, stock warning, components and active flag are kept. POPUPS isn't imported
 * (the system has no choice groups yet); rows in the MODIFY department are modifiers and are skipped.
 */
@Component
class MenuItemImporter implements Importer {
    static final String MODIFY = "MODIFY";
    private static final Map<String, String> COLUMNS = ImportErrors.columns(
            "name", "ITEM", "price", "SELLING PRICE VAT INCL", "categoryId", "DTAB");

    private final MealCatalogService meals;
    private final MealCatalogRepository mealRepository;
    private final CatalogCategoryService categories;
    private final CatalogCategoryRepository categoryRepository;
    private final Validator validator;

    MenuItemImporter(MealCatalogService meals, MealCatalogRepository mealRepository, CatalogCategoryService categories,
                     CatalogCategoryRepository categoryRepository, Validator validator) {
        this.meals = meals;
        this.mealRepository = mealRepository;
        this.categories = categories;
        this.categoryRepository = categoryRepository;
        this.validator = validator;
    }

    @Override
    public String type() {
        return "menu-items";
    }

    @Override
    public List<List<String>> template() {
        return List.of(List.of("ITEM", "SELLING PRICE VAT INCL", "DTAB", "POPUPS", "GROUP"),
                List.of("Toasted cheese", "45.00", "TOASTIES", "BREAD CHOICE", "LIGHT MEALS"),
                List.of("Cappuccino", "32.50", "HOT DRINKS", "", "BEVERAGES"));
    }

    @Override
    public void run(CsvFile file, ImportResult result, boolean apply) {
        var item = file.column("ITEM", "PLU ITEM", "NAME");
        var price = file.column("SELLING PRICE VAT INCL", "SELLING PRICE", "PRICE");
        var department = file.column("DTAB", "DEPARTMENT");
        var group = file.column("GROUP");
        var popups = file.column("POPUPS", "POPUP");
        if (item == null || price == null || department == null) {
            result.error(null, "The file needs ITEM, SELLING PRICE VAT INCL and DTAB columns.");
            return;
        }
        var tree = new Tree(categoryRepository.findAll());
        var byDepartment = new HashMap<String, List<MealCatalog>>();
        for (var meal : mealRepository.findAllWithComponentsBy()) {
            byDepartment.computeIfAbsent(key(meal.getCategory().getId(), meal.getName()), k -> new ArrayList<>()).add(meal);
        }

        for (var row : file.rows()) {
            result.attempt(row.number(), COLUMNS, () -> {
                var rowName = ImportCells.required(row.cell(item), "ITEM");
                var rowDepartment = ImportCells.required(row.cell(department), "DTAB");
                if (rowDepartment.equalsIgnoreCase(MODIFY)) {
                    result.note("Rows in the MODIFY department are modifiers, which the system doesn't have yet: they were skipped.");
                    result.skipped();
                    return;
                }
                if (popups != null && !row.cell(popups).isBlank()) {
                    result.note("POPUPS isn't imported: the system doesn't have choice groups yet.");
                }
                var rowPrice = ImportCells.number(row.cell(price), "SELLING PRICE VAT INCL");
                var rowGroup = group == null || row.cell(group).isBlank() ? null
                        : ImportCells.choice(row.cell(group), CatalogGroup.class, "GROUP");
                var category = tree.department(rowDepartment, rowGroup, result);
                result.claim(row.number(), key(category.getId(), rowName),
                        earlier -> "'" + rowName + "' in " + category.getName() + " is also in row " + earlier);

                var matches = byDepartment.getOrDefault(key(category.getId(), rowName), List.of());
                if (matches.size() > 1) {
                    throw new ImportResult.RowProblem("There are " + matches.size() + " items called '" + rowName + "' in "
                            + category.getName() + ": rename one on the menu screen first");
                }
                if (matches.isEmpty()) {
                    var request = new CreateMealCatalogRequest();
                    request.setName(rowName);
                    request.setPrice(rowPrice);
                    request.setCategoryId(category.getId());
                    ImportErrors.validate(validator, request, COLUMNS);
                    meals.create(request);
                    result.created();
                    return;
                }
                var existing = matches.get(0);
                if (existing.getName().equals(rowName) && existing.getPrice().compareTo(rowPrice) == 0) {
                    result.unchanged();
                    return;
                }
                update(existing, rowName, rowPrice);
                result.updated();
            });
        }
    }

    private void update(MealCatalog existing, String name, BigDecimal price) {
        var request = new UpdateMealCatalogRequest();
        request.setName(name);
        request.setDescription(existing.getDescription());
        request.setPrice(price);
        request.setCategoryId(existing.getCategory().getId());
        request.setStation(existing.getStation());
        request.setActive(existing.isActive());
        request.setComponentIds(existing.getComponents().stream().map(c -> c.getComponentCatalog().getId()).toList());
        ImportErrors.validate(validator, request, COLUMNS);
        meals.update(existing.getId(), request);
    }

    private static String key(Long categoryId, String name) {
        return categoryId + ":" + name.strip().toLowerCase(Locale.ROOT);
    }

    /** The catalogue tree as the run found it, plus the departments it creates. */
    private final class Tree {
        private final List<CatalogCategory> all;

        Tree(List<CatalogCategory> all) {
            this.all = new ArrayList<>(all);
        }

        /**
         * The department a row names: under its GROUP when given, else the one group that has it; the "Set meals"
         * group itself when the row names it. Created under the group (LIGHT MEALS by default) when missing.
         */
        CatalogCategory department(String name, CatalogGroup group, ImportResult result) {
            var top = all.stream().filter(c -> c.isTopLevel() && c.getName().equalsIgnoreCase(name)
                    && (group == null || c.getGroup() == group)).findFirst();
            if (top.isPresent()) {
                if (!top.get().isAssignable()) {
                    throw new ImportResult.RowProblem("'" + top.get().getName() + "' is a group, not a department: "
                            + "put the item in a department under it");
                }
                return top.get();
            }
            var found = all.stream().filter(c -> !c.isTopLevel() && c.getName().equalsIgnoreCase(name)
                    && (group == null || c.getGroup() == group)).toList();
            if (found.size() > 1) {
                throw new ImportResult.RowProblem("'" + name + "' is a department under more than one group: say which in GROUP");
            }
            if (found.size() == 1) {
                if (!found.get(0).isActive()) {
                    throw new ImportResult.RowProblem("The department '" + found.get(0).getName()
                            + "' is deactivated: activate it on the menu categories screen first");
                }
                return found.get(0);
            }
            var parentGroup = group == null ? CatalogGroup.LIGHT_MEALS : group;
            var parent = all.stream().filter(c -> c.isTopLevel() && c.getGroup() == parentGroup).findFirst()
                    .orElseThrow(() -> new IllegalStateException("no top-level group " + parentGroup));
            var request = new CreateCatalogCategoryRequest();
            request.setParentId(parent.getId());
            request.setName(name);
            ImportErrors.validate(validator, request, Map.of("name", "DTAB"));
            var created = categories.create(request);
            var category = categoryRepository.findById(created.id()).orElseThrow();
            all.add(category);
            result.note("New department: " + category.getName() + " (under " + parent.getName() + ").");
            return category;
        }
    }
}
