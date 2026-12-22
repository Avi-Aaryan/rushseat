# RushSeat

**When 100 buyers click the same seat, who gets it?** Run the race, confirm the winning ticket, and replay the booking history to check the outcome.

Java 21 · Spring Boot 3 · JDBC · PostgreSQL 17 or H2 · JUnit 5

![A booked seat, one active hold, and the response times for 100 buyers](docs/demo.png)

## Try it in a minute

Use a JDK 21 installation and Maven 3.9+. The default configuration starts an in-memory H2 database and serves the UI on the loopback interface.

```sh
mvn clean verify
java -jar target/rushseat-1.0.0.jar
```

Open [127.0.0.1:8090](http://127.0.0.1:8090/). Select **C4**, move the slider to **100** and choose **Run race**. Expect one hold and 99 conflicts on a free seat. Export the per-buyer timings as CSV. Choose **Confirm booking** before the timer runs out. C4 stays booked. Try a second seat and wait 90 seconds to see it return to inventory.

The chart sorts service calls by duration. The p95 is the time at or below which 95% of those calls completed. The simulator launches virtual threads in one JVM, so the times include database contention and exclude HTTP round trips.

## What makes the result repeatable?

1. **Serialize writes for one seat.** [BookingService](src/main/java/dev/rushseat/BookingService.java) locks the row for the show and seat with `SELECT ... FOR UPDATE`. The service checks the deadline after acquiring the lock. A buyer waiting for a lock can cross that deadline.
2. **Remember both outcomes.** A receipt stores the result for each (show, seat, request ID). Repeating a successful request returns the original ticket and expiry. Repeating a failed request still returns a conflict, even after the seat becomes free.
3. **Commit the evidence with the change.** A seat update, its revisioned transition and the hold receipt share one transaction. If the transition insert fails, the inventory update rolls back.
4. **Check the history independently.** [HistoryAudit](src/main/java/dev/rushseat/HistoryAudit.java) replays recorded transitions for each seat. It flags revision gaps, mismatched tickets, late confirmations and impossible transitions such as two bookings in a row.

```mermaid
stateDiagram-v2
    [*] --> Available
    Available --> Held: Fresh request
    Held --> Available: 90 seconds elapsed
    Held --> Booked: Same ticket before deadline
    Booked --> Booked: Repeat confirmation
```

Reads display an expired hold as available. The next fresh hold or confirmation records the expiration. A replayed receipt is a record of the original outcome, so its ticket can already be stale.

## Drive the REST API

With `curl` and `jq`, start a show, race 100 buyers and confirm the winning hold.

```sh
base=http://127.0.0.1:8090/api/shows
show=$(curl -fsS -X POST "$base" | jq -r .id)
seat="$base/$show/seats/C4"
race=$(curl -fsS -X POST "$seat/race?buyers=100")
echo "$race" | jq '{winners, p50Ms, p95Ms}'
echo "$race" | jq '{ticket: .winningHold.ticket}' | \
  curl -fsS -X POST -H 'Content-Type: application/json' --data-binary @- "$seat/confirm"
curl -fsS "$base/$show/audit" | jq
```

The audit should return `{"valid":true,"transitions":2,"bookings":1,"issues":[]}`.

| Method | Path relative to `/api/shows` | Behavior |
| --- | --- | --- |
| POST | root | Creates a show with 48 seats and returns 201 |
| GET | `/{show}` | Gets seats and server time without exposing tickets |
| POST | `/{show}/seats/{code}/hold` | Requires a UUID in `Idempotency-Key`. Returns 200 for a hold or 409 for a conflict |
| POST | `/{show}/seats/{code}/confirm` | Takes `{"ticket":"<uuid>"}`. Returns 200 for the winning ticket or 409 for a stale or incorrect ticket |
| POST | `/{show}/seats/{code}/race?buyers=100` | Starts 2 to 100 contenders. Two races can run at once per process |
| GET | `/{show}/audit` | Replays the transition log and reports issues |

## Test with PostgreSQL

Use an empty, dedicated PostgreSQL database. Supply its credentials through the environment. The application creates the three tables in [schema.sql](src/main/resources/schema.sql) and retains test data between runs.

```sh
export SPRING_DATASOURCE_URL=jdbc:postgresql://localhost:5432/rushseat
export SPRING_DATASOURCE_USERNAME=runner
# Supply SPRING_DATASOURCE_PASSWORD through your environment.
mvn clean verify
java -jar target/rushseat-1.0.0.jar
```

The [nine JUnit tests](src/test/java/dev/rushseat/BookingTests.java) exercise both the service and HTTP controller. These checks passed locally with H2 and PostgreSQL 17.9.

| Scenario | Required result |
| --- | --- |
| 100 distinct buyers compete for a free seat | One winning ticket and one booking after confirmation |
| 40 concurrent requests use the same key | One original receipt, 39 replays and one transition |
| A replacement hold begins exactly at the deadline | The old ticket cannot confirm the new hold |
| Transition insert fails | The seat remains available at its original revision |
| History contains a gap or a second booking | The replay reports the inconsistency |

## Scope

This AI-assisted portfolio project is a local demonstration. It has no user authentication, payment system or retention job. The simulator returns the winning ticket to its operator. Keep it on loopback. A shared deployment would need authenticated ownership, bounded storage, a consistent clock across nodes and separate load tests over HTTP.
