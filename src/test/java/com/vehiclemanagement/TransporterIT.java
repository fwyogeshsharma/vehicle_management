package com.vehiclemanagement;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The transporters master: add, correct, retire, search, and what it refuses. */
class TransporterIT extends ApiTest {

    private String token;

    @BeforeEach
    void reset() {
        resetDomainData();
        token = staff();
    }

    private ResponseEntity<JsonNode> add(String name, String... mobiles) {
        return post("/api/transporters", token, body("name", name, "mobiles", List.of(mobiles)));
    }

    private long added(String name, String... mobiles) {
        ResponseEntity<JsonNode> r = add(name, mobiles);
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.CREATED);
        return idOf(r);
    }

    private static String problem(ResponseEntity<JsonNode> r) {
        JsonNode detail = r.getBody().get("detail");
        return detail.isArray() ? "[" + detail.get(0).get("loc").get(1).asText() + "] "
                + detail.get(0).get("msg").asText() : detail.asText();
    }

    private static List<String> numbers(JsonNode transporter) {
        List<String> out = new ArrayList<>();
        transporter.get("mobiles").forEach(m -> out.add(m.asText()));
        return out;
    }

    private List<String> names(String query) {
        List<String> out = new ArrayList<>();
        get("/api/transporters" + query, token).getBody().get("items")
                .forEach(t -> out.add(t.get("name").asText()));
        return out;
    }

    @Test
    @DisplayName("a transporter is added with the details the desk keeps, and read back")
    void add_and_read() {
        ResponseEntity<JsonNode> r = post("/api/transporters", token, body(
                "name", "  Ramesh Sharma ", "firm_name", "Sharma Roadlines",
                "mobiles", List.of("+91 98765 43210", "9876543211"),
                "address", "Transport Nagar, Jaipur", "notes", "Rings after 6"));
        assertThat(r.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        JsonNode t = r.getBody();
        assertThat(t.get("name").asText()).isEqualTo("Ramesh Sharma");
        assertThat(numbers(t)).containsExactly("9876543210", "9876543211");
        assertThat(t.get("firm_name").asText()).isEqualTo("Sharma Roadlines");
        assertThat(t.get("active").asBoolean()).isTrue();
        assertThat(t.get("recorded_by").asText()).isNotBlank();

        JsonNode again = get("/api/transporters/" + t.get("id").asLong(), token).getBody();
        assertThat(again.get("address").asText()).isEqualTo("Transport Nagar, Jaipur");
        assertThat(numbers(again)).containsExactly("9876543210", "9876543211");
        assertThat(names("")).containsExactly("Ramesh Sharma");
    }

    @Test
    @DisplayName("only the name and one number are needed; four are allowed, in the order given")
    void one_to_four_numbers() {
        ResponseEntity<JsonNode> one = add("Bare Minimum", "9876500001");
        assertThat(one.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(numbers(one.getBody())).containsExactly("9876500001");
        assertThat(one.getBody().get("firm_name").isNull()).isTrue();

        ResponseEntity<JsonNode> four = add("Busy Man", "9876500014", "9876500012", "9876500013",
                "9876500011");
        assertThat(numbers(four.getBody())).containsExactly("9876500014", "9876500012",
                "9876500013", "9876500011");
        assertThat(numbers(get("/api/transporters/" + idOf(four), token).getBody()))
                .as("kept in the order listed").containsExactly("9876500014", "9876500012",
                        "9876500013", "9876500011");
    }

    @Test
    @DisplayName("a fifth number is refused, and blank boxes do not count")
    void no_more_than_four() {
        assertThat(problem(add("Too Many", "9876500001", "9876500002", "9876500003",
                "9876500004", "9876500005")))
                .isEqualTo("[mobiles] A transporter can have at most 4 numbers.");
        ResponseEntity<JsonNode> withBlanks = post("/api/transporters", token, body("name", "Gaps",
                "mobiles", List.of("", "9876500001", " ", "9876500002")));
        assertThat(withBlanks.getStatusCode()).isEqualTo(HttpStatus.CREATED);
        assertThat(numbers(withBlanks.getBody())).containsExactly("9876500001", "9876500002");
    }

    @Test
    @DisplayName("a refused value is a field error naming the box and what was typed in it")
    void refusals_name_the_box() {
        assertThat(problem(add(" ", "9876500001"))).isEqualTo("[name] A transporter needs a name.");
        assertThat(problem(add("X"))).isEqualTo("[mobiles[0]] A transporter needs at least one number.");
        assertThat(problem(post("/api/transporters", token, body("name", "X"))))
                .isEqualTo("[mobiles] A transporter needs at least one number.");
        assertThat(problem(add("X", "12345")))
                .isEqualTo("[mobiles[0]] Mobile 1 \"12345\": Enter a valid 10-digit Indian mobile"
                        + " number (starting with 6-9).");
        assertThat(problem(add("X", "9876500001", "", "55")))
                .as("the box it was typed in, blank boxes counted")
                .isEqualTo("[mobiles[2]] Mobile 3 \"55\": Enter a valid 10-digit Indian mobile"
                        + " number (starting with 6-9).");
        assertThat(problem(add("X", "9876500001", "9876500002", "+91 98765 00001")))
                .isEqualTo("[mobiles[2]] Mobile 3 \"+91 98765 00001\": Already entered as mobile 1.");
        assertThat(problem(add("x".repeat(121), "9876500001")))
                .contains("[name]").contains("too long: 121 characters, at most 120.");
        assertThat(problem(post("/api/transporters", token, body("name", "X",
                "mobiles", List.of("9876500001"), "notes", "n".repeat(2001)))))
                .contains("[notes]").contains("at most 2000");
    }

    @Test
    @DisplayName("a number belongs to one transporter, in any of the four places, retired or not")
    void a_number_has_one_holder() {
        added("First", "9876500001", "9876500002", "9876500003", "9876500004");

        ResponseEntity<JsonNode> same = add("Second", "9876500001");
        assertThat(same.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        assertThat(problem(same)).isEqualTo("9876500001 already belongs to transporter First.");
        assertThat(add("Second", "9876500009", "9876500004").getStatusCode())
                .as("their fourth number, as the new one's second").isEqualTo(HttpStatus.CONFLICT);

        long second = added("Second", "9876500009");
        ResponseEntity<JsonNode> steal = put("/api/transporters/" + second, token,
                body("name", "Second", "mobiles", List.of("9876500009", "9876500003")));
        assertThat(steal.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);

        long first = jdbc.queryForObject("SELECT id FROM transporters WHERE name = 'First'",
                Long.class);
        post("/api/transporters/" + first + "/retire", token, null);
        assertThat(problem(add("Third", "9876500002"))).isEqualTo(
                "9876500002 already belongs to transporter First, who is retired. Restore them instead.");
    }

    @Test
    @DisplayName("correcting a record keeps its own numbers, and may reorder, drop or add them")
    void correcting() {
        long id = added("Ramesh", "9876500001", "9876500002");
        ResponseEntity<JsonNode> r = put("/api/transporters/" + id, token, body(
                "name", "Ramesh Sharma", "firm_name", "Sharma Roadlines",
                "mobiles", List.of("9876500001", "9876500002"), "notes", "moved"));
        assertThat(r.getStatusCode()).as("%s", r.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(r.getBody().get("name").asText()).isEqualTo("Ramesh Sharma");
        assertThat(r.getBody().get("firm_name").asText()).isEqualTo("Sharma Roadlines");

        ResponseEntity<JsonNode> swapped = put("/api/transporters/" + id, token,
                body("name", "Ramesh Sharma", "mobiles", List.of("9876500002", "9876500001")));
        assertThat(swapped.getStatusCode()).as("%s", swapped.getBody()).isEqualTo(HttpStatus.OK);
        assertThat(numbers(swapped.getBody())).as("two numbers swapping places")
                .containsExactly("9876500002", "9876500001");

        ResponseEntity<JsonNode> grown = put("/api/transporters/" + id, token, body(
                "name", "Ramesh Sharma",
                "mobiles", List.of("9876500002", "9876500001", "9876500007", "9876500008")));
        assertThat(numbers(grown.getBody())).hasSize(4);

        ResponseEntity<JsonNode> shrunk = put("/api/transporters/" + id, token,
                body("name", "Ramesh Sharma", "mobiles", List.of("9876500009")));
        assertThat(numbers(shrunk.getBody())).containsExactly("9876500009");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transporter_numbers", Long.class))
                .isEqualTo(1);

        assertThat(put("/api/transporters/999999", token,
                body("name", "X", "mobiles", List.of("9876500008"))).getStatusCode())
                .isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test
    @DisplayName("a refused correction changes nothing")
    void a_refused_correction_changes_nothing() {
        long id = added("Ramesh", "9876500001", "9876500002");
        added("Other", "9876500005");
        ResponseEntity<JsonNode> refused = put("/api/transporters/" + id, token,
                body("name", "Renamed", "mobiles", List.of("9876500001", "9876500005")));
        assertThat(refused.getStatusCode()).isEqualTo(HttpStatus.CONFLICT);
        JsonNode now = get("/api/transporters/" + id, token).getBody();
        assertThat(now.get("name").asText()).isEqualTo("Ramesh");
        assertThat(numbers(now)).containsExactly("9876500001", "9876500002");
    }

    @Test
    @DisplayName("retiring keeps the record, hides it from the active list, and can be undone")
    void retire_and_restore() {
        long id = added("Ramesh", "9876500001");
        added("Suresh", "9876500004");

        JsonNode retired = post("/api/transporters/" + id + "/retire", token, null).getBody();
        assertThat(retired.get("active").asBoolean()).isFalse();
        assertThat(numbers(retired)).as("still has its numbers").containsExactly("9876500001");
        assertThat(names("?active=true")).containsExactly("Suresh");
        assertThat(names("")).containsExactlyInAnyOrder("Ramesh", "Suresh");
        assertThat(names("?active=false")).containsExactly("Ramesh");

        assertThat(post("/api/transporters/" + id + "/restore", token, null).getBody()
                .get("active").asBoolean()).isTrue();
        assertThat(names("?active=true")).containsExactlyInAnyOrder("Ramesh", "Suresh");
    }

    @Test
    @DisplayName("search finds a name, a firm and any of the four numbers; sorting is a whitelist")
    void search_and_sort() {
        post("/api/transporters", token, body("name", "Ramesh Sharma", "firm_name",
                "Sharma Roadlines", "mobiles", List.of("9876500001", "9876500002", "9876500006",
                        "9876500007")));
        added("Zubair Khan", "9876500003");
        jdbc.update("UPDATE transporters SET firm_name = 'Khan Carriers' WHERE name = 'Zubair Khan'");

        assertThat(names("?q=ramesh")).containsExactly("Ramesh Sharma");
        assertThat(names("?q=carriers")).containsExactly("Zubair Khan");
        for (String number : new String[]{"9876500001", "9876500002", "9876500006", "9876500007"}) {
            assertThat(names("?q=" + number)).as(number).containsExactly("Ramesh Sharma");
        }
        assertThat(names("?q=nobody")).isEmpty();
        assertThat(names("?sort=-name")).containsExactly("Zubair Khan", "Ramesh Sharma");
        assertThat(get("/api/transporters?sort=password", token).getStatusCode())
                .isEqualTo(HttpStatus.UNPROCESSABLE_ENTITY);
    }

    @Test
    @DisplayName("the database itself allows four numbers and one holder, whoever is writing")
    void the_database_holds_the_rules() {
        long a = added("A", "9876500001");
        long b = added("B", "9876500002");
        assertThatThrownBy(() -> jdbc.update("INSERT INTO transporter_numbers VALUES (?, 5, ?)",
                a, "9876500009")).isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO transporter_numbers VALUES (?, 2, ?)",
                a, "9876500002")).as("another transporter's number")
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO transporter_numbers VALUES (?, 2, ?)",
                a, "5876500009")).as("not a mobile").isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("DELETE FROM transporters WHERE id = ?", b);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM transporter_numbers WHERE mobile = ?",
                Long.class, "9876500002")).as("numbers go with the record").isZero();
    }

    @Test
    @DisplayName("it needs a sign-in")
    void needs_sign_in() {
        assertThat(get("/api/transporters", null).getStatusCode()).isEqualTo(HttpStatus.UNAUTHORIZED);
        assertThat(post("/api/transporters", null,
                Map.of("name", "X", "mobiles", List.of("9876500001"))).getStatusCode())
                .isEqualTo(HttpStatus.UNAUTHORIZED);
    }
}
