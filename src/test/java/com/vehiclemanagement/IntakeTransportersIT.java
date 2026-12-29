package com.vehiclemanagement;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** A number on an intake entry that belongs to a transporter is marked as theirs. */
class IntakeTransportersIT extends ApiTest {

    private String token;
    private long ramesh;

    @BeforeEach
    void reset() {
        resetDomainData();
        token = staff();
        ramesh = idOf(post("/api/transporters", token, body("name", "Ramesh Sharma",
                "firm_name", "Sharma Roadlines",
                "mobiles", List.of("9876500001", "9876500002", "9876500003", "9876500004"))));
    }

    private long entry(String reportedMobile) {
        MultiValueMap<String, Object> form = new LinkedMultiValueMap<>();
        form.add("reported_mobile", reportedMobile);
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.MULTIPART_FORM_DATA);
        headers.setBearerAuth(token);
        ResponseEntity<JsonNode> r = rest.exchange("/api/intake/photos", HttpMethod.POST,
                new HttpEntity<>(form, headers), JsonNode.class);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.ACCEPTED);
        return idOf(r);
    }

    private static List<String> described(JsonNode marks) {
        List<String> out = new ArrayList<>();
        marks.forEach(m -> out.add(m.get("mobile").asText() + " " + m.get("name").asText()
                + (m.hasNonNull("firm_name") ? " (" + m.get("firm_name").asText() + ")" : "")));
        return out;
    }

    private List<String> listed(String tab, long id) {
        for (JsonNode row : get("/api/intake?tab=" + tab + "&page_size=100", token).getBody()
                .get("items")) {
            if (row.get("id").asLong() == id) {
                return described(row.get("transporters"));
            }
        }
        throw new AssertionError("intake " + id + " is not listed under " + tab);
    }

    @Test
    @DisplayName("each of a transporter's four numbers is marked on the worklist")
    void every_number_is_marked() {
        for (String number : new String[]{"9876500001", "9876500002", "9876500003", "9876500004"}) {
            assertThat(listed("ALL", entry(number))).as(number)
                    .containsExactly(number + " Ramesh Sharma (Sharma Roadlines)");
        }
    }

    @Test
    @DisplayName("an unknown number, and a badly formed one, are not marked")
    void other_numbers_are_not() {
        assertThat(listed("ALL", entry("9876599999"))).isEmpty();
        assertThat(listed("ALL", entry("98765"))).isEmpty();
    }

    @Test
    @DisplayName("the number is recognised however the sender wrote it")
    void formats() {
        for (String raw : new String[]{"+91 98765 00001", "09876500001", "98765-00001"}) {
            assertThat(listed("ALL", entry(raw))).as(raw)
                    .containsExactly("9876500001 Ramesh Sharma (Sharma Roadlines)");
        }
    }

    @Test
    @DisplayName("a retired transporter is not marked, and is again once restored")
    void retired_is_not_marked() {
        long id = entry("9876500001");
        post("/api/transporters/" + ramesh + "/retire", token, null);
        assertThat(listed("ALL", id)).isEmpty();
        post("/api/transporters/" + ramesh + "/restore", token, null);
        assertThat(listed("ALL", id)).hasSize(1);
    }

    @Test
    @DisplayName("a change to the transporter shows on the next load")
    void changes_show_at_once() {
        long id = entry("9876500001");
        put("/api/transporters/" + ramesh, token, body("name", "Ramesh Sharma",
                "mobiles", List.of("9876500009")));
        assertThat(listed("ALL", id)).isEmpty();
        assertThat(listed("ALL", entry("9876500004"))).as("a number dropped from the record")
                .isEmpty();
        assertThat(listed("ALL", entry("9876500009"))).hasSize(1);
    }

    @Test
    @DisplayName("every number on an entry is looked at: saved, company and typed ones")
    void every_number_is_looked_at() {
        long id = entry("9899999999");
        ResponseEntity<JsonNode> saved = patch("/api/intake/" + id, token,
                body("mobiles", List.of("9876500004"), "company_mobile", "9876500001"));
        assertThat(described(saved.getBody().get("transporters")))
                .containsExactly("9876500004 Ramesh Sharma (Sharma Roadlines)",
                        "9876500001 Ramesh Sharma (Sharma Roadlines)");
        assertThat(described(get("/api/intake/" + id, token).getBody().get("summary")
                .get("transporters"))).hasSize(2);
    }

    @Test
    @DisplayName("an entry that became a vehicle is still marked")
    void completed_entries_are_marked() {
        long id = entry("9876500001");
        ResponseEntity<JsonNode> done = post("/api/intake/" + id + "/complete", token,
                body("driver_mobile", "9876500001", "capacity", "9 MT"));
        assertThat(done.getStatusCode()).as("%s", done.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(described(done.getBody().get("transporters"))).hasSize(1);
        assertThat(listed("COMPLETED", id)).hasSize(1);
    }

    @Test
    @DisplayName("the lookup behind the edit form names the transporter too")
    void the_lookup_names_the_transporter() {
        JsonNode found = get("/api/intake/lookup?mobile=9876500003&mobile=9876599999", token)
                .getBody();
        assertThat(found.get("transporters")).hasSize(1);
        assertThat(found.get("transporters").get(0).get("name").asText()).isEqualTo("Ramesh Sharma");
        assertThat(found.get("transporters").get(0).get("mobile").asText()).isEqualTo("9876500003");
        assertThat(get("/api/intake/lookup?mobile=9876599999", token).getBody()
                .get("transporters")).isEmpty();
    }
}
