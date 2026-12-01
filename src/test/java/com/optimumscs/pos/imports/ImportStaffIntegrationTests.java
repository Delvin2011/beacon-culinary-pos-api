package com.optimumscs.pos.imports;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.optimumscs.pos.support.AuthTestHelper;
import com.optimumscs.pos.support.TestStaffCleanup;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;

import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

import static com.optimumscs.pos.imports.ImportTestSupport.errors;
import static com.optimumscs.pos.imports.ImportTestSupport.summary;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T3-4 step 5: staff as invites, through the Staff screen's services. New people have no password or PIN and get a
 * set-up link, returned once in the apply response (a validation issues none); a re-import doesn't invite anyone
 * again, accepted or not; a file with errors saves nothing and lists every error with its row; no name or email
 * reaches the log.
 */
@SpringBootTest
@AutoConfigureMockMvc
@ExtendWith(OutputCaptureExtension.class)
class ImportStaffIntegrationTests {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String PREFIX = "T34 staff ";

    @Autowired private MockMvc mockMvc;
    @Autowired private JdbcTemplate jdbc;

    private String adminToken;
    private final String run = UUID.randomUUID().toString().substring(0, 8);
    private final String chefEmail = "t34-chef-" + run + "@example.com";
    private final String adminEmail = "t34-admin-" + run + "@example.com";

    @BeforeEach
    void setUp() throws Exception {
        TestStaffCleanup.deleteByNamePrefix(jdbc, PREFIX);
        adminToken = AuthTestHelper.loginAsAdmin(mockMvc);
    }

    @AfterEach
    void tearDown() {
        TestStaffCleanup.deleteByNamePrefix(jdbc, PREFIX);
    }

    private String file() {
        return """
                NAME,EMAIL,ROLE
                T34 staff Chef %s,%s,HEAD CHEF
                T34 staff Cashier %s,,CASHIER
                T34 staff Admin %s,%s,ADMIN
                """.formatted(run, chefEmail.toUpperCase(), run, run, adminEmail);
    }

    @Test
    void validate_issuesNoLink_andSavesNoOne_thenApply_createsInvitesWithoutPasswords(CapturedOutput output) throws Exception {
        var validated = ImportTestSupport.send(mockMvc, adminToken, "staff", "validate", file(), 200);

        assertThat(summary(validated)).isEqualTo(summary(3, 0, 0, 0));
        assertThat(validated.get("invites")).isEmpty();
        assertThat(people()).isZero();
        assertThat(invites()).isZero();

        var applied = ImportTestSupport.send(mockMvc, adminToken, "staff", "apply", file(), 200);

        assertThat(summary(applied)).isEqualTo(summary(3, 0, 0, 0));
        assertThat(applied.get("invites")).hasSize(3);
        assertThat(applied.get("invites").get(0).get("row").asInt()).isEqualTo(2);
        assertThat(applied.get("invites").get(0).get("name").asText()).isEqualTo("T34 staff Chef " + run);
        applied.get("invites").forEach(invite -> assertThat(invite.get("token").asText()).isNotBlank());
        assertThat(jdbc.queryForList("""
                SELECT [role], [email], [password], [pin_hash], [active] FROM [users] WHERE [name] LIKE ? ORDER BY [role]""",
                PREFIX + "%")).containsExactly(
                map("role", "ADMIN", "email", adminEmail, "password", null, "pin_hash", null, "active", true),
                map("role", "CASHIER", "email", null, "password", null, "pin_hash", null, "active", true),
                map("role", "HEAD_CHEF", "email", chefEmail, "password", null, "pin_hash", null, "active", true));
        assertThat(jdbc.queryForObject("""
                SELECT COUNT(*) FROM [user_invites] i JOIN [users] u ON u.[id] = i.[user_id]
                WHERE u.[name] LIKE ? AND i.[purpose] = 'STAFF_SETUP' AND i.[revoked_at] IS NULL AND i.[used_at] IS NULL""",
                Integer.class, PREFIX + "%")).isEqualTo(3);

        for (var secret : new String[]{"T34 staff Chef " + run, chefEmail, adminEmail,
                applied.get("invites").get(0).get("token").asText()}) {
            assertThat(output.getAll()).doesNotContainIgnoringCase(secret);
        }
    }

    @Test
    void aReimport_invitesNoOneAgain_acceptedOrNot_andAChangedRoleIsAnUpdate() throws Exception {
        var applied = ImportTestSupport.send(mockMvc, adminToken, "staff", "apply", file(), 200);
        accept(applied.get("invites").get(0).get("token").asText(), "Chef-pass-1", null);
        accept(applied.get("invites").get(1).get("token").asText(), null, "246813");
        var invitesBefore = invites();

        var same = ImportTestSupport.send(mockMvc, adminToken, "staff", "apply", file(), 200);

        assertThat(summary(same)).isEqualTo(summary(0, 0, 3, 0));
        assertThat(same.get("invites")).isEmpty();
        assertThat(invites()).isEqualTo(invitesBefore);
        assertThat(people()).isEqualTo(3);

        var changed = ImportTestSupport.send(mockMvc, adminToken, "staff", "apply", """
                NAME,EMAIL,ROLE
                T34 staff Chef %s,%s,STOCK ADMIN
                """.formatted(run, chefEmail), 200);

        assertThat(summary(changed)).isEqualTo(summary(0, 1, 0, 0));
        assertThat(jdbc.queryForObject("SELECT [role] FROM [users] WHERE [email] = ?", String.class, chefEmail))
                .isEqualTo("STOCK_ADMIN");
        assertThat(invites()).isEqualTo(invitesBefore);
    }

    @Test
    void aFileWithErrors_savesNoOne_andListsEveryErrorWithItsRow() throws Exception {
        var body = ImportTestSupport.send(mockMvc, adminToken, "staff", "apply", """
                NAME,EMAIL,ROLE
                T34 staff Good %1$s,t34-good-%1$s@example.com,STOCK CLERK
                ,t34-x-%1$s@example.com,CASHIER
                T34 staff Boss %1$s,,MANAGER
                T34 staff Chef %1$s,,HEAD CHEF
                T34 staff Again %1$s,T34-GOOD-%1$s@example.com,STOCK CLERK
                T34 staff Bad mail %1$s,not-an-email,STOCK ADMIN
                """.formatted(run), 400);

        var list = errors(body);
        assertThat(list).hasSize(5);
        assertThat(list.get(0)).isEqualTo("3: NAME is missing");
        assertThat(list.get(1)).isEqualTo("4: ROLE 'MANAGER' must be one of CASHIER, ADMIN, KITCHEN, STOCK CLERK, STOCK ADMIN, HEAD CHEF, BARISTA");
        assertThat(list.get(2)).startsWith("5: EMAIL: ");
        assertThat(list.get(3)).isEqualTo("6: EMAIL is also in row 2");
        assertThat(list.get(4)).startsWith("7: EMAIL: ");
        assertThat(body.get("invites")).isEmpty();
        assertThat(people()).isZero();
        assertThat(invites()).isZero();
    }

    private void accept(String token, String password, String pin) throws Exception {
        var body = new HashMap<String, Object>();
        body.put("token", token);
        body.put("password", password);
        body.put("pin", pin);
        mockMvc.perform(post("/auth/invites/accept").contentType(MediaType.APPLICATION_JSON)
                .content(MAPPER.writeValueAsString(body))).andExpect(status().isOk());
    }

    private int people() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM [users] WHERE [name] LIKE ?", Integer.class, PREFIX + "%");
    }

    private int invites() {
        return jdbc.queryForObject("SELECT COUNT(*) FROM [user_invites] i JOIN [users] u ON u.[id] = i.[user_id] "
                + "WHERE u.[name] LIKE ?", Integer.class, PREFIX + "%");
    }

    private static Map<String, Object> map(Object... pairs) {
        var map = new HashMap<String, Object>();
        for (var i = 0; i < pairs.length; i += 2) {
            map.put((String) pairs[i], pairs[i + 1]);
        }
        return map;
    }
}
