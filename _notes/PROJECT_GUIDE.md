# Hack4Hack: race-proof team formation API (project guide)

A guide to read before interviews. It explains what the project does, how it is built with Spring Boot, and **why** each decision was made.

**How to read it**
- Diagrams use Mermaid. They render on GitHub and in VS Code (with a Mermaid preview extension).
- Each part is marked **Built**, **Designed** (decided, code not finished), or **Planned**. Never describe a Designed or Planned item as finished in an interview.
- Everything marked "as of the last working session" must be re-checked against your repo before you rely on it.

---

## 1. The problem

A hackathon with 10,000 participants forms teams. People create teams, request to join, share invite codes, and watch a live "looking for teammates" board. **Hundreds of people click at the same second, and the system must stay correct.**

The hard requirements:
- One team per person per hackathon, and minimum and maximum team sizes.
- 50 people go for the last seat, and **exactly one** gets it (proved by an automated concurrency test).
- A retried request (double click, flaky network) never joins twice or creates two teams (**idempotency**).
- Real-time board, authentication, an audit log of every change, teammate suggestions, load test (p95 under 200 ms), CI, deployment.

**My goal:** a project for a fresher resume. So every part is built so that I can explain it, defend it, and measure it.

---

## 2. Tech stack and why

| Piece | Choice | Why |
|---|---|---|
| Language and framework | Java, Spring Boot 4 (Spring Framework 7) | The stack I want to be employable in. Widely used in industry. |
| Database | PostgreSQL | Real constraints, transactions, partial unique indexes, `ON CONFLICT`. The project's correctness rests on these. |
| Schema changes | Flyway-style versioned migrations (`V1__...sql`) | The schema is reproducible from scratch. Applied files must never be edited. |
| Data access | Spring JDBC: `NamedParameterJdbcTemplate` | I see the exact SQL and its order, which matters when correctness under concurrency is the point. |
| JSON | Jackson 3 (`tools.jackson...JsonMapper`) | Spring Boot 4 uses Jackson 3 by default. |
| Tests | JUnit 5, `@SpringBootTest` | Tests run against a real database, so constraints are exercised. |

---

## 3. Architecture

```mermaid
flowchart LR
    C[Client] --> CT["Controller<br/>HTTP only"]
    CT --> S["Service<br/>rules + transaction"]
    S --> R["Repositories<br/>SQL only"]
    R --> DB[("PostgreSQL")]
    CT -. exception .-> H["GlobalExceptionHandler"]
    S -. exception .-> H
    H --> C
```

Dependencies point one way: **controller to service to repository**. A controller never touches SQL, and a repository never decides a rule.

### Package layout

```
hack4hack_api
├── hackathon/        Hackathon, HackathonStatus, HackathonRepository, HackathonService,
│                     HackathonController, dto/HackathonResponse, exceptions
├── team/             Team, TeamStatus, TeamRepository, TeamService,
│                     dto/CreateTeamRequest, dto/TeamResponse, exceptions
└── common/
    ├── exception/    ApiException, ErrorResponse, GlobalExceptionHandler
    ├── idempotency/  Idempotency, IdempotencyRepository, RequestHasher, exception
    ├── audit/        AuditRepository
    └── outbox/       OutboxRepository
```
Everything must live **inside** `hack4hack_api`. Spring only scans the package of the main class and below, and a class outside it is silently ignored.

### What each layer is for

| Layer | Does | Does not |
|---|---|---|
| Controller | Reads the URL, headers, and body, validates the shape, calls the service, picks the success status | No rules, no SQL |
| Service | Business rules, the transaction boundary, deciding which exception to throw | No SQL text, no HTTP |
| Repository | One SQL statement per method, maps rows to Java records | No rules |
| DTO (request/response record) | The exact shape of JSON going in and out | Never the internal record |
| Exception handler | Turns exceptions into a consistent error body | No business logic |

---

## 4. Spring Boot concepts used (in simple words)

**Bean and dependency injection.** Classes marked `@Service`, `@Repository`, or `@RestController` are created **once** by Spring at startup (these objects are called *beans*). A class asks for what it needs in its **constructor**, and Spring passes it in. Nobody writes `new TeamService(...)`. Why constructor injection: the fields can be `final`, and the class can't exist half-built.

**`@Transactional`.** Spring wraps the method in a *proxy* that starts a transaction before it runs and commits when it returns normally. Facts to know:
- It rolls back on **unchecked** exceptions (`RuntimeException` and subclasses) by default, and not on checked ones.
- Calling a `@Transactional` method from another method **in the same class** skips the proxy, so no transaction starts.
- `readOnly = true` documents intent, and the database then rejects accidental writes. For one `SELECT` it isn't required.
- **Never catch an exception and carry on** inside a transactional method, or the transaction commits half-finished work. Catch, translate, and **rethrow**.
- Deferred constraints fire at **commit**, which happens after your method returns, so a `try/catch` inside the method can't see them.

**Exception handling.** `@RestControllerAdvice` makes one class apply to every controller, and `@ExceptionHandler(X.class)` marks the method for exception type `X`. Spring picks the **most specific** match. A handler for plain `Exception` is a catch-all, and it also swallows Spring's own client-error exceptions (unknown URL, wrong HTTP method) and turns them into 500s unless they have their own handlers.

**Binding annotations.** `@PathVariable` takes a piece of the URL, `@RequestHeader` takes a header, `@RequestBody` parses JSON, and `@Valid` runs the validation rules on the parsed object (`@NotBlank`, `@Size`). A parameter with **no** annotation is quietly treated as an optional query parameter and arrives as `null`. That was a real bug in this project.

**JdbcTemplate.**
- `query(...)` always returns a `List`, because the library can't know how many rows come back. I convert to `Optional` for primary-key lookups.
- `queryForObject(...)` throws if there's no row, so I use it only where exactly one row always comes back (`SELECT EXISTS(...)` and `INSERT ... RETURNING`).
- `update(...)` returns the number of rows changed. `claim` turns that 0-or-1 into a boolean.
- Values are passed as **named parameters**, never concatenated into the SQL, which prevents SQL injection.

**Java features used.** Records (immutable data holders with a generated constructor), `Optional` (a box that is either full or empty), lambdas (the row mapper is a function `(rs, rowNum) -> ...`), checked vs unchecked exceptions.

**Flyway.** Migrations run once, in order, at startup, and Flyway stores a checksum of each applied file. **Never edit an applied migration.** Changes go in a new file (V10, V11...).

**Jackson 3.** A `JsonMapper` bean is auto-configured and injected. Its exceptions are unchecked. `Instant` values serialize as ISO-8601 strings.

**Testing.** `@SpringBootTest` starts the whole application with the real database. `@Transactional` on a **test** rolls back at the end, so test data never stays.

---

## 5. Database design

```mermaid
erDiagram
    USERS ||--o{ HACKATHON_PARTICIPANTS : registers
    HACKATHONS ||--o{ HACKATHON_PARTICIPANTS : has
    HACKATHONS ||--o{ TEAMS : hosts
    TEAMS ||--o{ TEAM_MEMBERSHIPS : has
    USERS ||--o{ TEAM_MEMBERSHIPS : joins
    TEAMS ||--o{ TEAM_INVITES : issues
    TEAMS |o--o{ JOIN_REQUESTS : receives
    USERS ||--o{ JOIN_REQUESTS : sends
    USERS ||--o{ IDEMPOTENCY_KEYS : owns
    USERS ||--o{ USER_SKILLS : has
    SKILLS ||--o{ USER_SKILLS : describes
    TEAMS ||--o{ TEAM_REQUIRED_SKILLS : needs
    SKILLS ||--o{ TEAM_REQUIRED_SKILLS : describes

    TEAMS {
        uuid id PK
        uuid hackathon_id FK
        string name
        uuid leader_user_id
        enum status
        timestamptz created_at
        timestamptz finalized_at
    }
    TEAM_MEMBERSHIPS {
        uuid team_id PK
        uuid user_id PK
        uuid hackathon_id FK
        timestamptz joined_at
    }
    IDEMPOTENCY_KEYS {
        uuid user_id PK
        string idempotency_key PK
        string operation
        string request_hash
        int response_status
        jsonb response_body
        timestamptz completed_at
        timestamptz expires_at
    }
    AUDIT_LOGS {
        uuid id PK
        uuid actor_user_id
        uuid team_id
        uuid hackathon_id
        string action
        jsonb metadata
        timestamptz created_at
    }
    OUTBOX_EVENTS {
        uuid id PK
        string event_type
        string aggregate_type
        uuid aggregate_id
        jsonb event_payload
        timestamptz published_at
    }
```
`AUDIT_LOGS` and `OUTBOX_EVENTS` have **no foreign keys** on purpose (see the decisions below).

### The constraints that carry the project

| Constraint | What it enforces | Why it matters |
|---|---|---|
| `uq_membership_hackathon_user (hackathon_id, user_id)` | One team per person per hackathon | The race-proof guard for "already on a team" |
| `uq_teams_id_hackathon (id, hackathon_id)` | Lets other tables reference the pair | Enables the composite foreign key below |
| `fk_membership_team (team_id, hackathon_id)` | A membership's hackathon must match its team's | `hackathon_id` is deliberately duplicated so the **database** can enforce this |
| `fk_membership_participant (hackathon_id, user_id)` | A user must be registered for the hackathon | The database refuses non-participants, whatever the code does |
| `fk_team_leader_membership` (DEFERRABLE INITIALLY DEFERRED) | The leader must be a member | Teams and memberships reference each other, so the check waits until commit |
| `uq_pending_join_request` (partial: `WHERE status = 'PENDING'`) | One pending request per person per team | Old requests stay as history |
| `uq_hackathon_team_name_lower` (V10) | Team names unique per hackathon, ignoring case and spaces, ignoring cancelled teams | Needs an **index**, not a plain constraint, because it uses an expression and a `WHERE` |
| `team_invites.code_hash` is unique and hashed | The plaintext invite code is never stored | A database leak doesn't leak working codes |
| Audit trigger (updates and deletes refused) | Append-only history | A log that can be edited isn't a log |
| Idempotency check constraint | The three response columns are all empty or all filled | A half-saved result can't exist |

Other design points: `join_requests.team_id` is nullable with a snapshot column, so history survives a team's deletion. `users` uses soft delete (`deleted_at`), and the email index only covers active users.

---

## 6. The API that is built: `GET /api/v1/hackathons/{id}`

```mermaid
sequenceDiagram
    participant C as Client
    participant Ctl as HackathonController
    participant Svc as HackathonService
    participant Repo as HackathonRepository
    participant DB as PostgreSQL
    C->>Ctl: GET /api/v1/hackathons/{id}
    Ctl->>Svc: getHackathonById(id)
    Svc->>Repo: findById(id)
    Repo->>DB: SELECT ... WHERE id = :id
    DB-->>Repo: 0 or 1 row
    Repo-->>Svc: Optional of Hackathon
    alt row found
        Svc-->>Ctl: HackathonResponse
        Ctl-->>C: 200 JSON
    else empty
        Svc-->>Ctl: throws HackathonNotFoundException
        Ctl-->>C: 404 via GlobalExceptionHandler
    end
```

### Error handling: one format for every failure

```mermaid
flowchart TD
    E["Exception leaves a controller"] --> Q{"Which type?"}
    Q -- "ApiException (mine)" --> A["Its own status and code"]
    Q -- "Bad parameter type" --> B["400 INVALID_PARAMETER"]
    Q -- "Invalid body fields" --> V["400 VALIDATION_FAILED"]
    Q -- "Unreadable JSON" --> M["400 MALFORMED_REQUEST_BODY"]
    Q -- "Missing header" --> H["400 MISSING_HEADER"]
    Q -- "Unknown URL" --> N["404 ROUTE_NOT_FOUND"]
    Q -- "Wrong HTTP method" --> W["405 METHOD_NOT_ALLOWED"]
    Q -- "Anything else" --> X["500 generic body + full log entry with traceId"]
```

Error body: `{ "status", "code", "message", "traceId" }`.
- `code` is a constant for **programs** to match on. It never changes.
- `message` is for **people** and can be reworded freely. For a 4xx it says what to fix. For a 5xx it reveals nothing.
- `traceId` is for **investigators**. In the 500 case it's created once and written into both the log and the body, so a user's report leads to the exact stack trace.

---

## 7. The API being finished: `POST /api/v1/hackathons/{hackathonId}/teams` (create team)

**Contract.** The body holds only `name` and an optional `description`. Headers: authentication (a temporary `X-User-Id` stand-in) and `Idempotency-Key`. The server sets everything else: the leader is the caller, the status is `OPEN`, and the id and timestamps come from the database. Success is `201` with the team, including its `id`.

### The transaction, step by step

```mermaid
flowchart TD
    A["POST /teams"] --> U{"Active user?"}
    U -- "no" --> X0["401 UNKNOWN_USER"]
    U -- "yes" --> K{"Valid key?"}
    K -- "no" --> XK["400 INVALID_IDEMPOTENCY_KEY"]
    K -- "yes" --> B{"Claim idempotency key"}
    B -- "owned, same hash" --> R["Replay saved 201"]
    B -- "owned, different hash" --> X1["409 IDEMPOTENCY_KEY_REUSED"]
    B -- "claimed" --> C{"Hackathon exists?"}
    C -- "no" --> X2["404 HACKATHON_NOT_FOUND"]
    C -- "yes" --> D{"Registration open?"}
    D -- "no" --> X3["409 REGISTRATION_NOT_OPEN"]
    D -- "yes" --> E{"Participant?"}
    E -- "no" --> X4["403 NOT_A_PARTICIPANT"]
    E -- "yes" --> F{"Already on a team?"}
    F -- "yes" --> X5["409 USER_ALREADY_HAS_TEAM"]
    F -- "no" --> G{"Name taken?"}
    G -- "yes" --> X6["409 TEAM_NAME_EXISTS"]
    G -- "no" --> H["Insert team, then leader membership"]
    H -- "unique violation" --> X7["409 chosen by constraint name"]
    H --> I["Insert audit row and outbox row"]
    I --> J["Save response on the claim row"]
    J --> K["Commit, return 201"]
```
Any exception on the way out **rolls back everything**, including the claim, so a failed request leaves nothing behind and its key can be reused.

### Why the checks are not enough: the race

```mermaid
sequenceDiagram
    participant A as Request A
    participant B as Request B
    participant DB as PostgreSQL
    A->>DB: BEGIN, "is Alice on a team?" gives no
    B->>DB: BEGIN, "is Alice on a team?" gives no
    A->>DB: INSERT team, INSERT membership
    B->>DB: INSERT team, INSERT membership
    Note over B,DB: B waits: same (hackathon_id, user_id) as A's uncommitted row
    A->>DB: COMMIT
    DB-->>A: success, 201
    DB-->>B: unique violation, B's transaction rolled back
    Note over B: Service reads the constraint name and returns 409
```
Both checks pass because **each is true when it runs**, and a check only sees committed data. The **unique constraint** is the only thing that closes the gap, and **atomicity** makes sure the loser leaves nothing behind.

### Idempotency: the five situations

| Situation | What happens |
|---|---|
| First request finishes | Result is saved on the claim row in the same transaction, then commit |
| Retry after it finished | Replay: the same 201 and body, no business checks re-run |
| Retry while the first is running | The claim insert **waits** on the uncommitted row. If the first commits, replay. If it rolls back, the retry runs fresh |
| Same key, different request | Rejected with 409 `IDEMPOTENCY_KEY_REUSED`, using the stored request hash |
| Server crashes mid-request | Before commit the transaction rolls back (atomicity), claim included. After commit the result survives (durability), and a retry replays it |

The **request hash** is SHA-256 over the operation, the hackathon id, and the cleaned-up body. Each field is written with its length in front (`2:ab|1:c`), so `("ab","c")` and `("a","bc")` can never collide.

### Error codes for create-team

| Situation | Status | Code |
|---|---|---|
| Hackathon doesn't exist | 404 | `HACKATHON_NOT_FOUND` |
| Caller is missing from users or soft-deleted | 401 | `UNKNOWN_USER` |
| Not open for registration | 409 | `REGISTRATION_NOT_OPEN` |
| Not a participant | 403 | `NOT_A_PARTICIPANT` |
| Already on a team | 409 | `USER_ALREADY_HAS_TEAM` |
| Team name taken | 409 | `TEAM_NAME_EXISTS` |
| Key reused for a different request | 409 | `IDEMPOTENCY_KEY_REUSED` |
| Blank key or key over 255 characters | 400 | `INVALID_IDEMPOTENCY_KEY` |
| Missing header | 400 | `MISSING_HEADER` |
| Invalid or unreadable body | 400 | `VALIDATION_FAILED`, `MALFORMED_REQUEST_BODY` |

---

## 8. Concurrency concepts to be able to explain

- **Check-then-act race.** A rule is checked, then acted on, and another request changes the facts in between. Checking harder doesn't help. Let the database decide atomically (a constraint) or take a lock.
- **Atomicity is not "one at a time".** Atomicity means all-or-nothing. **Isolation** decides what concurrent transactions can see of each other. Postgres runs transactions **at the same time**.
- **READ COMMITTED (the default).** Each statement sees only data committed before it began. A check can't see a request that's still in progress, but a unique index entry exists the moment the insert runs.
- **A unique insert waits.** If a conflicting row is uncommitted, the second insert waits. If the first commits, the second fails. If the first rolls back, the second goes through. (Verified with two database sessions.)
- **An aborted transaction can't continue.** After any error, every statement fails until rollback. So you can't catch a duplicate-key error and carry on. Use `INSERT ... ON CONFLICT DO NOTHING` (no error is raised), or end the transaction and start a new one.
- **A count limit needs another tool.** "At most 4 members" isn't a uniqueness rule, so a constraint can't express it. That is the job of the join-request accept API (locking, or serializable isolation with retries).
- **Keep transactions short.** Locks and uncommitted rows are held until the end, and everyone who conflicts waits.

---

## 9. Decision log

### API and error design

| Decision | Chosen | Why | Trade-off |
|---|---|---|---|
| Data access | `JdbcTemplate` with explicit SQL | See exactly what runs and when. Direct access to partial indexes, `ON CONFLICT`, `RETURNING`. | More boilerplate than JPA. JPA is more common in job listings. |
| Internal record vs response DTO | Two separate records | A new column (a hash, internal notes) never leaks by default | A small mapping method |
| Lookup by primary key returns | `Optional` | Says "zero or one" honestly, and the caller can't use the value without handling empty | None. A `List` is used only for many-row searches. |
| Custom exceptions | Unchecked subclasses of an `ApiException` base | One handler serves them all. The type gives a stable code. Unchecked matches Spring's rollback default. | Each exception is a small file |
| Error code source | A **constant** I write, never a variable name | A code is a promise to other programs. Renaming a parameter must not change it. | A little more code |
| Error message | Tells the caller what to fix for 4xx, reveals nothing for 5xx | Helps clients, protects the system | |
| 500 body | Generic text plus `traceId`. Details only in the log. | Stack traces, SQL, and class names help attackers | Needs the log to investigate |
| Explicit 404 and 405 handlers | Added before relying on the catch-all | A catch-all otherwise turns client mistakes into 500s, and alerts depend on 4xx vs 5xx | |
| Timestamps | `Instant`, sent as ISO-8601 UTC. The database `now()` is the only clock. | Unambiguous, and one clock makes deadline comparisons agree | Frontend converts time zones |
| JSON style | camelCase, `null` for missing | A stable, predictable contract | |
| Status codes | 400 malformed, 401 unknown caller, 403 not allowed, 404 missing, 409 conflicts with current state | One rule applied everywhere | 409 vs 422 has no single right answer |
| Who is the leader | The authenticated caller, never the request body | Otherwise anyone could create a team in another user's name | Needs real login (a temporary header for now) |
| Fields the client can't set | Status, id, timestamps, leader | The server owns them | |
| Ids | Generated by the database, read back with `RETURNING` | One source of truth, and a response that shows what was stored | |

### Data and transactions

| Decision | Chosen | Why | Trade-off |
|---|---|---|---|
| Team names | Unique per hackathon, ignoring case and spaces, ignoring cancelled teams | The rule needs an expression and a `WHERE`, so a unique **index** | Needs a new migration (V10) |
| Name check in code | Done in SQL with the same expression as the index | Java's trim and lowercase don't behave exactly like Postgres's | |
| One team per person | Unique constraint on `(hackathon_id, user_id)` plus a check in code | The check gives a friendly message. Only the constraint is race-proof. | |
| Idempotency design | Claim the key **inside the same transaction** as the work (`ON CONFLICT DO NOTHING`) | Simple. A crash can't leave a stuck key. | A retry waits while the first is running. A separate-transaction design would answer immediately but needs recovery rules. |
| Idempotency key validation | Reject blank keys and keys over 255 characters before claiming them. Preserve each accepted key exactly. | Matches the database column and gives callers an actionable 400. | Clients must reuse the exact key. |
| Saving failures | Not saved | A business failure rolls everything back, so a corrected retry can run | |
| Request hash | Operation, hackathon id, and cleaned-up body, with length-prefixed fields | Distinguishes a retry from key reuse, and avoids collisions | |
| Audit log | Written **inside** the transaction. Metadata holds facts as they were then (the team name, the idempotency key). | The log can never disagree with reality, and a team can be renamed later | |
| Outbox | Row written in the transaction. A publisher delivers later. | Avoids the dual-write problem (lost or phantom events) | The publisher isn't built yet, so no "reliable delivery" claim |
| Registration open | Status is `REGISTRATION_OPEN` **and** the time is inside the window | The closing date closes a hackathon that still says "open" (nothing updates the status), but never opens a closed one | |
| Plain constraints on the schema | Composite foreign keys with `hackathon_id` duplicated | Lets the database enforce the rules | Deliberate denormalization |

### Product rules decided

| Rule | Decision |
|---|---|
| Invite code | Only creates a join request. It never joins directly. |
| Leader leaving | The leader chooses the successor. Fallback for system-driven cases: the earliest joiner. |
| When a team can change | Until it is finalized. The leader finalizes it, or it's finalized automatically when registration closes if the minimum size is met. |
| Minimum team size | Checked only at finalization |
| Pending requests | A person may have many. A cap is wanted (I suggested 5, not yet confirmed). |
| The board | Shows both teams with open seats and people without a team |
| Teams below the minimum at close | Proposed: cancelled, with members back on the people board (not yet confirmed) |
| Finalized teams | Proposed: frozen, with no joins, leaves, or removals (not yet confirmed) |

### Process decisions

| Decision | Why |
|---|---|
| Skipped the per-request trace-id filter for now | The core PS1 requirements matter more for the goal. It goes on the "one more week" list. |
| Temporary `X-User-Id` header | Lets me build the hard logic first. **Must never be deployed.** |
| Tests against a real database | Constraints and transactions are the whole point |
| Built one small API first | To learn the layers before the hard one |

---

## 10. Status

**Built (as of the last working session):** project foundation, get hackathon by id, the shared error layer, the idempotency repository with five tests, the request hasher, the team repository, and the audit and outbox repositories. All six planned create-team cases have been exercised manually.

**Finishing:** The participant, existing-membership, and duplicate-name checks in `TeamService.createTeam` now reject the intended cases on code review. The unused local variable can be removed while preserving the hackathon lookup. The shared handler already covers invalid bodies, unreadable JSON, and missing headers. The team controller binds the hackathon ID, both headers, and the JSON body. The body parameter has `@Valid`. The POST method uses the plural `/teams` route and returns HTTP 201 on success. Alice created a team in manual testing. Repeating the request with the same key returned the same body and left one team in the database. A fresh key with the same body returned 409 USER_ALREADY_HAS_TEAM. Reusing the original key with a changed team name returned 409 IDEMPOTENCY_KEY_REUSED. After Bob was added to users, his request without a hackathon registration returned NOT_A_PARTICIPANT. After registering, Bob tried the duplicate name and received TEAM_NAME_EXISTS. The service validates idempotency keys before the claim. Broader service and concurrency tests are pending. Flyway confirmed schema version 10 during the backend tests. The unknown-caller regression test exercises the controller and PostgreSQL with the security filters excluded and verifies 401 UNKNOWN_USER.

**Planned:** join request and accept (the seat-limit race), decline and withdraw, leave and leadership transfer, remove member, invites, finalization, the board, live updates, login, rate limiting, teammate suggestions (AI on top), the 10,000-user seed and load test, CI, the React UI, deployment, and the one-page design doc.

**What I can claim today:** a layered Spring Boot API, consistent error handling, manually verified create-team replay, a transactional audit trail, constraint-backed uniqueness.

**What I can't claim yet:** a passed concurrency test, load-test numbers, or reliable real-time delivery.

**With one more week:** a per-request trace id (filter plus logging context), cleanup of expired idempotency keys, the outbox publisher with retries, a chaos test that kills the server mid-request, rate limiting on invite codes, the `Allow` header on 405 responses.

---

## 11. Questions to be ready for

1. How do you guarantee one team per person per hackathon? *(constraint name, the timeline, rollback, 409)*
2. If the database enforces it, why check in code too? *(friendly error vs race-proof)*
3. Does a transaction prevent race conditions? *(atomicity vs isolation, READ COMMITTED)*
4. What is idempotency, and what happens on a retry, on a crash, on key reuse?
5. Why can't you catch a duplicate-key error and continue in the same transaction?
6. Why write the audit and outbox rows in the same transaction? *(dual-write problem)*
7. Unique constraint vs unique index? *(expressions and partial conditions)*
8. Why `JdbcTemplate` and not JPA? *(a trade-off, not a verdict)*
9. Why a separate response record? Why `Optional`? Why an unchecked custom exception?
10. What does a 500 return, and where does the detail go?
11. 401 vs 403 vs 409?
12. Why not take the leader's id from the body?
13. What would you do with one more week?

---

## 12. Running and testing

```
./mvnw spring-boot:run      # start the API (needs Postgres and the datasource settings in application.yaml)
./mvnw test                 # run the tests
```

The manual tests below assume Alice and Bob are registered for hackathon `aaaaaaaa-…` and Carol exists without a registration. When only Alice existed, Bob's request returned 500 because the idempotency claim violated `fk_idempotency_user`. The service now checks for an active caller before claiming or replaying a key.

Manual calls for create-team (use `curl.exe` on Windows, or Postman):

| Call | Expected |
|---|---|
| Alice, key `k-001`, name `Rocket` | 201 with the team |
| The same call again | 201, the same body (replay) |
| Same key `k-001`, a different name | 409 `IDEMPOTENCY_KEY_REUSED` |
| Alice, a new key | 409 `USER_ALREADY_HAS_TEAM` |
| Registered Bob, key from his rolled-back request, name `rocket ` | 409 `TEAM_NAME_EXISTS` |
| Existing user without a registration (verified with Bob before registering him) | 403 `NOT_A_PARTICIPANT` |

---

## 13. Glossary

- **Bean:** an object that Spring creates and manages.
- **Idempotent:** repeating a request has the same effect as doing it once.
- **Claim (a key):** insert its row first, so that only the first request owns it.
- **Race condition:** the result depends on the exact timing of concurrent requests.
- **Atomicity:** all or nothing.
- **Isolation:** what concurrent transactions can see of each other.
- **Deferrable constraint:** checked at commit instead of at each statement.
- **Outbox:** an event row written in the same transaction as the change, delivered later by a separate process.
- **DTO:** a record that defines the shape of the JSON going in or out.
- **Checked vs unchecked exception:** whether the compiler forces callers to handle it.
