# OrderTrail (Java)

Delivery SLA monitoring for an e-commerce or logistics team, in **Java 21 and Spring Boot 3.5**. Orders live in **PostgreSQL** (Amazon RDS), mapped with **Hibernate / Spring Data JPA**. Carrier tracking events live in **Amazon DynamoDB** and arrive by **REST webhook or Kafka**. The service joins the two stores, decides each order's status (late, stuck, at risk, breached and so on), writes alerts back to DynamoDB, and reports on-time rates per warehouse and carrier. Every endpoint is protected by **OAuth2 JWT scopes**.

This is a port of the Python service [ordertrail](https://github.com/Snehithahub/ordertrail). It uses the same rules and the same DynamoDB item layout, so both can read the same table, and it is checked against the same answer key.

## Results (`results/bench.json`)

The Python seed script generates 20,000 orders and 86,372 events from known scenarios: on time, late, stuck, breached, at risk, returned, out-of-order and clock-skewed events. The Java scan reads all of them and is compared with that answer key.

| metric | Java (this repo) | Python, same data, same machine |
|---|---|---|
| orders / events scanned | 20,000 / 86,372 | 20,000 / 86,372 |
| scan time (median of 3) | **2.85 s** (~7,000 orders/s) | 7.99 s (~2,500 orders/s) |
| wrong statuses | 0 | 0 |
| alerts expected / stored / missed / false | 3,897 / 3,897 / 0 / 0 | 3,897 / 3,897 / 0 / 0 |

Both runs used local Docker (`postgres:16-alpine` and `amazon/dynamodb-local`) on a laptop, not AWS, with synthetic data. The Java scan uses virtual threads for the parallel DynamoDB calls, capped by a semaphore. The first run includes JIT warm-up (4.6 s).

## What it does

| endpoint | scope | what |
|---|---|---|
| `POST /orders` | `orders:write` | create an order (JPA, one transaction): warehouse and carrier must exist; `promised_by` = created time + carrier SLA hours |
| `POST /orders/{id}/cancel` | `orders:write` | cancel (Hibernate dirty checking writes the update); cancelled orders drop out of scans |
| `POST /events` | `events:write` | carrier webhook: event + order summary in **one DynamoDB transaction** with `attribute_not_exists`. A retry returns `200 duplicate`; the same id with different content returns `409` |
| Kafka `tracking-events` | n/a | same validation and the same idempotent write; poison messages go to `tracking-events.DLT`, transient errors retry with exponential backoff |
| `POST /scans` | `scans:run` | page orders from PostgreSQL (keyset pagination), batch-read events from DynamoDB, classify, upsert alerts (one per order per day, 30-day TTL) |
| `GET /orders/{id}`, `/alerts`, `/reports/sla` | `orders:read` | order with events and SLA, today's alerts, on-time rate and p50/p90 hours late by warehouse or carrier |
| `GET /health`, `/ready` | public | `/health` is process-only (what the load balancer checks); `/ready` checks PostgreSQL and DynamoDB |

| status | rule |
|---|---|
| `delivered_on_time` / `delivered_late` | delivered before or after `promised_by` (with hours late) |
| `breached` | promise passed, not delivered |
| `stuck` | open shipment with no event for 48 h |
| `at_risk` | 80% of the promised time used and not yet out for delivery |
| `not_shipped`, `returned`, `on_track` | as named |

Issues flagged on top of the status: events out of order (DELIVERED before SHIPPED), an event stamped before the order existed, and carrier exceptions.

## Design notes

- **Hibernate:** entities `CustomerOrder`, `Warehouse`, `Carrier` with lazy `@ManyToOne`. The scan never loads entities. It reads a JPQL constructor projection (`OrderRow`), so there are no N+1 queries and no persistence-context bloat on 20,000 rows. `ddl-auto=validate` checks the mappings against `schema.sql` at startup, and `open-in-view` is off.
- **Keyset pagination** on `(created_at, order_id)` instead of `OFFSET`, so every page is one range read on `orders_created_idx`. A test with 237 orders that share timestamps checks that every order comes back exactly once.
- **DynamoDB single table:** `ORDER#id / EVENT#id` (full event), `ORDER#id / SUMMARY` (compact event list, updated in the same transaction) and `ALERT#day / ORDER#id` (TTL). The summary item lets the scan use `BatchGetItem` with 100 orders per call instead of one `Query` per order. Unprocessed keys are retried with jittered backoff, and the client uses adaptive retries for throttling.
- **Security:** stateless resource server. Production validates tokens from the identity provider (`OT_JWT_ISSUER_URI`, e.g. Amazon Cognito); local runs can use an HS256 shared secret (`OT_JWT_SECRET`, 32+ bytes). Tokens are checked for signature, expiry and audience. Unknown paths are denied. Errors are RFC 9457 problem details and never echo input.
- **Observability:** an `X-Request-Id` is taken from the caller, or generated when missing or unsafe. It appears in every log line through the MDC and is returned in the response.

## Tests

`mvn verify` runs **44 tests**:

- **37 unit tests:**
  - SLA rules, including **3,000 orders generated by the Python service, which must get identical statuses and issues**.
  - JSON validation.
  - DynamoDB item layout and the unprocessed-key retry.
  - Security, with real signed tokens: no token, wrong scope, expired, wrong audience and forged signature are all rejected.
- **7 integration tests (Testcontainers):** real PostgreSQL, DynamoDB Local and Kafka cover:
  - Order creation.
  - The idempotent event lifecycle.
  - The transaction leaving no partial write.
  - Keyset pagination and cancelled orders.
  - Alert upserts across re-runs.
  - Kafka ingestion with redelivery and the dead-letter topic.

## Run locally

```bash
docker compose up -d db dynamodb kafka
mvn -B verify                                   # needs Docker for Testcontainers
export OT_JWT_SECRET=$(head -c 48 /dev/urandom | base64) OT_DDB_ENDPOINT=http://localhost:8042
java -jar target/ordertrail.jar                 # API on :8080
TOKEN=$(scripts/dev-token.sh "orders:read scans:run events:write")
curl -H "Authorization: Bearer $TOKEN" localhost:8080/orders/ORD-0000004
```

Benchmark: seed with the Python repo (`python scripts/seed.py --orders 20000`), copy its `results/expected.json` to `bench/expected.json`, then:

```bash
java -jar target/ordertrail.jar --spring.main.web-application-type=none --ordertrail.bench.key=bench/expected.json
```

## Deploying

The AWS layout is the same as the Python service: an ALB and an EC2 Auto Scaling group in private subnets, RDS PostgreSQL in database subnets, a DynamoDB gateway endpoint, and daily EBS snapshots. That Terraform lives in the [ordertrail](https://github.com/Snehithahub/ordertrail) repo, and this image is a drop-in container for it (port 8080, `/health` for the load balancer). It has not been deployed to a live AWS account.

## Layout

```
src/main/java/com/ordertrail/
  order/   JPA entities, Spring Data repositories, OrderService (@Transactional)
  event/   EventStore (DynamoDB: transactions, BatchGetItem, BatchWriteItem, TTL alerts)
  sla/     SlaRules, SlaSummary (pure, no I/O)
  scan/    ScanService (keyset pages -> parallel batch reads -> rules -> alerts)
  ingest/  EventIngestService, Kafka listener + dead-letter handling
  web/     controller, problem-detail errors, request-id filter
  config/  properties, DynamoDB client, Spring Security (JWT scopes)
  bench/   BenchRunner (answer-key comparison)
```
