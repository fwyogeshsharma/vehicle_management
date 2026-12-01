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
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** A waiting intake says which vehicles already have its numbers. */
class IntakeOnVehiclesIT extends ApiTest {

    private String token;
    private long companyTruck;
    private long ownTruck;

    @BeforeEach
    void reset() {
        resetDomainData();
        token = staff();
        companyTruck = vehicle(body("registration_number", "RJ14CA1111", "capacity", "9 MT",
                "driver_name", "Suresh", "driver_mobile", "9811100001",
                "driver_alt_mobile", "9811100002",
                "company_name", "Kumar Roadways", "company_mobile", "9811100003"));
        ownTruck = vehicle(body("capacity", "9 MT",
                "driver_name", "Mahesh", "driver_mobile", "9811100004"));
    }

    private long vehicle(Map<String, Object> request) {
        ResponseEntity<JsonNode> r = post("/api/vehicles/intake", token, request);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return idOf(r);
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

    /** The matches for one row as the worklist lists it: "number vehicle role active". */
    private List<String> listed(long id) {
        for (JsonNode row : get("/api/intake?tab=ALL&page_size=100", token).getBody().get("items")) {
            if (row.get("id").asLong() == id) {
                return described(row.get("on_vehicles"));
            }
        }
        throw new AssertionError("intake " + id + " is not listed");
    }

    private static List<String> described(JsonNode matches) {
        List<String> out = new ArrayList<>();
        matches.forEach(m -> out.add(m.get("mobile").asText() + " " + m.get("vehicle_id").asLong()
                + " " + m.get("role").asText() + " " + m.get("active").asBoolean()));
        return out;
    }

    @Test
    @DisplayName("every number on a vehicle counts: driver, driver's other, company")
    void every_number_on_a_vehicle_counts() {
        assertThat(listed(entry("9811100001")))
                .containsExactly("9811100001 " + companyTruck + " DRIVER true");
        assertThat(listed(entry("9811100002")))
                .containsExactly("9811100002 " + companyTruck + " DRIVER true");
        assertThat(listed(entry("9811100003")))
                .containsExactly("9811100003 " + companyTruck + " COMPANY true");
    }

    @Test
    @DisplayName("an owner-driver is reported once, and a +91 prefix still matches")
    void owner_driver_once() {
        long id = entry("+91 98111 00004");
        assertThat(listed(id)).containsExactly("9811100004 " + ownTruck + " DRIVER true");
        JsonNode match = get("/api/intake/" + id, token).getBody()
                .get("summary").get("on_vehicles").get(0);
        assertThat(match.get("name").asText()).isEqualTo("Mahesh");
        // No plate was given for this one.
        assertThat(match.hasNonNull("registration_number")).isFalse();
    }

    @Test
    @DisplayName("a retired vehicle is still reported, and marked")
    void retired_vehicles_are_marked() {
        delete("/api/vehicles/" + ownTruck, token);
        assertThat(listed(entry("9811100004")))
                .containsExactly("9811100004 " + ownTruck + " DRIVER false");
    }

    @Test
    @DisplayName("an unknown number matches nothing; a saved company number is checked too")
    void saved_numbers_are_checked() {
        long id = entry("9899999999");
        assertThat(listed(id)).isEmpty();
        ResponseEntity<JsonNode> saved = patch("/api/intake/" + id, token,
                body("company_mobile", "9811100003"));
        assertThat(described(saved.getBody().get("on_vehicles")))
                .containsExactly("9811100003 " + companyTruck + " COMPANY true");
        assertThat(listed(id)).hasSize(1);
    }

    @Test
    @DisplayName("a completed entry is not warned about its own vehicle")
    void completed_entries_are_not_warned() {
        long id = entry("9877700001");
        ResponseEntity<JsonNode> done = post("/api/intake/" + id + "/complete", token,
                body("driver_mobile", "9877700001", "capacity", "9 MT"));
        assertThat(done.getStatusCode()).as("%s", done.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(done.getBody().get("on_vehicles")).isEmpty();
        // A completed row is off the open list, so it is read on its own.
        assertThat(get("/api/intake/" + id, token).getBody().get("summary").get("on_vehicles"))
                .isEmpty();
        // The next report of the same number is warned.
        assertThat(listed(entry("9877700001"))).hasSize(1);
    }
}
