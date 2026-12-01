package com.optimumscs.pos.tenancy.crosscustomer;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.optimumscs.pos.support.AuthTestHelper;
import com.optimumscs.pos.support.TestStaffCleanup;
import com.optimumscs.pos.support.tenancy.CustomerMvc;
import com.optimumscs.pos.support.tenancy.MultiCustomerFixture;
import com.optimumscs.pos.support.tenancy.MultiCustomerIntegrationTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.context.WebApplicationContext;

import java.nio.charset.StandardCharsets;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;

/**
 * T3-4: a CSV import at one customer's address touches only that customer's database. The same files applied at alpha
 * leave bravo without the stock items, menu items, departments, people, invites or audit rows; applied at bravo
 * afterwards they are created there too (not "unchanged"), and alpha's rows are untouched. A validation at alpha
 * changes neither. docs/2026-11-27-cross-customer-tests.md
 */
class CrossCustomerImportIntegrationTests extends MultiCustomerIntegrationTest {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Autowired
    private WebApplicationContext context;

    private Side alpha;
    private Side bravo;
    private String marker;

    private record Side(String slug, MockMvc mvc, JdbcTemplate db, String adminToken) {
    }

    @BeforeEach
    void setUp() throws Exception {
        var fixture = MultiCustomerFixture.get();
        alpha = side(fixture, "alpha");
        bravo = side(fixture, "bravo");
        marker = "T34x " + Integer.toString(ThreadLocalRandom.current().nextInt(1 << 30), 36);
    }

    @AfterEach
    void tearDown() {
        for (var side : new Side[]{alpha, bravo}) {
            var db = side.db();
            var meals = "SELECT [id] FROM [meal_catalog] WHERE [name] LIKE '" + marker + "%'";
            db.update("DELETE FROM [daily_meal_options] WHERE [meal_catalog_id] IN (" + meals + ")");
            db.update("DELETE FROM [meal_catalog] WHERE [name] LIKE ?", marker + "%");
            db.update("DELETE FROM [catalog_categories] WHERE [name] LIKE ?", marker + "%");
            db.update("DELETE FROM [ingredients] WHERE [name] LIKE ?", marker + "%");
            db.update("DELETE FROM [count_sheet_categories] WHERE [name] LIKE ?", marker + "%");
            TestStaffCleanup.deleteByNamePrefix(db, marker);
        }
    }

    private Side side(MultiCustomerFixture fixture, String slug) throws Exception {
        var db = fixture.direct(slug);
        CustomerMvc.ensureAdmin(db);
        var mvc = CustomerMvc.at(context, slug);
        return new Side(slug, mvc, db, AuthTestHelper.loginAsAdmin(mvc));
    }

    @Test
    void anImportAtAlpha_isAlphasAlone_andTheSameFilesAtBravo_createBravosOwn() throws Exception {
        var stock = "NAME,UNIT,COUNT SHEET\n%1$s rice,KG,%1$s DRY\n%1$s eggs,EACH,%1$s DRY\n".formatted(marker);
        var menu = "ITEM,SELLING PRICE VAT INCL,DTAB\n%1$s toastie,45,%1$s TOASTIES\n".formatted(marker);
        var email = marker.replace(' ', '-').toLowerCase() + "@cross.test";
        var staff = "NAME,EMAIL,ROLE\n%s chef,%s,HEAD CHEF\n".formatted(marker, email);
        var alphaRuns = runs(alpha);
        var bravoRuns = runs(bravo);

        assertThat(send(alpha, "stock-items", "validate", stock).get("summary").get("create").asInt()).isEqualTo(2);
        assertThat(count(alpha, "ingredients") + count(bravo, "ingredients")).isZero();

        for (var file : new String[][]{{"stock-items", stock}, {"menu-items", menu}, {"staff", staff}}) {
            assertThat(send(alpha, file[0], "apply", file[1]).get("applied").asBoolean()).as(file[0]).isTrue();
        }

        assertThat(count(alpha, "ingredients")).isEqualTo(2);
        assertThat(count(alpha, "meal_catalog")).isEqualTo(1);
        assertThat(count(alpha, "catalog_categories")).isEqualTo(1);
        assertThat(count(alpha, "users")).isEqualTo(1);
        assertThat(runs(alpha)).isEqualTo(alphaRuns + 3);
        for (var table : new String[]{"ingredients", "meal_catalog", "catalog_categories", "users"}) {
            assertThat(count(bravo, table)).as("bravo's " + table).isZero();
        }
        assertThat(bravo.db().queryForObject("SELECT COUNT(*) FROM [users] WHERE [email] = ?", Integer.class, email)).isZero();
        assertThat(runs(bravo)).isEqualTo(bravoRuns);

        var atBravo = send(bravo, "stock-items", "apply", stock);
        assertThat(atBravo.get("summary").get("create").asInt()).as("bravo has never seen these").isEqualTo(2);
        var staffAtBravo = send(bravo, "staff", "apply", staff);
        assertThat(staffAtBravo.get("summary").get("create").asInt()).isEqualTo(1);
        assertThat(staffAtBravo.get("invites").get(0).get("staffId").asLong()).isEqualTo(
                bravo.db().queryForObject("SELECT [id] FROM [users] WHERE [email] = ?", Long.class, email));
        assertThat(count(alpha, "ingredients")).isEqualTo(2);
        assertThat(count(alpha, "users")).isEqualTo(1);
        assertThat(runs(alpha)).isEqualTo(alphaRuns + 3);
        assertThat(runs(bravo)).isEqualTo(bravoRuns + 2);
    }

    private JsonNode send(Side side, String type, String action, String file) throws Exception {
        var response = side.mvc().perform(multipart("/admin/imports/" + type + "/" + action)
                        .file(new MockMultipartFile("file", type + ".csv", "text/csv", file.getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + side.adminToken()))
                .andReturn().getResponse();
        assertThat(response.getStatus()).as(side.slug() + " " + type + " " + action + ": " + response.getContentAsString())
                .isEqualTo(200);
        return MAPPER.readTree(response.getContentAsString());
    }

    private int count(Side side, String table) {
        return side.db().queryForObject("SELECT COUNT(*) FROM [" + table + "] WHERE [name] LIKE ?", Integer.class, marker + "%");
    }

    private static int runs(Side side) {
        return side.db().queryForObject("SELECT COUNT(*) FROM [import_runs]", Integer.class);
    }
}
