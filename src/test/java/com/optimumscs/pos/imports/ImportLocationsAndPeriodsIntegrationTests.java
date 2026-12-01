package com.optimumscs.pos.imports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.optimumscs.pos.menu.MealPeriodFixture;
import com.optimumscs.pos.support.AuthTestHelper;
import com.optimumscs.pos.support.LocationFixture;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T3-4 steps 2: the import run (validate saves nothing; apply saves all or nothing; every apply recorded in
 * import_runs; templates; ADMIN only) with locations and meal periods, through their screens' services: create,
 * update and unchanged by natural key, a re-import duplicates nothing, every row's error listed with its row number.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ImportLocationsAndPeriodsIntegrationTests {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private String adminToken;
    private long runsBefore;
    /** Locations are deactivated, never deleted, after a test: each run uses a new name. */
    private final String bar = "T34 Bar " + java.util.UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void setUp() throws Exception {
        cleanUp();
        adminToken = AuthTestHelper.loginAsAdmin(mockMvc);
        runsBefore = jdbc.queryForObject("SELECT COALESCE(MAX([id]), 0) FROM [import_runs]", Long.class);
    }

    @AfterEach
    void tearDown() {
        cleanUp();
    }

    private void cleanUp() {
        LocationFixture.reset(jdbc);
        MealPeriodFixture.clear(jdbc);
    }

    // ---- the run --------------------------------------------------------------------------------

    @Test
    void validate_reportsWhatApplyWouldDo_andSavesNothing() throws Exception {
        var file = """
                NAME,KIND,SORT ORDER
                Main Store,PRIMARY,10
                Kitchen,,25
                %s,SECONDARY,
                """.formatted(bar);

        var body = send("locations", "validate", file, 200);

        assertThat(body.get("applied").asBoolean()).isFalse();
        assertThat(body.get("rows").asInt()).isEqualTo(3);
        assertThat(summary(body)).isEqualTo(Map.of("create", 1, "update", 1, "unchanged", 1, "skipped", 0));
        assertThat(body.get("errors")).isEmpty();
        assertThat(activeLocations(bar)).isZero();
        assertThat(sortOrder("Kitchen")).isEqualTo(20);
        assertThat(runs()).isEmpty();
    }

    @Test
    void apply_savesEveryRow_recordsTheRun_andAReimportChangesNothing() throws Exception {
        var file = """
                NAME,KIND,SORT ORDER
                Main Store,PRIMARY,10
                Kitchen,,25
                %s,SECONDARY,
                """.formatted(bar);

        var body = send("locations", "apply", file, 200);

        assertThat(body.get("applied").asBoolean()).isTrue();
        assertThat(summary(body)).isEqualTo(Map.of("create", 1, "update", 1, "unchanged", 1, "skipped", 0));
        assertThat(activeLocations(bar)).isEqualTo(1);
        assertThat(sortOrder("Kitchen")).isEqualTo(25);
        var adminId = AuthTestHelper.adminId(mockMvc);
        assertThat(runs()).containsExactly(Map.of("data_type", "locations", "outcome", "APPLIED", "file_rows", 3,
                "created_count", 1, "updated_count", 1, "unchanged_count", 1, "error_count", 0, "applied_by", adminId));

        var again = send("locations", "apply", file, 200);

        assertThat(summary(again)).isEqualTo(Map.of("create", 0, "update", 0, "unchanged", 3, "skipped", 0));
        assertThat(activeLocations(bar)).isEqualTo(1);
        assertThat(runs()).hasSize(2);
    }

    @Test
    void aRowWhoseOnlyMatchIsDeactivated_isRefused_notReactivatedOrDuplicated() throws Exception {
        var file = "NAME\n" + bar + "\n";
        send("locations", "apply", file, 200);
        jdbc.update("UPDATE [locations] SET [active] = 0 WHERE [name] = ?", bar);

        var body = send("locations", "apply", file, 400);

        assertThat(errors(body)).containsExactly("2: The location '" + bar + "' is deactivated: activate it on the Locations screen first");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM [locations] WHERE [name] = ?", Integer.class, bar)).isEqualTo(1);
        assertThat(activeLocations(bar)).isZero();
    }

    @Test
    void aFileWithErrors_savesNothing_andListsEveryErrorWithItsRow() throws Exception {
        var file = """
                NAME,KIND,SORT ORDER
                T34 Good Store,SECONDARY,30
                ,SECONDARY,40
                T34 Odd,WAREHOUSE,
                T34 Sorted,,abc
                T34 Good Store,,50
                Main Store,PRIMARY,
                T34 Second Primary,PRIMARY,
                Main Store,,
                T34 Far,,99999
                """;

        var body = send("locations", "apply", file, 400);

        assertThat(body.get("applied").asBoolean()).isFalse();
        assertThat(errors(body)).containsExactly(
                "3: NAME is missing",
                "4: KIND 'WAREHOUSE' must be one of PRIMARY, SECONDARY",
                "5: SORT ORDER 'abc' isn't a number",
                "6: 'T34 Good Store' is also in row 2",
                "8: Only one row can be the PRIMARY location; row 7 is",
                "9: 'Main Store' is the primary location: set KIND to PRIMARY",
                "10: SORT ORDER: sortOrder must be between 0 and 9999.");
        assertThat(activeLocations("T34 Good Store")).isZero();
        assertThat(runs()).containsExactly(Map.of("data_type", "locations", "outcome", "REFUSED", "file_rows", 9,
                "created_count", 1, "updated_count", 0, "unchanged_count", 1, "error_count", 7,
                "applied_by", AuthTestHelper.adminId(mockMvc)));
    }

    @Test
    void aFileThatCantBeRead_isRefusedWhole_andTheRefusedApplyIsRecorded() throws Exception {
        var latin1 = "NAME\nCafé\n".getBytes(StandardCharsets.ISO_8859_1);

        var validated = send("locations", "validate", latin1, 200);
        assertThat(validated.get("errors").get(0).get("row").isNull()).isTrue();
        assertThat(validated.get("errors").get(0).get("message").asText()).contains("isn't UTF-8");

        send("locations", "apply", latin1, 400);
        assertThat(runs()).singleElement().satisfies(run -> {
            assertThat(run).containsEntry("outcome", "REFUSED").containsEntry("file_rows", 0).containsEntry("error_count", 1);
        });
    }

    @Test
    void aFileWithoutTheNameColumn_isRefused() throws Exception {
        var body = send("locations", "validate", "LOCATION NAME,KIND\nX,SECONDARY\n", 200);

        assertThat(errors(body)).containsExactly("null: The file needs a NAME column.");
    }

    @Test
    void templates_areCsvWithAHeaderAndTwoExampleRows() throws Exception {
        var csv = mockMvc.perform(get("/admin/imports/locations/template").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith("text/csv"))
                .andExpect(header().string("Content-Disposition", "attachment; filename=\"locations-template.csv\""))
                .andReturn().getResponse().getContentAsByteArray();

        var text = new String(csv, StandardCharsets.UTF_8);
        assertThat(text).startsWith("﻿NAME,KIND,SORT ORDER\r\n");
        assertThat(text.split("\r\n")).hasSize(3);

        // The template is a valid file as it stands.
        var body = send("meal-periods", "validate", mockMvc.perform(get("/admin/imports/meal-periods/template")
                .header("Authorization", "Bearer " + adminToken)).andReturn().getResponse().getContentAsByteArray(), 200);
        assertThat(body.get("errors")).isEmpty();
    }

    @Test
    void anUnknownType_isNotFound() throws Exception {
        mockMvc.perform(get("/admin/imports/tills/template").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isNotFound());
        mockMvc.perform(multipart("/admin/imports/tills/apply").file(csv("NAME\nT1\n")).header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isNotFound());
    }

    @Test
    void nonAdmins_areRefused() throws Exception {
        for (var token : List.of(AuthTestHelper.loginAsStockAdmin(mockMvc), AuthTestHelper.loginAsHeadChef(mockMvc),
                AuthTestHelper.loginAsCashier(mockMvc))) {
            mockMvc.perform(get("/admin/imports/locations/template").header("Authorization", "Bearer " + token))
                    .andExpect(status().isForbidden());
            mockMvc.perform(multipart("/admin/imports/locations/validate").file(csv("NAME\nT34 X\n"))
                    .header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
            mockMvc.perform(multipart("/admin/imports/locations/apply").file(csv("NAME\nT34 X\n"))
                    .header("Authorization", "Bearer " + token)).andExpect(status().isForbidden());
        }
        mockMvc.perform(multipart("/admin/imports/locations/apply").file(csv("NAME\nT34 X\n")))
                .andExpect(status().isUnauthorized());
        assertThat(activeLocations("T34 X")).isZero();
        assertThat(runs()).isEmpty();
    }

    // ---- meal periods -----------------------------------------------------------------------------

    @Test
    void mealPeriods_semicolonFile_createUpdateAndUnchanged_thenAReimportChangesNothing() throws Exception {
        var file = "﻿NAME;START;END;SORT ORDER\r\n"
                + "Breakfast;7:00;10:00;10\r\n"
                + "Lunch;12:30;14:30;\r\n"
                + "All Day;;;\r\n"
                + "T05 Dinner;17:00;21:00;40\r\n";

        var body = send("meal-periods", "apply", file, 200);

        assertThat(summary(body)).isEqualTo(Map.of("create", 1, "update", 1, "unchanged", 2, "skipped", 0));
        assertThat(jdbc.queryForObject("SELECT CONVERT(VARCHAR(5), [start_time], 108) FROM [meal_periods] WHERE [name] = 'Lunch'",
                String.class)).isEqualTo("12:30");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM [meal_periods] WHERE [name] = 'T05 Dinner' AND [active] = 1 "
                + "AND [accepts] = 'SET_MEALS' AND [sort_order] = 40", Integer.class)).isEqualTo(1);

        var again = send("meal-periods", "apply", file, 200);

        assertThat(summary(again)).isEqualTo(Map.of("create", 0, "update", 0, "unchanged", 4, "skipped", 0));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM [meal_periods] WHERE [name] = 'T05 Dinner'", Integer.class)).isEqualTo(1);
    }

    @Test
    void mealPeriods_theScreensRulesApply_rowByRow() throws Exception {
        var file = """
                NAME,START,END
                T05 Brunch,09:00,11:00
                T05 Late,22:00,21:00
                T05 Tea,15h00,16:00
                T05 Supper,,
                All Day,06:00,07:00
                T05 Snack,15:00,16:00
                """;

        var body = send("meal-periods", "apply", file, 400);

        assertThat(errors(body)).hasSize(5);
        assertThat(errors(body).get(0)).startsWith("2: ").containsIgnoringCase("Breakfast");
        assertThat(errors(body).get(1)).isEqualTo("3: END: Overnight periods are not supported; the end must be after the start.");
        assertThat(errors(body).get(2)).isEqualTo("4: START: Use HH:mm.");
        assertThat(errors(body).get(3)).isEqualTo("5: START: Required.; END: Required.");
        assertThat(errors(body).get(4)).isEqualTo("6: The All Day period has no times; it is always open.");
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM [meal_periods] WHERE [name] LIKE 'T05 %'", Integer.class)).isZero();
    }

    // ---- helpers ----------------------------------------------------------------------------------

    private JsonNode send(String type, String action, String file, int expected) throws Exception {
        return send(type, action, file.getBytes(StandardCharsets.UTF_8), expected);
    }

    private JsonNode send(String type, String action, byte[] file, int expected) throws Exception {
        var response = mockMvc.perform(multipart("/admin/imports/" + type + "/" + action)
                        .file(new MockMultipartFile("file", type + ".csv", "text/csv", file))
                        .header("Authorization", "Bearer " + adminToken))
                .andExpect(status().is(expected))
                .andReturn().getResponse();
        if (action.equals("apply")) {
            assertThat(response.getHeader("Cache-Control")).isEqualTo("no-store");
        }
        return MAPPER.readTree(response.getContentAsString());
    }

    private static MockMultipartFile csv(String text) {
        return new MockMultipartFile("file", "x.csv", "text/csv", text.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, Integer> summary(JsonNode body) {
        var summary = body.get("summary");
        return Map.of("create", summary.get("create").asInt(), "update", summary.get("update").asInt(),
                "unchanged", summary.get("unchanged").asInt(), "skipped", summary.get("skipped").asInt());
    }

    private static List<String> errors(JsonNode body) {
        var list = new java.util.ArrayList<String>();
        body.get("errors").forEach(error -> list.add(error.get("row").asText() + ": " + error.get("message").asText()));
        return list;
    }

    private int activeLocations(String name) {
        return jdbc.queryForObject("SELECT COUNT(*) FROM [locations] WHERE [name] = ? AND [active] = 1", Integer.class, name);
    }

    private int sortOrder(String name) {
        return jdbc.queryForObject("SELECT [sort_order] FROM [locations] WHERE [name] = ? AND [active] = 1", Integer.class, name);
    }

    private List<Map<String, Object>> runs() {
        return jdbc.queryForList("""
                SELECT [data_type], [outcome], [file_rows], [created_count], [updated_count], [unchanged_count],
                       [error_count], [applied_by]
                FROM [import_runs] WHERE [id] > ? ORDER BY [id]""", runsBefore).stream()
                .map(row -> {
                    var copy = new java.util.LinkedHashMap<String, Object>(row);
                    copy.replaceAll((key, value) -> value instanceof Number n && !key.equals("applied_by") ? n.intValue() : value);
                    return (Map<String, Object>) copy;
                })
                .toList();
    }
}
