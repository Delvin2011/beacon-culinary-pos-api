package com.optimumscs.pos.imports;

import com.optimumscs.pos.support.AuthTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.math.BigDecimal;
import java.util.Map;

import static com.optimumscs.pos.imports.ImportTestSupport.errors;
import static com.optimumscs.pos.imports.ImportTestSupport.notes;
import static com.optimumscs.pos.imports.ImportTestSupport.summary;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * T3-4 step 3: stock items (the owner's Master Template) through Ingredient Master's service, and menu items (the PLU
 * Template) through the menu screens' services: a valid file validates and applies, a re-import updates and doesn't
 * duplicate, a file with errors saves nothing and lists every error with its row. Count sheets and departments are
 * created as needed; COST and POPUPS are reported, not imported; MODIFY rows are skipped.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ImportStockAndMenuIntegrationTests {
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        cleanUp();
        adminToken = AuthTestHelper.loginAsAdmin(mockMvc);
    }

    @AfterEach
    void tearDown() {
        cleanUp();
    }

    private void cleanUp() {
        var meals = "SELECT [id] FROM [meal_catalog] WHERE [name] LIKE 'T34%'";
        jdbc.update("DELETE FROM [daily_meal_options] WHERE [meal_catalog_id] IN (" + meals + ")");
        jdbc.update("DELETE FROM [meal_catalog_components] WHERE [meal_catalog_id] IN (" + meals + ")");
        jdbc.update("DELETE FROM [meal_catalog] WHERE [name] LIKE 'T34%'");
        jdbc.update("DELETE FROM [catalog_categories] WHERE [name] LIKE 'T34%'");
        jdbc.update("DELETE FROM [ingredients] WHERE [name] LIKE 'T34%'");
        jdbc.update("DELETE FROM [count_sheet_categories] WHERE [name] LIKE 'T34%' OR [name] = 'NONE'");
    }

    // ---- stock items ------------------------------------------------------------------------------

    private static final String STOCK = """
            NAME,UNIT,COST,COUNT SHEET
            T34 Rice,KG,"18,99",DRYSTOCK
            T34 Eggs,EACH,2.10,T34 DAILY CONTROL
            T34 Napkins,PACK,35,NONE
            """;

    @Test
    void stockItems_validateThenApply_createCountSheetsAsNeeded_andReportCost() throws Exception {
        var validated = ImportTestSupport.send(mockMvc, adminToken, "stock-items", "validate", STOCK, 200);

        assertThat(summary(validated)).isEqualTo(summary(3, 0, 0, 0));
        assertThat(validated.get("errors")).isEmpty();
        assertThat(count("SELECT COUNT(*) FROM [ingredients] WHERE [name] LIKE 'T34%'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM [count_sheet_categories] WHERE [name] IN ('T34 DAILY CONTROL', 'NONE')")).isZero();

        var applied = ImportTestSupport.send(mockMvc, adminToken, "stock-items", "apply", STOCK, 200);

        assertThat(summary(applied)).isEqualTo(summary(3, 0, 0, 0));
        assertThat(notes(applied)).containsExactly("COST isn't imported: a stock item's cost comes from its GRVs.",
                "New count sheet: T34 DAILY CONTROL.", "New count sheet: NONE.");
        assertThat(jdbc.queryForList("""
                SELECT i.[name], i.[unit], c.[name] AS sheet, i.[active], i.[default_vat_code]
                FROM [ingredients] i JOIN [count_sheet_categories] c ON c.[id] = i.[count_sheet_category_id]
                WHERE i.[name] LIKE 'T34%' ORDER BY i.[name]""")).containsExactly(
                Map.of("name", "T34 Eggs", "unit", "EACH", "sheet", "T34 DAILY CONTROL", "active", true, "default_vat_code", "STANDARD"),
                Map.of("name", "T34 Napkins", "unit", "PACK", "sheet", "NONE", "active", true, "default_vat_code", "STANDARD"),
                Map.of("name", "T34 Rice", "unit", "KG", "sheet", "DRYSTOCK", "active", true, "default_vat_code", "STANDARD"));
    }

    @Test
    void stockItems_aReimportUpdatesByName_keepsWhatTheFileDoesntHave_andDuplicatesNothing() throws Exception {
        ImportTestSupport.send(mockMvc, adminToken, "stock-items", "apply", STOCK, 200);
        jdbc.update("UPDATE [ingredients] SET [item_code] = 'RC-1', [default_vat_code] = 'ZERO_RATED' WHERE [name] = 'T34 Rice'");

        var same = ImportTestSupport.send(mockMvc, adminToken, "stock-items", "apply", STOCK, 200);
        assertThat(summary(same)).isEqualTo(summary(0, 0, 3, 0));

        var changed = ImportTestSupport.send(mockMvc, adminToken, "stock-items", "apply", """
                NAME;UNIT;COUNT SHEET
                t34 rice;LITRE;dry goods
                T34 Eggs;EACH;T34 DAILY CONTROL
                """, 200);

        assertThat(summary(changed)).isEqualTo(summary(0, 1, 1, 0));
        assertThat(count("SELECT COUNT(*) FROM [ingredients] WHERE [name] LIKE 'T34%'")).isEqualTo(3);
        assertThat(jdbc.queryForMap("""
                SELECT i.[name], i.[unit], c.[name] AS sheet, i.[item_code], i.[default_vat_code]
                FROM [ingredients] i JOIN [count_sheet_categories] c ON c.[id] = i.[count_sheet_category_id]
                WHERE i.[name] LIKE 'T34 rice'""")).isEqualTo(Map.of("name", "t34 rice", "unit", "LITRE",
                "sheet", "DRY GOODS", "item_code", "RC-1", "default_vat_code", "ZERO_RATED"));
    }

    @Test
    void stockItems_aFileWithErrors_savesNothing_andListsEveryErrorWithItsRow() throws Exception {
        var sheet = jdbc.queryForObject("SELECT [id] FROM [count_sheet_categories] WHERE [name] = 'DRYSTOCK'", Long.class);
        for (var i = 0; i < 2; i++) {
            jdbc.update("INSERT INTO [ingredients] ([name], [unit], [count_sheet_category_id], [active], [default_vat_code]) "
                    + "VALUES ('T34 Twin', 'KG', ?, 1, 'STANDARD')", sheet);
        }

        var body = ImportTestSupport.send(mockMvc, adminToken, "stock-items", "apply", """
                NAME,UNIT,COST,COUNT SHEET
                T34 Good,KG,1,T34 NEW SHEET
                T34 Soup,PORTION,4,DRYSTOCK
                ,KG,1,DRYSTOCK
                T34 Flour,KG,1,
                T34 Good,EACH,1,DRYSTOCK
                T34 Twin,KG,1,DRYSTOCK
                T34 Long sheet,KG,1,%s
                """.formatted("X".repeat(51)), 400);

        assertThat(errors(body)).containsExactly(
                "3: UNIT 'PORTION' must be one of KG, LITRE, EACH, LOAF, ROLL, PACK, DOZEN, BOX, PAIR",
                "4: NAME is missing",
                "5: COUNT SHEET is missing",
                "6: 'T34 Good' is also in row 2",
                "7: There are 2 stock items called 'T34 Twin': rename one in Ingredient Master first",
                "8: COUNT SHEET: name must be at most 50 characters");
        assertThat(count("SELECT COUNT(*) FROM [ingredients] WHERE [name] = 'T34 Good'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM [count_sheet_categories] WHERE [name] = 'T34 NEW SHEET'")).isZero();
    }

    // ---- menu items -------------------------------------------------------------------------------

    private static final String MENU = """
            ITEM,SELLING PRICE VAT INCL,DTAB,POPUPS,GROUP
            T34 Toastie,"45,00",T34 TOASTIES,BREAD CHOICE,
            T34 Cappuccino,R 32.50,T34 HOT DRINKS,,BEVERAGES
            T34 No onion,0.01,MODIFY,,
            T34 Beef stew,85,Set meals,,SET MEALS
            """;

    @Test
    void menuItems_validateThenApply_createDepartmentsUnderTheirGroup_andReportPopupsAndModifiers() throws Exception {
        var validated = ImportTestSupport.send(mockMvc, adminToken, "menu-items", "validate", MENU, 200);

        assertThat(summary(validated)).isEqualTo(summary(3, 0, 0, 1));
        assertThat(count("SELECT COUNT(*) FROM [meal_catalog] WHERE [name] LIKE 'T34%'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM [catalog_categories] WHERE [name] LIKE 'T34%'")).isZero();

        var applied = ImportTestSupport.send(mockMvc, adminToken, "menu-items", "apply", MENU, 200);

        assertThat(summary(applied)).isEqualTo(summary(3, 0, 0, 1));
        assertThat(notes(applied)).containsExactlyInAnyOrder(
                "POPUPS isn't imported: the system doesn't have choice groups yet.",
                "New department: T34 TOASTIES (under Light meals).",
                "New department: T34 HOT DRINKS (under Beverages).",
                "Rows in the MODIFY department are modifiers, which the system doesn't have yet: they were skipped.");
        assertThat(jdbc.queryForList("""
                SELECT m.[name], m.[price], c.[name] AS department, c.[group_code], m.[station], m.[active]
                FROM [meal_catalog] m JOIN [catalog_categories] c ON c.[id] = m.[category_id]
                WHERE m.[name] LIKE 'T34%' ORDER BY m.[name]""")).containsExactly(
                Map.of("name", "T34 Beef stew", "price", new BigDecimal("85.00"), "department", "Set meals",
                        "group_code", "SET_MEALS", "station", "KITCHEN", "active", true),
                Map.of("name", "T34 Cappuccino", "price", new BigDecimal("32.50"), "department", "T34 HOT DRINKS",
                        "group_code", "BEVERAGES", "station", "BAR", "active", true),
                Map.of("name", "T34 Toastie", "price", new BigDecimal("45.00"), "department", "T34 TOASTIES",
                        "group_code", "LIGHT_MEALS", "station", "KITCHEN", "active", true));
        assertThat(count("SELECT COUNT(*) FROM [meal_catalog] WHERE [name] = 'T34 No onion'")).isZero();
    }

    @Test
    void menuItems_aReimportMatchesNameWithinDepartment_updatesThePrice_andDuplicatesNothing() throws Exception {
        ImportTestSupport.send(mockMvc, adminToken, "menu-items", "apply", MENU, 200);
        jdbc.update("UPDATE [meal_catalog] SET [description] = 'Kept', [low_stock_units] = 3 WHERE [name] = 'T34 Toastie'");

        var same = ImportTestSupport.send(mockMvc, adminToken, "menu-items", "apply", MENU, 200);
        assertThat(summary(same)).isEqualTo(summary(0, 0, 3, 1));

        // No GROUP: the department is found in the one group that has it.
        var changed = ImportTestSupport.send(mockMvc, adminToken, "menu-items", "apply", """
                ITEM;SELLING PRICE VAT INCL;DTAB
                t34 toastie;49,50;t34 toasties
                T34 Flat white;34;T34 HOT DRINKS
                """, 200);

        assertThat(summary(changed)).isEqualTo(summary(1, 1, 0, 0));
        assertThat(notes(changed)).isEmpty();
        assertThat(count("SELECT COUNT(*) FROM [meal_catalog] WHERE [name] LIKE 'T34 toastie'")).isEqualTo(1);
        assertThat(count("SELECT COUNT(*) FROM [catalog_categories] WHERE [name] LIKE 'T34%'")).isEqualTo(2);
        assertThat(jdbc.queryForMap("SELECT [name], [price], [description], [low_stock_units] FROM [meal_catalog] "
                + "WHERE [name] LIKE 't34 toastie'")).isEqualTo(Map.of("name", "t34 toastie",
                "price", new BigDecimal("49.50"), "description", "Kept", "low_stock_units", 3));
        assertThat(jdbc.queryForObject("SELECT c.[group_code] FROM [meal_catalog] m JOIN [catalog_categories] c "
                + "ON c.[id] = m.[category_id] WHERE m.[name] = 'T34 Flat white'", String.class)).isEqualTo("BEVERAGES");
    }

    @Test
    void menuItems_aFileWithErrors_savesNothing_andListsEveryErrorWithItsRow() throws Exception {
        var body = ImportTestSupport.send(mockMvc, adminToken, "menu-items", "apply", """
                ITEM,SELLING PRICE VAT INCL,DTAB,GROUP
                T34 Good,10,T34 GOOD DEPT,
                T34 Free,,T34 GOOD DEPT,
                T34 Odd price,"1,250.00",T34 GOOD DEPT,
                T34 Negative,-5,T34 GOOD DEPT,
                T34 In a group,10,Light meals,
                ,10,T34 GOOD DEPT,
                T34 Good,12,t34 good dept,
                T34 Wine,90,T34 WINES,ALCOHOL
                """, 400);

        assertThat(errors(body)).containsExactly(
                "3: SELLING PRICE VAT INCL is missing",
                "4: SELLING PRICE VAT INCL '1,250.00' has both a dot and a comma: use one decimal mark, e.g. 1250.00",
                "5: SELLING PRICE VAT INCL: price cannot be negative",
                "6: 'Light meals' is a group, not a department: put the item in a department under it",
                "7: ITEM is missing",
                "8: 'T34 Good' in T34 GOOD DEPT is also in row 2",
                "9: GROUP 'ALCOHOL' must be one of SET MEALS, LIGHT MEALS, BEVERAGES");
        assertThat(count("SELECT COUNT(*) FROM [meal_catalog] WHERE [name] LIKE 'T34%'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM [catalog_categories] WHERE [name] LIKE 'T34%'")).isZero();
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }
}
