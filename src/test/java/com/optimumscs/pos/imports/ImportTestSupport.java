package com.optimumscs.pos.imports;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.web.servlet.MockMvc;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** T3-4 tests: sending a CSV file to validate or apply, and reading the response. */
final class ImportTestSupport {
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ImportTestSupport() {
    }

    static JsonNode send(MockMvc mockMvc, String token, String type, String action, String file, int expected) throws Exception {
        var response = mockMvc.perform(multipart("/admin/imports/" + type + "/" + action)
                        .file(new MockMultipartFile("file", type + ".csv", "text/csv", file.getBytes(StandardCharsets.UTF_8)))
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().is(expected))
                .andReturn().getResponse();
        return MAPPER.readTree(response.getContentAsString());
    }

    static Map<String, Integer> summary(JsonNode body) {
        var summary = body.get("summary");
        return Map.of("create", summary.get("create").asInt(), "update", summary.get("update").asInt(),
                "unchanged", summary.get("unchanged").asInt(), "skipped", summary.get("skipped").asInt());
    }

    static Map<String, Integer> summary(int create, int update, int unchanged, int skipped) {
        return Map.of("create", create, "update", update, "unchanged", unchanged, "skipped", skipped);
    }

    /** "row: message" for every error, in order. */
    static List<String> errors(JsonNode body) {
        var list = new ArrayList<String>();
        body.get("errors").forEach(error -> list.add(error.get("row").asText() + ": " + error.get("message").asText()));
        return list;
    }

    static List<String> notes(JsonNode body) {
        var list = new ArrayList<String>();
        body.get("notes").forEach(note -> list.add(note.asText()));
        return list;
    }
}
