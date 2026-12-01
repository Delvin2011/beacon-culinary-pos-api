package com.optimumscs.pos.imports;

import com.optimumscs.pos.inventory.Location;
import com.optimumscs.pos.inventory.LocationAdminDtos.LocationBody;
import com.optimumscs.pos.inventory.LocationAdminService;
import com.optimumscs.pos.inventory.LocationKind;
import com.optimumscs.pos.inventory.LocationRepository;
import org.springframework.stereotype.Component;

import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * T3-4: stock locations, through LocationAdminService (the Locations screen). NAME, KIND (PRIMARY or SECONDARY; blank
 * is SECONDARY), SORT ORDER (optional). The PRIMARY row is the one primary location: a different name renames it. A
 * SECONDARY row matches a location by name, ignoring case (an active one first); a new one is created. A row whose
 * only match is deactivated is refused (activate it on the screen first). Never deactivates or activates anything.
 */
@Component
class LocationImporter implements Importer {
    private static final Map<String, String> COLUMNS = ImportErrors.columns("name", "NAME", "sortOrder", "SORT ORDER");

    private final LocationAdminService service;
    private final LocationRepository repository;

    LocationImporter(LocationAdminService service, LocationRepository repository) {
        this.service = service;
        this.repository = repository;
    }

    @Override
    public String type() {
        return "locations";
    }

    @Override
    public List<List<String>> template() {
        return List.of(List.of("NAME", "KIND", "SORT ORDER"),
                List.of("Main Store", "PRIMARY", "10"),
                List.of("Kitchen", "SECONDARY", "20"));
    }

    @Override
    public void run(CsvFile file, ImportResult result, boolean apply) {
        var name = file.column("NAME", "LOCATION");
        var kind = file.column("KIND", "TYPE");
        var sortOrder = file.column("SORT ORDER", "SORT");
        if (name == null) {
            result.error(null, "The file needs a NAME column.");
            return;
        }
        for (var row : file.rows()) {
            result.attempt(row.number(), COLUMNS, () -> {
                var rowName = ImportCells.required(row.cell(name), "NAME");
                var rowKind = row.cell(kind).isBlank() ? LocationKind.SECONDARY
                        : ImportCells.choice(row.cell(kind), LocationKind.class, "KIND");
                var rowSort = ImportCells.optionalWholeNumber(row.cell(sortOrder), "SORT ORDER");
                if (rowKind == LocationKind.PRIMARY) {
                    result.claim(row.number(), "primary", earlier -> "Only one row can be the PRIMARY location; row " + earlier + " is");
                    primary(rowName, rowSort, result);
                } else {
                    result.claim(row.number(), "name:" + rowName, earlier -> "'" + rowName + "' is also in row " + earlier);
                    secondary(rowName, rowSort, result);
                }
            });
        }
    }

    private void primary(String name, Integer sortOrder, ImportResult result) {
        var primary = repository.findFirstByKind(LocationKind.PRIMARY)
                .orElseThrow(() -> new IllegalStateException("no primary location"));
        save(primary, name, sortOrder, result);
    }

    private void secondary(String name, Integer sortOrder, ImportResult result) {
        var match = repository.findAllByOrderBySortOrderAscIdAsc().stream()
                .filter(location -> location.getName().trim().equalsIgnoreCase(name))
                .min(Comparator.comparing((Location location) -> !location.isActive()));
        if (match.isEmpty()) {
            service.create(new LocationBody(name, sortOrder));
            result.created();
            return;
        }
        if (match.get().getKind() == LocationKind.PRIMARY) {
            throw new ImportResult.RowProblem("'" + match.get().getName() + "' is the primary location: set KIND to PRIMARY");
        }
        if (!match.get().isActive()) {
            throw new ImportResult.RowProblem("The location '" + match.get().getName()
                    + "' is deactivated: activate it on the Locations screen first");
        }
        save(match.get(), name, sortOrder, result);
    }

    private void save(Location location, String name, Integer sortOrder, ImportResult result) {
        var sort = sortOrder != null ? sortOrder : location.getSortOrder();
        if (location.getName().equals(name) && Objects.equals(location.getSortOrder(), sort)) {
            result.unchanged();
            return;
        }
        service.update(location.getId(), new LocationBody(name, sortOrder));
        result.updated();
    }
}
