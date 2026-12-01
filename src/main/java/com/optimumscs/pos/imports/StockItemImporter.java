package com.optimumscs.pos.imports;

import com.optimumscs.pos.inventory.CountSheetCategory;
import com.optimumscs.pos.inventory.CountSheetCategoryRepository;
import com.optimumscs.pos.inventory.CountSheetCategoryService;
import com.optimumscs.pos.inventory.CreateCountSheetCategoryRequest;
import com.optimumscs.pos.inventory.CreateIngredientRequest;
import com.optimumscs.pos.inventory.Ingredient;
import com.optimumscs.pos.inventory.IngredientRepository;
import com.optimumscs.pos.inventory.IngredientService;
import com.optimumscs.pos.inventory.IngredientUnit;
import com.optimumscs.pos.inventory.UpdateIngredientRequest;
import jakarta.validation.Validator;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.Collectors;

/**
 * T3-4: stock items (the owner's Master Template), through IngredientService (Ingredient Master). NAME, UNIT (one of
 * the system's units: KG, LITRE, EACH, LOAF, ROLL, PACK, DOZEN, BOX, PAIR; PORTION isn't one), COUNT SHEET (created
 * through CountSheetCategoryService when missing; NONE is a count sheet like any other). COST isn't imported: a
 * stock item's cost comes from its GRVs. A row matches a stock item by name, ignoring case; its item code, VAT code
 * and active flag are kept.
 */
@Component
class StockItemImporter implements Importer {
    private static final Map<String, String> COLUMNS = ImportErrors.columns(
            "name", "NAME", "unit", "UNIT", "countSheetCategoryId", "COUNT SHEET");

    private final IngredientService ingredients;
    private final IngredientRepository ingredientRepository;
    private final CountSheetCategoryService countSheets;
    private final CountSheetCategoryRepository countSheetRepository;
    private final Validator validator;

    StockItemImporter(IngredientService ingredients, IngredientRepository ingredientRepository,
                      CountSheetCategoryService countSheets, CountSheetCategoryRepository countSheetRepository,
                      Validator validator) {
        this.ingredients = ingredients;
        this.ingredientRepository = ingredientRepository;
        this.countSheets = countSheets;
        this.countSheetRepository = countSheetRepository;
        this.validator = validator;
    }

    @Override
    public String type() {
        return "stock-items";
    }

    @Override
    public List<List<String>> template() {
        return List.of(List.of("NAME", "UNIT", "COST", "COUNT SHEET"),
                List.of("Rice", "KG", "18.99", "DRYSTOCK"),
                List.of("Eggs", "EACH", "2.10", "DAILY CONTROL"));
    }

    @Override
    public void run(CsvFile file, ImportResult result, boolean apply) {
        var name = file.column("NAME", "STOCK ITEM", "ITEM");
        var unit = file.column("UNIT");
        var countSheet = file.column("COUNT SHEET", "COUNTSHEET", "COUNT SHEET CATEGORY");
        if (name == null || unit == null || countSheet == null) {
            result.error(null, "The file needs NAME, UNIT and COUNT SHEET columns.");
            return;
        }
        if (file.column("COST", "COST EXCL VAT", "COST PER UNIT") != null) {
            result.note("COST isn't imported: a stock item's cost comes from its GRVs.");
        }
        var byName = ingredientRepository.findAll().stream()
                .collect(Collectors.groupingBy(i -> key(i.getName()), HashMap::new, Collectors.toList()));

        for (var row : file.rows()) {
            result.attempt(row.number(), COLUMNS, () -> {
                var rowName = ImportCells.required(row.cell(name), "NAME");
                result.claim(row.number(), rowName, earlier -> "'" + rowName + "' is also in row " + earlier);
                var rowUnit = ImportCells.choice(row.cell(unit), IngredientUnit.class, "UNIT");
                var sheet = countSheet(ImportCells.required(row.cell(countSheet), "COUNT SHEET"), result);

                var matches = byName.getOrDefault(key(rowName), List.of());
                if (matches.size() > 1) {
                    throw new ImportResult.RowProblem("There are " + matches.size() + " stock items called '" + rowName
                            + "': rename one in Ingredient Master first");
                }
                if (matches.isEmpty()) {
                    var request = new CreateIngredientRequest();
                    request.setName(rowName);
                    request.setUnit(rowUnit);
                    request.setCountSheetCategoryId(sheet.getId());
                    ImportErrors.validate(validator, request, COLUMNS);
                    ingredients.create(request);
                    result.created();
                    return;
                }
                var existing = matches.get(0);
                if (existing.getName().equals(rowName) && existing.getUnit() == rowUnit
                        && existing.getCountSheetCategory().getId().equals(sheet.getId())) {
                    result.unchanged();
                    return;
                }
                update(existing, rowName, rowUnit, sheet);
                result.updated();
            });
        }
    }

    private void update(Ingredient existing, String name, IngredientUnit unit, CountSheetCategory sheet) {
        var request = new UpdateIngredientRequest();
        request.setName(name);
        request.setUnit(unit);
        request.setCountSheetCategoryId(sheet.getId());
        request.setActive(existing.isActive());
        request.setItemCode(existing.getItemCode());
        ImportErrors.validate(validator, request, COLUMNS);
        ingredients.update(existing.getId(), request);
    }

    /** The count sheet of that name, ignoring case; created (active) when there is none. */
    private CountSheetCategory countSheet(String name, ImportResult result) {
        var found = countSheetRepository.findByNameIgnoreCase(name);
        if (found.isPresent()) {
            return found.get();
        }
        var request = new CreateCountSheetCategoryRequest();
        request.setName(name);
        ImportErrors.validate(validator, request, Map.of("name", "COUNT SHEET"));
        var created = countSheets.create(request);
        result.note("New count sheet: " + created.getName() + ".");
        return countSheetRepository.findById(created.getId()).orElseThrow();
    }

    private static String key(String name) {
        return name.strip().toLowerCase(Locale.ROOT);
    }
}
