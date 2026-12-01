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
import java.util.List;
import java.util.Map;

import static com.optimumscs.pos.imports.ImportTestSupport.errors;
import static com.optimumscs.pos.imports.ImportTestSupport.summary;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T3-4 step 4: recipes per menu item, kept on a component of the item's name with a batch of one portion, linked to
 * the item, through the component, menu and recipe services. A valid file validates and applies and the light meal is
 * then stock-tracked; a re-import updates and doesn't duplicate; unknown stock items and menu items are refused with
 * the row; a file with errors saves nothing; someone's batch recipe of the same name is never overwritten.
 */
@SpringBootTest
@AutoConfigureMockMvc
class ImportRecipesIntegrationTests {
    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        cleanUp();
        adminToken = AuthTestHelper.loginAsAdmin(mockMvc);
        ImportTestSupport.send(mockMvc, adminToken, "stock-items", "apply", """
                NAME,UNIT,COUNT SHEET
                T34 Bread,EACH,BAKERY
                T34 Cheddar,KG,DAIRY
                T34 Butter,KG,DAIRY
                """, 200);
        ImportTestSupport.send(mockMvc, adminToken, "menu-items", "apply", """
                ITEM,SELLING PRICE VAT INCL,DTAB
                T34 Toastie,45,T34 TOASTIES
                T34 Cheese plate,60,T34 TOASTIES
                """, 200);
    }

    @AfterEach
    void tearDown() {
        cleanUp();
    }

    private void cleanUp() {
        var components = "SELECT [id] FROM [component_catalog] WHERE [name] LIKE 'T34%'";
        var meals = "SELECT [id] FROM [meal_catalog] WHERE [name] LIKE 'T34%'";
        jdbc.update("DELETE FROM [recipe_lines] WHERE [recipe_id] IN (SELECT [id] FROM [recipes] WHERE [component_catalog_id] IN (" + components + "))");
        jdbc.update("DELETE FROM [recipes] WHERE [component_catalog_id] IN (" + components + ")");
        jdbc.update("DELETE FROM [meal_catalog_components] WHERE [meal_catalog_id] IN (" + meals + ") OR [component_catalog_id] IN (" + components + ")");
        jdbc.update("DELETE FROM [daily_meal_options] WHERE [meal_catalog_id] IN (" + meals + ")");
        jdbc.update("DELETE FROM [meal_catalog] WHERE [name] LIKE 'T34%'");
        jdbc.update("DELETE FROM [component_catalog] WHERE [name] LIKE 'T34%'");
        jdbc.update("DELETE FROM [catalog_categories] WHERE [name] LIKE 'T34%'");
        jdbc.update("DELETE FROM [ingredients] WHERE [name] LIKE 'T34%'");
    }

    private static final String RECIPES = """
            PLU ITEM,INGREDIENT,QUANTITY,UNIT ON MASTERFILE
            T34 Toastie,T34 Bread,2,EACH
            T34 Toastie,T34 Cheddar,"0,040",KG
            T34 Cheese plate,T34 Cheddar,0.120,
            """;

    @Test
    void aValidFile_validatesThenApplies_onAComponentOfTheItemsName_andTheLightMealIsTracked() throws Exception {
        var validated = ImportTestSupport.send(mockMvc, adminToken, "recipes", "validate", RECIPES, 200);

        assertThat(summary(validated)).isEqualTo(summary(2, 0, 0, 0));
        assertThat(validated.get("errors")).isEmpty();
        assertThat(count("SELECT COUNT(*) FROM [component_catalog] WHERE [name] LIKE 'T34%'")).isZero();

        var applied = ImportTestSupport.send(mockMvc, adminToken, "recipes", "apply", RECIPES, 200);

        assertThat(summary(applied)).isEqualTo(summary(2, 0, 0, 0));
        assertThat(recipe("T34 Toastie")).containsExactly(
                Map.of("batch_size", 1, "ingredient", "T34 Bread", "quantity", new BigDecimal("2.0000")),
                Map.of("batch_size", 1, "ingredient", "T34 Cheddar", "quantity", new BigDecimal("0.0400")));
        assertThat(count("""
                SELECT COUNT(*) FROM [meal_catalog_components] l
                JOIN [meal_catalog] m ON m.[id] = l.[meal_catalog_id] JOIN [component_catalog] c ON c.[id] = l.[component_catalog_id]
                WHERE m.[name] = c.[name] AND m.[name] LIKE 'T34%'""")).isEqualTo(2);
        var toastie = jdbc.queryForObject("SELECT [id] FROM [meal_catalog] WHERE [name] = 'T34 Toastie'", Long.class);
        mockMvc.perform(get("/admin/meal-catalog/" + toastie + "/stock-review").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.tracked").value(true));
    }

    @Test
    void aReimport_changesNothing_thenReplacesAnItemsLines_withoutDuplicating() throws Exception {
        ImportTestSupport.send(mockMvc, adminToken, "recipes", "apply", RECIPES, 200);

        var same = ImportTestSupport.send(mockMvc, adminToken, "recipes", "apply", RECIPES, 200);
        assertThat(summary(same)).isEqualTo(summary(0, 0, 2, 0));

        var changed = ImportTestSupport.send(mockMvc, adminToken, "recipes", "apply", """
                PLU ITEM;INGREDIENT;QUANTITY
                t34 toastie;T34 Cheddar;0,05
                t34 toastie;t34 butter;0,01
                """, 200);

        assertThat(summary(changed)).isEqualTo(summary(0, 1, 0, 0));
        assertThat(recipe("T34 Toastie")).extracting(row -> row.get("ingredient") + " " + row.get("quantity"))
                .containsExactly("T34 Butter 0.0100", "T34 Cheddar 0.0500");
        assertThat(recipe("T34 Cheese plate")).hasSize(1);
        assertThat(count("SELECT COUNT(*) FROM [component_catalog] WHERE [name] LIKE 'T34%'")).isEqualTo(2);
        assertThat(count("SELECT COUNT(*) FROM [meal_catalog_components] l JOIN [meal_catalog] m ON m.[id] = l.[meal_catalog_id] "
                + "WHERE m.[name] = 'T34 Toastie'")).isEqualTo(1);
    }

    @Test
    void unknownStockItemsAndMenuItems_andOtherErrors_areRefusedWithTheirRows_andNothingIsSaved() throws Exception {
        var body = ImportTestSupport.send(mockMvc, adminToken, "recipes", "apply", """
                PLU ITEM,INGREDIENT,QUANTITY,UNIT ON MASTERFILE
                T34 Toastie,T34 Bread,2,EACH
                T34 Toastie,T34 Truffle,0.001,KG
                T34 Burger,T34 Bread,1,EACH
                T34 Toastie,T34 Cheddar,40,G
                T34 Toastie,T34 Butter,0,KG
                T34 Toastie,,1,KG
                T34 Toastie,t34 bread,3,EACH
                """, 400);

        assertThat(errors(body)).containsExactly(
                "3: The stock item 'T34 Truffle' doesn't exist: import stock items first",
                "4: The menu item 'T34 Burger' doesn't exist: import menu items first",
                "5: UNIT ON MASTERFILE 'G' isn't the unit of 'T34 Cheddar' (KG): give QUANTITY in KG",
                "6: QUANTITY must be more than 0",
                "7: INGREDIENT is missing",
                "8: 'T34 Bread' for 'T34 Toastie' is also in row 2");
        assertThat(count("SELECT COUNT(*) FROM [component_catalog] WHERE [name] LIKE 'T34%'")).isZero();
        assertThat(count("SELECT COUNT(*) FROM [meal_catalog_components] l JOIN [meal_catalog] m ON m.[id] = l.[meal_catalog_id] "
                + "WHERE m.[name] LIKE 'T34%'")).isZero();
    }

    @Test
    void aBatchRecipeOfTheSameName_isNeverOverwritten() throws Exception {
        var component = jdbc.queryForObject("INSERT INTO [component_catalog] ([name], [extra_price], [active]) "
                + "OUTPUT inserted.[id] VALUES ('T34 Toastie', 0, 1)", Long.class);
        var recipe = jdbc.queryForObject("INSERT INTO [recipes] ([component_catalog_id], [batch_size]) OUTPUT inserted.[id] "
                + "VALUES (?, 10)", Long.class, component);
        jdbc.update("INSERT INTO [recipe_lines] ([recipe_id], [ingredient_id], [quantity]) "
                + "SELECT ?, [id], 1.5 FROM [ingredients] WHERE [name] = 'T34 Cheddar'", recipe);

        var body = ImportTestSupport.send(mockMvc, adminToken, "recipes", "apply", RECIPES, 400);

        assertThat(errors(body)).containsExactly(
                "2: The component 'T34 Toastie' has a recipe for a batch of 10 portions: change it on the recipe screen");
        assertThat(recipe("T34 Toastie")).containsExactly(
                Map.of("batch_size", 10, "ingredient", "T34 Cheddar", "quantity", new BigDecimal("1.5000")));
        assertThat(count("SELECT COUNT(*) FROM [component_catalog] WHERE [name] = 'T34 Cheese plate'")).isZero();
    }

    private List<Map<String, Object>> recipe(String component) {
        return jdbc.queryForList("""
                SELECT r.[batch_size], i.[name] AS ingredient, l.[quantity]
                FROM [recipes] r JOIN [component_catalog] c ON c.[id] = r.[component_catalog_id]
                JOIN [recipe_lines] l ON l.[recipe_id] = r.[id] JOIN [ingredients] i ON i.[id] = l.[ingredient_id]
                WHERE c.[name] = ? ORDER BY i.[name]""", component);
    }

    private int count(String sql) {
        return jdbc.queryForObject(sql, Integer.class);
    }
}
