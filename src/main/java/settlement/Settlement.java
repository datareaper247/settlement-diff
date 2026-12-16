package settlement;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.cfg.CoercionAction;
import com.fasterxml.jackson.databind.cfg.CoercionInputShape;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.Comparator;
import java.util.List;
import java.util.regex.Pattern;

@SpringBootApplication
@RestController
@RequestMapping("/batches/{batch}")
public class Settlement {
    public static void main(String[] args) {
        SpringApplication.run(Settlement.class, args);
    }

    private static final Pattern ID = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private final JdbcClient db;
    private final ObjectMapper json;

    Settlement(JdbcClient db, ObjectMapper json) {
        this.db = db;
        this.json = json;
    }

    @Bean
    static Jackson2ObjectMapperBuilderCustomizer strictStrings() {
        return builder -> builder.postConfigurer(mapper -> mapper.coercionConfigFor(String.class)
                .setCoercion(CoercionInputShape.Integer, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Float, CoercionAction.Fail)
                .setCoercion(CoercionInputShape.Boolean, CoercionAction.Fail));
    }

    record Entry(String ref, String currency, Long minor) {
        Entry {
            if (ref == null || !ID.matcher(ref).matches() || minor == null
                    || currency == null || !currency.matches("[A-Z]{3}")) {
                throw new IllegalArgumentException("Invalid entry");
            }
        }
    }

    @PutMapping("/{source:ledger|processor}/{revision}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void submit(@PathVariable String batch, @PathVariable String source, @PathVariable int revision,
                @RequestBody List<Entry> entries) throws JsonProcessingException {
        checkBatch(batch);
        if (revision < 1 || entries.size() > 1000 || entries.contains(null)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid revision or statement");
        }
        if (entries.stream().map(Entry::ref).distinct().count() != entries.size()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Duplicate reference");
        }
        entries.sort(Comparator.comparing(Entry::ref));
        String payload = json.writeValueAsString(entries);
        int inserted = db.sql("""
                insert into statement_revision (batch, source, revision, entries)
                values (?, ?, ?, ?::jsonb) on conflict do nothing
                """).params(batch, source, revision, payload).update();

        // A concurrent winner may only become visible in the next statement's snapshot.
        if (inserted == 0 && !db.sql("""
                select entries = ?::jsonb from statement_revision
                where batch = ? and source = ? and revision = ?
                """).params(payload, batch, source, revision).query(Boolean.class).single()) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Revision already has different entries");
        }
    }

    private static void checkBatch(String batch) {
        if (!ID.matcher(batch).matches()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Invalid batch identifier");
        }
    }

    @GetMapping(produces = "application/json")
    String report(@PathVariable String batch, @RequestParam(required = false) Integer ledger,
                  @RequestParam(required = false) Integer processor) {
        checkBatch(batch);
        if ((ledger == null) != (processor == null) || (ledger != null && (ledger < 1 || processor < 1))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Specify both positive revisions or neither");
        }
        return db.sql("select reconcile(?, ?, ?)::text")
                .param(batch).param(ledger).param(processor).query(String.class).single();
    }
}
