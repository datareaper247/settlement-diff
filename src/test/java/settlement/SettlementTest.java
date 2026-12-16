package settlement;

import com.fasterxml.jackson.databind.JsonNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.*;

import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.boot.test.context.SpringBootTest.WebEnvironment.RANDOM_PORT;

@SpringBootTest(webEnvironment = RANDOM_PORT)
class SettlementTest {
    private static final String A = """
            {"ref":"A","currency":"EUR","minor":-150}
            """;
    private static final String B = """
            {"ref":"B","currency":"USD","minor":0}
            """;
    private final String batch = "/batches/" + UUID.randomUUID();

    @Autowired TestRestTemplate http;

    private int put(String path, String body) {
        var headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        return http.exchange(batch + path, HttpMethod.PUT, new HttpEntity<>(body, headers), String.class)
                .getStatusCode().value();
    }

    private JsonNode report(String query) {
        var response = http.getForEntity(batch + query, JsonNode.class);
        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
        return response.getBody();
    }

    @Test
    void distinguishesMissingFromEmpty() {
        assertThat(report("").get("status").asText()).isEqualTo("INCOMPLETE_FEED");
        assertThat(put("/ledger/1", "[" + A + "]")).isEqualTo(204);
        var pending = report("");
        assertThat(pending.has("breaks")).isFalse();
        assertThat(pending.get("processorRevision").isNull()).isTrue();
        assertThat(put("/processor/1", "[]")).isEqualTo(204);
        var gap = report("").get("breaks").get(0);
        assertThat(gap.get("reason").asText()).isEqualTo("LEDGER_ONLY");
        assertThat(gap.get("processor").isNull()).isTrue();
    }

    @Test
    void correctionsReplaceWholeStatementsAndHistoryRemainsReadable() {
        String both = "[" + A + "," + B + "]";
        assertThat(put("/ledger/2", both)).isEqualTo(204);
        assertThat(put("/ledger/2", "[" + B + "," + A + "]")).isEqualTo(204);
        assertThat(put("/ledger/2", "[]")).isEqualTo(409);
        assertThat(put("/processor/1", both.replace("EUR", "USD").replace(":0", ":1"))).isEqualTo(204);
        var original = report("");
        assertThat(original.get("status").asText()).isEqualTo("BREAKS");
        assertThat(original.get("breaks")).hasSize(2);
        assertThat(original.at("/breaks/0/ledger/ref").asText()).isEqualTo("A");
        assertThat(original.at("/breaks/1/reason").asText()).isEqualTo("MISMATCH");
        assertThat(put("/processor/4", both)).isEqualTo(204);
        assertThat(put("/processor/3", "[]")).isEqualTo(204);
        var latest = report("");
        assertThat(latest.get("matched").asInt()).isEqualTo(2);
        assertThat(latest.get("processorRevision").asInt()).isEqualTo(4);
        assertThat(latest.get("status").asText()).isEqualTo("MATCHED");
        assertThat(report("?ledger=2&processor=1")).isEqualTo(original);
    }

    @Test
    void rejectsNumbersInReferenceFields() {
        assertThat(put("/ledger/1", "[" + A.replace("\"A\"", "123") + "]")).isEqualTo(400);
    }

    @Test
    void refusesPartialRevisionPairs() {
        assertThat(http.getForEntity(batch + "?ledger=1", String.class).getStatusCode().value()).isEqualTo(400);
    }

    @Test
    void capsStatementSize() {
        var entries = java.util.stream.IntStream.rangeClosed(1, 1001)
                .mapToObj(i -> A.replace("A", "A" + i))
                .collect(java.util.stream.Collectors.joining(",", "[", "]"));
        assertThat(put("/ledger/1", entries)).isEqualTo(400);
    }

    @ParameterizedTest
    @ValueSource(strings = {"[null]", "[{}]", "null", "[] []", "[{\"ref\":\"A\",\"currency\":\"EUR\",\"minor\":1.5}]",
            "[{\"ref\":\"A\",\"currency\":\"EUR\",\"minor\":\"1\"}]", "[" + A + "," + A + "]"})
    void rejectsMalformedStatementsAtomically(String body) {
        assertThat(put("/ledger/1", body)).isEqualTo(400);
        assertThat(put("/ledger/1", "[]")).isEqualTo(204);
    }

    @Test
    void concurrentSubmissionsCannotOverwriteTheWinner() {
        var start = new CyclicBarrier(2);
        var first = race(start, A);
        var second = race(start, B);
        assertThat(new Integer[]{first.join(), second.join()}).containsExactlyInAnyOrder(204, 409);
        assertThat(put("/ledger/1", "[]")).isEqualTo(204);
        var gap = report("").at("/breaks/0");
        assertThat(gap.get("reason").asText()).isEqualTo("PROCESSOR_ONLY");
        assertThat(gap.at("/processor/ref").asText()).isEqualTo(first.join() == 204 ? "A" : "B");
    }

    private CompletableFuture<Integer> race(CyclicBarrier start, String entry) {
        return CompletableFuture.supplyAsync(() -> {
            try {
                start.await(5, java.util.concurrent.TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
            return put("/processor/1", "[" + entry + "]");
        });
    }
}
