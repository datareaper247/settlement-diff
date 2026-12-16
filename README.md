# Settlement diff

A ledger says EUR 12.50. The processor reports EUR 12.05. Which statement changed, and can you still see the discrepancy after a correction?

Settlement diff compares two synthetic payment statements by reference. It keeps each revision so you can replay the comparison that opened an investigation.

## Run locally

Use Java 17, Maven and a disposable PostgreSQL 17 database. The application creates its table and replaces the comparison function on startup. Tests write to the same database under random batch IDs.

```sh
docker run --name settlement-db --rm -d -p 127.0.0.1:5432:5432 \
  -e POSTGRES_DB=settlement -e POSTGRES_PASSWORD=localtest postgres:17
export SPRING_DATASOURCE_PASSWORD=localtest
# Wait for PostgreSQL to accept connections.
mvn clean verify
java -jar target/settlement-diff-0.1.0.jar
```

With an existing disposable database, set `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME` and `SPRING_DATASOURCE_PASSWORD` instead. The tests start the HTTP server on a random port and exercise the real database.

## Trace a correction

In a second terminal, submit both statements and inspect the difference.

```sh
base=http://127.0.0.1:8080/batches/demo
submit() {
  curl -fsS -X PUT "$base/$1" -H 'Content-Type: application/json' \
    -d '[{"ref":"p7","currency":"EUR","minor":'"$2"'}]'
}

submit ledger/1 1250
submit processor/1 1205
curl -fsS "$base"
```

```json
{
  "status": "BREAKS",
  "ledgerRevision": 1,
  "processorRevision": 1,
  "matched": 0,
  "breaks": [{
    "reason": "MISMATCH",
    "ledger": {"ref": "p7", "currency": "EUR", "minor": 1250},
    "processor": {"ref": "p7", "currency": "EUR", "minor": 1205}
  }]
}
```

Submit a new processor statement. The latest report now shows one match. The second query still returns the original discrepancy.

```sh
submit processor/2 1250
curl -fsS "$base"
curl -fsS "$base?ledger=1&processor=1"
```

Stop the application with Ctrl+C. Run `docker stop settlement-db` to discard the example database.

## Statement contract

Each PUT replaces the entire source snapshot for comparison. Revisions are positive 32-bit integers local to each source. Gaps are allowed. A late revision is retained, and the highest number wins. GET reads both sides in one SQL statement. Supply both revision numbers to repeat a comparison under the current matching rules.

| Input | Result |
| --- | --- |
| New revision or identical retry in any row order | 204 |
| Changed entries under an existing revision | 409. Investigate the source and send a new revision for a correction. |
| Duplicate reference or invalid entry | 400. The entire statement is rejected. |
| Either requested statement absent | INCOMPLETE_FEED with null for the missing revision |
| Explicit empty array | Complete statement with zero entries |
| Reference on one side only | LEDGER_ONLY or PROCESSOR_ONLY |
| Same reference, different currency or amount | MISMATCH |

Batch IDs and references use 1 to 64 ASCII letters, digits, underscores or hyphens. Matching is case-sensitive. Amounts are signed 64-bit integers in minor units. Both sources must agree on the scale. Currency is a three-letter uppercase label. There is no exchange rate conversion or currency registry lookup.

## Boundaries

The [query](src/main/resources/schema.sql) expands two JSONB arrays and performs a full outer join. A primary key arbitrates concurrent uploads. Keeping one row per statement makes each write atomic and keeps retries simple. The cost is parsing both snapshots on every read.

This local exercise accepts up to 1,000 unique references per statement. Split payments need a different matching key. The server binds to loopback, has no authentication and checks the entry count after JSON decoding. Use synthetic data only. Large or untrusted feeds would need request limits before parsing, access controls and a retention policy.
