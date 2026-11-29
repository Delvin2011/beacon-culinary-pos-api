package com.optimumscs.pos.reports;

import com.optimumscs.pos.support.AuthTestHelper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import com.optimumscs.pos.support.tenancy.SuiteCustomer;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T0-4a (contract section 6), T1-7: with no name in the receipt settings, statement reports print the customer's
 * name in the customer directory. A name saved in the receipt settings is printed as before.
 */
@SpringBootTest
@AutoConfigureMockMvc
class T04aBlankBusinessNameIntegrationTests {
    private static final String DAY = "2026-01-05";
    private static final String HEADER_BUSINESS = "$.sections[?(@.key == 'header')].items[?(@.label == 'Business')]";

    @Autowired
    private MockMvc mockMvc;
    @Autowired
    private JdbcTemplate jdbc;

    private String adminToken;

    @BeforeEach
    void setUp() throws Exception {
        setBusinessName(null);
        adminToken = AuthTestHelper.loginAsAdmin(mockMvc);
    }

    @AfterEach
    void tearDown() {
        setBusinessName(null);
    }

    @Test
    void withNoReceiptSettingsName_theCustomersDirectoryNameIsPrinted() throws Exception {
        xReading().andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.business.name").value(SuiteCustomer.NAME))
                .andExpect(jsonPath(HEADER_BUSINESS).isNotEmpty())
                .andExpect(jsonPath("$.sections[?(@.key == 'header')].items[?(@.label == 'Report')]").isNotEmpty());
    }

    @Test
    void theReceiptSettingsNameIsStillPrinted() throws Exception {
        setBusinessName("Canteen at Riverside Park");
        xReading().andExpect(status().isOk())
                .andExpect(jsonPath("$.meta.business.name").value("Canteen at Riverside Park"));
    }

    private ResultActions xReading() throws Exception {
        return mockMvc.perform(get("/admin/reports/x-reading?tradingDay=" + DAY).header("Authorization", "Bearer " + adminToken));
    }

    private void setBusinessName(String name) {
        jdbc.update("UPDATE [receipt_settings] SET [business_name] = ? WHERE [id] = 1", name);
    }
}
