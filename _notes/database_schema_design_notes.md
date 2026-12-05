# Hackathon Team Formation Platform — Database Schema Design Notes

**Purpose:** Revision guide for the database-design decisions made before implementation.  
**Status:** Initial design blueprint — reviewed conceptually, not yet implemented or frozen as SQL migrations.  
**Database:** PostgreSQL

> Use this document to revise the reasoning behind the schema. It records what we agreed, why we chose it, and which implementation details still need validation. It is not a substitute for testing the actual migrations and transactions.

---

## 1. The problem the database must solve

The application supports 10,000 hackathon participants who can create teams, discover teams, request to join, receive leader approval, use invitation links, and receive live updates.

The most important correctness requirements are:

1. A participant can belong to **at most one team per hackathon**.
2. A team must never exceed the hackathon's maximum size.
3. A team may recruit while below its minimum size, but it cannot be finalized until it meets that minimum.
4. A join request is **not** a membership. A member is added only after the leader accepts the request.
5. Retried requests must not repeat the same logical operation.
6. Every important team change must leave an audit record.
7. Database changes and the events that announce those changes must be committed consistently.

The database is the source of truth for team membership and capacity. React and Node.js checks alone are not sufficient to protect these rules under concurrent requests.

## 2. Overall database approach

### Why PostgreSQL?

We chose PostgreSQL because the problem relies on relational integrity and transactional behavior:

- **Unique constraints** prevent duplicate memberships and duplicate pending requests.
- **Foreign keys** ensure that relationships point to valid records.
- **Composite foreign keys** can enforce relationships involving more than one column, such as a team's leader being a member of that same team.
- **Transactions** make related changes succeed or fail together.
- **Row-level locks** coordinate concurrent operations on the same team.
- **Partial unique indexes** enforce uniqueness only for rows in a particular state, such as pending requests.
- **JSONB** is useful for structured audit and event metadata whose shape can vary by action.

### SQL-first database access

We plan to use Node.js with the PostgreSQL `pg` driver and versioned SQL migration files rather than relying on an ORM to hide database behavior.

**Reason:** This project intentionally uses PostgreSQL-specific features such as partial indexes, composite and deferred foreign keys, and `SELECT ... FOR UPDATE`. Writing SQL directly makes these mechanisms visible and easier to reason about.

### General design principle

> Put critical integrity rules in PostgreSQL wherever possible. Use application logic for workflows and authorization, and use transactions to make multi-step changes atomic.

---

## 3. Agreed business rules

These decisions guide the schema and the later API implementation.

| Area | Agreed rule | Why it matters |
|---|---|---|
| Registration | A user must be registered for a hackathon before creating or joining a team there. | Prevents unregistered users from participating in team formation. |
| Multiple requests | A participant may have pending requests to multiple teams in the same hackathon. | Lets participants explore options while waiting for responses. |
| Membership | A participant may join only one team per hackathon. | This is a core business invariant; enforce it with a database unique constraint. |
| Approval | Sending a request does not reserve a seat. Only acceptance adds a membership. | Avoids losing capacity to requests that may never be accepted. |
| Approval authority | Only the current team leader may accept, decline, or remove another member. | Must be checked by the backend, not just hidden or disabled in the UI. |
| Invite flow | An invitation code creates/permits a join request; it does not directly add a member. | Keeps one consistent leader-approval workflow. |
| Team minimum | A team may be below the minimum while it is recruiting. It must meet the minimum to be finalized. | Allows a team to be created by its first member. |
| Team maximum | A team must never exceed the hackathon maximum. | Must be enforced during every membership-add operation. |
| Full team | A team at capacity may remain `OPEN`; full does not automatically mean finalized. | Capacity and lifecycle status represent different concepts. |
| Rejoining a team | If a participant withdraws a request, they may request the same team again later. | Requires historical requests to be retained and only pending duplicates to be blocked. |
| Leaving | When a leader leaves, leadership passes to the earliest-joined remaining member. | Gives the transfer a deterministic rule. |
| Last member | When the last member leaves, the team is deleted. | Avoids retaining an empty team as an active team. |
| Invitation reuse | One invitation code may be used by multiple participants until it expires or is revoked. | Avoids generating one code per invitee. |
| Multiple invitations | A team may have multiple active invitation codes at once. | Allows independent sharing, expiry, and revocation. |

### Team and hackathon lifecycle states

**Hackathon states — all six selected:**

- `DRAFT` — being configured; not open for participant registration.
- `REGISTRATION_OPEN` — participants can register.
- `REGISTRATION_CLOSED` — new registrations are not allowed.
- `IN_PROGRESS` — the hackathon is underway.
- `COMPLETED` — the hackathon has finished.
- `CANCELLED` — the hackathon has been cancelled.

We chose both a lifecycle state and registration timestamps because time alone cannot represent an organizer's decision to close registration early or cancel an event.

**Team states:**

- `OPEN` — recruiting; may be below minimum or at capacity.
- `FINALIZED` — team formation has been completed.
- `CANCELLED` — team formation has been abandoned.

A full `OPEN` team can accept a new member later if a member leaves and capacity becomes available. A finalized team's behavior if a member leaves (for example, whether it automatically reopens) has **not** been fully finalized and should be decided before implementation.

---

## 4. Entity list and responsibilities

### Core entities

| Table | Responsibility |
|---|---|
| `users` | Platform participant identity and profile. |
| `hackathons` | Hackathon details, registration window, lifecycle, and team-size rules. |
| `hackathon_participants` | Registration relationship between users and hackathons. |
| `teams` | Team identity, hackathon, leader, and lifecycle state. |
| `team_memberships` | Actual membership records; the source of truth for team membership/count. |
| `join_requests` | The separate approval workflow before membership is created. |
| `team_invites` | Reusable, expiring, revocable invitation tokens. |

### Supporting entities

| Table | Responsibility |
|---|---|
| `audit_logs` | Append-only history of who did what and when. |
| `idempotency_keys` | Recognizes retries of the same logical API operation. |
| `outbox_events` | Persists events in the same transaction as business changes so they can be published reliably later. |
| `skills` | Normalized catalog of skills. |
| `user_skills` | Skills and proficiency associated with a participant. |
| `team_required_skills` | Skills and importance/priority a team is looking for. |

---

## 5. Relationship overview

The key relationships are:

- One user can register for many hackathons; one hackathon can have many registered users. `hackathon_participants` represents this many-to-many relationship.
- One hackathon can contain many teams.
- One team has many membership records; one user can have memberships across different hackathons.
- One team receives many join requests; one user can create requests to different teams.
- One team can issue many invitation codes; each invitation belongs to one team.
- Users and skills have a many-to-many relationship through `user_skills`.
- Teams and required skills have a many-to-many relationship through `team_required_skills`.

### Conceptual ER diagram

```mermaid
erDiagram
    USERS ||--o{ HACKATHON_PARTICIPANTS : registers
    HACKATHONS ||--o{ HACKATHON_PARTICIPANTS : includes
    HACKATHONS ||--o{ TEAMS : contains
    TEAMS ||--o{ TEAM_MEMBERSHIPS : has
    USERS ||--o{ TEAM_MEMBERSHIPS : joins
    USERS ||--o{ JOIN_REQUESTS : submits
    TEAMS ||--o{ JOIN_REQUESTS : receives
    TEAMS ||--o{ TEAM_INVITES : issues
    USERS ||--o{ TEAM_INVITES : creates
    USERS ||--o{ USER_SKILLS : has
    SKILLS ||--o{ USER_SKILLS : describes
    TEAMS ||--o{ TEAM_REQUIRED_SKILLS : needs
    SKILLS ||--o{ TEAM_REQUIRED_SKILLS : describes
    USERS ||--o{ AUDIT_LOGS : performs
    USERS ||--o{ IDEMPOTENCY_KEYS : owns
```

The leader relationship is a special additional constraint: `teams.leader_user_id` must identify a user who also appears in `team_memberships` for that same team. That relationship is discussed below.

---

## 6. Table-by-table design decisions

The fields below are the design direction discussed so far. Exact SQL types, names, deletion actions, and all constraints will be confirmed in migrations.

### 6.1 `users`

**Purpose:** Store platform identity and participant profile information.

| Column | Proposed type | Decision / reason |
|---|---|---|
| `id` | UUID | Primary key. UUIDs provide a stable identifier without requiring sequential IDs to be exposed. Prefer `id` over `_id` in PostgreSQL naming. |
| `email` | VARCHAR(254) | Unique account identifier. A 50-character limit is unnecessarily restrictive. Case-insensitive uniqueness should be enforced, e.g. `citext` or a unique index on `lower(email)`. |
| `password_hash` | TEXT | Store only a password hash, never a plaintext password. |
| `display_name` | VARCHAR(100) | Participant's displayed name. |
| `time_zone` | VARCHAR(50) | Store an IANA time-zone name such as `Asia/Kolkata`, not just a fixed UTC offset. Useful for teammate matching. |
| `created_at` | TIMESTAMPTZ | Creation time; default can be `NOW()`. |
| `deleted_at` | TIMESTAMPTZ, nullable | Supports soft deletion while preserving relationships and historical records. |

**Important note:** We discussed case-insensitive email uniqueness, but have not decided whether a soft-deleted account's email may be reused. A global unique constraint prevents reuse; a partial unique index on active accounts permits reuse. Decide this before implementing account deletion.

### 6.2 `hackathons`

**Purpose:** Store event information and the rules that apply to its teams.

| Column | Proposed type | Decision / reason |
|---|---|---|
| `id` | UUID | Primary key. |
| `name` | VARCHAR | Required display name. |
| `min_team_size` | SMALLINT or INTEGER | `NOT NULL`, must be greater than zero. Minimum belongs to the hackathon because it is a hackathon-wide rule. |
| `max_team_size` | SMALLINT or INTEGER | `NOT NULL`, must be greater than or equal to the minimum. |
| `registration_opens_at` | TIMESTAMPTZ | Start of registration window. |
| `registration_closes_at` | TIMESTAMPTZ | End of registration window; must be later than opening time. |
| `status` | VARCHAR with CHECK or PostgreSQL ENUM | Uses the six agreed lifecycle states listed above. |
| `created_at` | TIMESTAMPTZ | Creation time; default `NOW()`. |

Important checks:

```sql
CHECK (min_team_size > 0)
CHECK (max_team_size >= min_team_size)
CHECK (registration_closes_at > registration_opens_at)
```

We should prevent or carefully handle changes to team-size rules after teams have started forming, because changing the maximum/minimum can affect existing teams.

### 6.3 `hackathon_participants`

**Purpose:** Represent a user's registration for a particular hackathon.

| Column | Proposed type | Decision / reason |
|---|---|---|
| `hackathon_id` | UUID | Foreign key to `hackathons`. |
| `user_id` | UUID | Foreign key to `users`. |
| `registered_at` | TIMESTAMPTZ | Records when the user registered. |
| `status` | VARCHAR / CHECK or ENUM | A participation status may be useful, but exact values and behavior are not yet finalized. |

Recommended key:

```sql
PRIMARY KEY (hackathon_id, user_id)
```

This prevents registering the same user twice for the same hackathon. It also provides the referenced key for membership and request composite foreign keys.

### 6.4 `teams`

**Purpose:** Store each team's identity, hackathon, leader, and lifecycle.

| Column | Proposed type | Decision / reason |
|---|---|---|
| `id` | UUID | Primary key. |
| `hackathon_id` | UUID | Required foreign key to the hackathon. |
| `name` | VARCHAR(100) | Required team name. |
| `description` | TEXT, nullable | Optional team description. |
| `leader_user_id` | UUID | Required user ID of the current leader. We chose a direct leader column because a team has one current leader and this makes lookup straightforward. |
| `status` | VARCHAR with CHECK or ENUM | `OPEN`, `FINALIZED`, or `CANCELLED`; default `OPEN`. |
| `created_at` | TIMESTAMPTZ | Required; default `NOW()`. |
| `finalized_at` | TIMESTAMPTZ, nullable | NULL while a team is open; populated when finalized. |

Recommended composite uniqueness:

```sql
UNIQUE (id, hackathon_id)
```

This allows other tables to reference a team and its hackathon together, preventing mismatched team/hackathon pairs.

**Why not store `member_count` initially?** Membership records are the source of truth. A separate counter could become inconsistent if an insert/delete path forgets to update it. Start by counting memberships; consider a transactionally maintained counter only if load tests show a need.

### 6.5 `team_memberships`

**Purpose:** Record actual team membership. This is separate from join requests.

Proposed columns:

| Column | Proposed type | Decision / reason |
|---|---|---|
| `team_id` | UUID | Required; identifies the team. |
| `hackathon_id` | UUID | Required; intentionally repeated from the team so the database can enforce uniqueness and registration scope across the hackathon. |
| `user_id` | UUID | Required; identifies the member. |
| `joined_at` | TIMESTAMPTZ | Required; supports history and the earliest-joined leadership-transfer rule. |

Essential constraints:

```sql
UNIQUE (team_id, user_id)
UNIQUE (hackathon_id, user_id)
```

Their purposes differ:

- `UNIQUE (team_id, user_id)` prevents duplicate membership in the same team and provides a referenced unique key for the leader composite foreign key.
- `UNIQUE (hackathon_id, user_id)` prevents one user from joining two different teams in the same hackathon. This is a core race-proof database invariant.

Composite foreign keys:

```sql
FOREIGN KEY (team_id, hackathon_id)
REFERENCES teams (id, hackathon_id)

FOREIGN KEY (hackathon_id, user_id)
REFERENCES hackathon_participants (hackathon_id, user_id)
```

These guarantee that the membership's team belongs to that hackathon and that the member is registered for that hackathon.

**A constraint we explicitly rejected:**

```sql
UNIQUE (hackathon_id, team_id)
```

This would allow only one membership for a given team/hackathon pair, effectively limiting a team to one member. Do not add it.

**Primary key detail still to finalize:** We discussed the uniqueness constraints above, but have not yet committed to whether the table will use a composite primary key `(team_id, user_id)` or a separate UUID `id` plus the unique constraints. Either can work; choose based on whether membership rows need their own standalone identifier in APIs and audit references.

### 6.6 Enforcing that the leader is a member

A simple foreign key:

```sql
leader_user_id REFERENCES users(id)
```

only proves that the user exists. It does **not** prove that the user belongs to this particular team.

To enforce the correct relationship, use a composite foreign key from the team to its membership pair:

```sql
FOREIGN KEY (id, leader_user_id)
REFERENCES team_memberships (team_id, user_id)
DEFERRABLE INITIALLY DEFERRED
```

This requires `team_memberships` to have a unique key on `(team_id, user_id)`.

**Why deferred?** Team creation needs to insert the team (including its leader ID) and the creator's membership in one transaction. The membership row does not exist at the instant the team row is inserted, so the database checks the relationship at transaction commit, after both inserts have happened.

Leadership transfer:

1. Lock the team row in a transaction.
2. Choose the earliest-joined remaining member.
3. Update `teams.leader_user_id` to that member.
4. Delete the old leader's membership.
5. Record the change and commit.

Updating the leader first is easy to reason about because the new leader is already a member. The deferred constraint is checked at commit. If the last member leaves, delete the team as part of the same transaction so the team does not remain with a nonexistent leader.

### 6.7 `join_requests`

**Purpose:** Store requests awaiting leader approval. A pending request is not a membership and does not reserve a seat.

Proposed columns:

| Column | Proposed type | Decision / reason |
|---|---|---|
| `id` | UUID | Primary key. |
| `team_id` | UUID | Required target team. |
| `hackathon_id` | UUID | Required scope, used for composite integrity. |
| `requester_id` | UUID | Required participant submitting the request. Prefer this explicit name over ambiguous `request_to_id`. |
| `status` | VARCHAR with CHECK or ENUM | One of the five states below; default `PENDING`. |
| `message` | TEXT, nullable | Optional message from the requester. |
| `created_at` | TIMESTAMPTZ | Request creation time; default `NOW()`. |
| `decided_at` | TIMESTAMPTZ, nullable | When a leader/system decision was recorded. |
| `decided_by` | UUID, nullable FK to users | Who accepted or declined; nullable for participant withdrawal or system cancellation. |
| `invite_id` | UUID, nullable | Optional provenance field if we want to know that a request came from an invitation. Suggested, not yet required. |

Request states and meanings:

| State | Meaning | Initiator |
|---|---|---|
| `PENDING` | Awaiting a leader's decision. | Participant creates it. |
| `ACCEPTED` | Leader accepted and membership was successfully created. | Team leader. |
| `DECLINED` | Leader explicitly rejected the request. | Team leader. |
| `WITHDRAWN` | Participant took back their own request. | Requester. |
| `CANCELLED` | Request became invalid because of another event, such as the requester joining another team or the team being finalized/cancelled. | System or authorized workflow. |

**Why distinguish the final three?** `DECLINED` means the leader said no; `WITHDRAWN` means the participant changed their mind; `CANCELLED` means the request became invalid for another reason. This distinction is useful for history, product behavior, and analytics.

Composite foreign keys:

```sql
FOREIGN KEY (team_id, hackathon_id)
REFERENCES teams (id, hackathon_id)

FOREIGN KEY (hackathon_id, requester_id)
REFERENCES hackathon_participants (hackathon_id, user_id)
```

Partial unique index:

```sql
CREATE UNIQUE INDEX unique_pending_request
ON join_requests (team_id, requester_id)
WHERE status = 'PENDING';
```

**Why partial uniqueness?** A normal `UNIQUE (team_id, requester_id)` would prevent a person from ever requesting the same team again, even after withdrawing or being declined. The partial unique index allows multiple historical rows but only one pending request for the same person/team at a time. It also blocks duplicate pending requests arriving concurrently.

**Authorization:** A foreign key cannot prove that `decided_by` is the team's current leader. The backend must authenticate the actor and verify the current leader inside the approval/decline transaction. The team row should be locked before capacity and request-state checks.

When a request is accepted, the transaction should create the membership, mark the request accepted, cancel the requester's other pending requests in that hackathon, write audit records, and insert outbox events. If any required step fails, the transaction rolls back.

### 6.8 `team_invites`

**Purpose:** Store reusable invitation tokens that allow participants to submit join requests.

| Column | Proposed type | Decision / reason |
|---|---|---|
| `id` | UUID | Primary key. |
| `code_hash` | TEXT | Required and unique. Store only the hash, never the raw invitation token. |
| `team_id` | UUID | Required reference to the team. |
| `hackathon_id` | UUID | Optional/likely useful for composite team integrity; finalize in migration design. |
| `created_by` | UUID | Required FK to users; records who originally created the invite. |
| `expires_at` | TIMESTAMPTZ | Required expiration timestamp. |
| `created_at` | TIMESTAMPTZ | Default `NOW()`. |
| `revoked_at` | TIMESTAMPTZ, nullable | NULL means not revoked; populated when revoked. |

**Why no stored `status` column?** We initially considered `ACTIVE`, `REVOKED`, and `EXPIRED`, but expiry happens automatically as time passes. A stored `EXPIRED` value would become stale unless a job updated it. Derive the effective state instead:

- `REVOKED` if `revoked_at IS NOT NULL`.
- `EXPIRED` if `expires_at <= NOW()`.
- Otherwise `ACTIVE`.

**Why no partial unique index on team?** One team can have multiple active invitations. A reusable invitation can be shared with several people. Each invitation can be independently revoked or allowed to expire. Only `UNIQUE (code_hash)` is needed; a partial unique index on `(team_id, id)` is redundant because `id` is already unique and would not express the intended rule.

**Token security:** Generate a cryptographically random, high-entropy token. Store its hash (SHA-256 is suitable for a high-entropy random token; this differs from password storage). Rate-limit validation attempts. The backend checks token validity, expiry, revocation, team status, and participant eligibility. A valid invite permits a join request; it does not directly create membership.

**Creator history:** Keep `created_by` even if the creator later leaves the team. It records who generated the invite, not who currently leads the team. Current-leader authorization is checked when creating/revoking an invite.

### 6.9 `audit_logs`

**Purpose:** Preserve an append-only history of important team changes and actions.

Proposed columns:

| Column | Proposed type | Decision / reason |
|---|---|---|
| `id` | UUID | Primary key. |
| `actor_user_id` | UUID, nullable | User who performed the action; nullable for system-generated actions. |
| `team_id` | UUID, NOT NULL | Historical team identifier. Intentionally not a foreign key to `teams`. |
| `action` | VARCHAR / CHECK or ENUM | Action such as `TEAM_CREATED`, `MEMBER_JOINED`, `LEADER_TRANSFERRED`, `TEAM_DELETED`. |
| `metadata` | JSONB | Structured details that vary by action; default `{}` is reasonable. |
| `created_at` | TIMESTAMPTZ | Event time; default `NOW()`. |

**Why JSONB?** Different actions carry different details. For example, a leader-transfer event may include previous and new leader IDs, while a member-removal event may include the removed member and reason.

**Why no team foreign key?** The last member leaving deletes the team, but its audit history must remain. A foreign key with `ON DELETE CASCADE` would delete the history too. `ON DELETE SET NULL` would lose the team ID in the column. We chose to retain the historical team UUID without a foreign key; optionally include the team name or other identifying snapshot in metadata.

**Append-only behavior:** The application role should have SELECT and INSERT, but not UPDATE or DELETE permissions on audit logs. A trigger can provide an additional safeguard. Soft-deleting users helps preserve actor references; alternatively, an actor foreign key may use `ON DELETE SET NULL` if hard deletion is allowed. This exact FK behavior still needs implementation confirmation.

### 6.10 `idempotency_keys`

**Purpose:** Prevent a retried API operation from producing the side effect twice.

Example: the server creates a team, but the response is lost. The client retries. The backend should return the original result rather than create another team.

Proposed columns:

| Column | Proposed type | Decision / reason |
|---|---|---|
| `user_id` | UUID | Authenticated user who initiated the operation. |
| `idempotency_key` | UUID or TEXT | Client-generated identifier reused for retries of the same logical operation. |
| `operation` | VARCHAR(100) | Identifies the operation/endpoint and helps avoid ambiguity. |
| `request_hash` | TEXT | Hash of the canonical request details; detects reuse of one key with a different payload. |
| `response_status` | SMALLINT, nullable while processing | Stores the original HTTP status. |
| `response_body` | JSONB, nullable while processing | Stores the original response for replay. |
| `created_at` | TIMESTAMPTZ | Default `NOW()`. |
| `completed_at` | TIMESTAMPTZ, nullable | Time the operation completed. |

Proposed uniqueness:

```sql
PRIMARY KEY (user_id, idempotency_key)
```

**Why scoped per user?** Authenticated users generate their own keys. The same random key used by two different users should not collide. The unique key also ensures two concurrent retries from the same user cannot both claim the same operation.

**Request-hash behavior:**

- Same user + same key + same request hash: return the previously stored result; do not execute the operation again.
- Same user + same key + different request hash: reject, typically with HTTP `409 Conflict`.
- New key: process the operation.

The frontend must reuse the same key when retrying the same logical action. Generating a new key for every retry defeats idempotency.

**Transaction rule:** Claim the key, perform the business operation, write audit/outbox records, and store the response in one database transaction. Commit them together. If the transaction rolls back, the operation and its idempotency record roll back together. A retention/cleanup policy for old keys is still to be decided.

### 6.11 `outbox_events`

**Purpose:** Reliably publish real-time events after database changes commit.

Problem: if the database commits but the application crashes before publishing a WebSocket event, clients may never hear about the change. Publishing before commit is also unsafe because clients could be told about a change that later rolls back.

**Transactional outbox approach:** Insert the outbox event in the same transaction as the membership/request/audit changes. A background worker publishes committed events through Socket.IO and marks them as published.

Proposed columns:

| Column | Proposed type | Decision / reason |
|---|---|---|
| `id` | UUID | Unique event ID; useful for tracing and deduplication. |
| `event_type` | VARCHAR / CHECK or ENUM | For example `MEMBER_JOINED` or `TEAM_UPDATED`. |
| `team_id` | UUID, nullable depending on event | Context/aggregate identifier. Do not cascade-delete pending events with the team. |
| `hackathon_id` | UUID, nullable depending on event | Context identifier. |
| `event_payload` | JSONB | Event data to publish. |
| `attempt_count` | INTEGER | Number of publication attempts; default zero. |
| `next_attempt_at` | TIMESTAMPTZ | When another attempt may run; default `NOW()`. |
| `last_error` | TEXT, nullable | Most recent publication error. |
| `published_at` | TIMESTAMPTZ, nullable | NULL means not yet successfully marked published. |
| `created_at` | TIMESTAMPTZ | Default `NOW()`. |
| `locked_until` / worker claim fields | To decide | Can coordinate multiple workers so they do not process the same event concurrently. |

**Why JSONB?** Event payload shapes differ by event type and may evolve. JSONB lets the worker publish the event data without adding a new column for every event shape.

**Why is `published_at` nullable?** A newly created event is unpublished. It receives a timestamp only after successful publication.

**Delivery guarantee:** The outbox provides at-least-once delivery, not exactly-once WebSocket delivery. A worker may publish an event successfully and crash before recording `published_at`; the event may be published again after restart. Consumers should use the event UUID to recognize duplicates where needed.

**Retention:** Do not delete an event immediately after publication. Keep published events for a defined operational/debugging retention period, then clean them up according to policy.

As with audit logs, avoid a cascading foreign key from `team_id` to `teams` if a team can be deleted while an event is still awaiting delivery. Preserve enough identifiers in the event row/payload for the worker to publish the historical event.

### 6.12 Skills and recommendation tables

These tables support the teammate-suggestion endpoint.

| Table | Proposed information | Reason |
|---|---|---|
| `skills` | `id`, unique skill name | Normalized catalog; avoids spelling variants such as `Node`, `Node.js`, etc. |
| `user_skills` | `user_id`, `skill_id`, proficiency (e.g. 1–5) | Represents participant capabilities. |
| `team_required_skills` | `team_id`, `skill_id`, importance/weight | Represents skills a team is missing or seeking. |

The suggestion endpoint will rank people using complementary skills and time-zone compatibility. We discussed an illustrative weighted score (for example, skill fit 70% and time-zone fit 30%), but the exact scoring formula and normalization are **not finalized**. The endpoint should explain the score rather than return an unexplained number.

---

## 7. Critical concurrency and transaction decisions

### 7.1 A pending request does not reserve a seat

Fifty people may submit requests for one remaining seat. That alone does not consume the seat because no membership has been created.

The race occurs when multiple approvals try to allocate the last seat concurrently.

### 7.2 Protecting the last seat

For every operation that adds a member to an existing team, use a transaction and lock that team's row before counting memberships and inserting a new one.

Conceptual flow:

```sql
BEGIN;

SELECT id, hackathon_id, status
FROM teams
WHERE id = $1
FOR UPDATE;

-- Validate team state and current leader/approval as appropriate.
-- Count current team_memberships.
-- Compare with hackathons.max_team_size.
-- Insert the membership only if a seat remains.
-- Update the join request.
-- Cancel the user's other pending requests in this hackathon.
-- Insert audit_logs and outbox_events.

COMMIT;
```

The team-row lock makes membership-changing operations for the same team serialize. The second approval waits; after the first commits, it counts again and sees the updated membership count.

**Important:** All code paths that change membership must follow the same locking protocol: accept, leader removal, member leaving, and any other add/remove operation. A unique constraint protects one-team-per-hackathon even if competing requests target different teams.

### 7.3 Membership count source of truth

Initially calculate the count from `team_memberships`, rather than storing a separate `member_count` on `teams`.

Reason: a separately maintained counter can drift from actual membership rows. Optimize only after measuring real query performance. If a counter is later introduced, update it transactionally and test it against membership rows.

### 7.4 Finalizing a team

Lock the team row, count its actual memberships, compare against `hackathons.min_team_size`, and only then set the team to `FINALIZED` and populate `finalized_at`.

The minimum is not enforced at team creation because an `OPEN` team must be allowed to recruit while below the minimum.

### 7.5 One user joining two teams concurrently

Two approvals could target two different team rows, so the team locks alone do not serialize them. The unique constraint:

```sql
UNIQUE (hackathon_id, user_id)
```

on `team_memberships` is the final database guard. Only one transaction can create the user's membership in that hackathon. The losing transaction must handle the unique-violation outcome cleanly.

### 7.6 Team creation

Create the team and its creator's first membership in one transaction. The creator becomes the initial leader. The deferred composite foreign key from `(teams.id, teams.leader_user_id)` to `(team_memberships.team_id, team_memberships.user_id)` verifies at commit that the leader is actually a member.

### 7.7 Leadership transfer and team deletion

When the leader leaves:

1. Lock the team row.
2. Choose the earliest-joined remaining membership.
3. Update the team's leader ID to that member.
4. Delete the old leader's membership.
5. Record the change and commit.

When the last member leaves, delete the team in the same transaction as the final membership removal and audit/outbox writes. Audit history must survive.

---

## 8. Indexing direction

Indexes should support actual API queries; do not index every column automatically. Candidate indexes discussed or implied by the workflows:

| Candidate index | Query/use case |
|---|---|
| `UNIQUE (hackathon_id, user_id)` on `hackathon_participants` | Find/check a user's registration. |
| `UNIQUE (id, hackathon_id)` on `teams` | Composite foreign-key target. |
| `UNIQUE (team_id, user_id)` on `team_memberships` | Duplicate membership protection and leader FK target. |
| `UNIQUE (hackathon_id, user_id)` on `team_memberships` | One team per user per hackathon. |
| Membership index beginning with `team_id` | Retrieve/count members for a team. |
| Partial unique `(team_id, requester_id) WHERE status='PENDING'` | Prevent duplicate pending requests while retaining history. |
| `(team_id, status, created_at)` on `join_requests` | Leader's pending-request list. |
| `(requester_id, status)` on `join_requests` | Participant's request history. |
| `UNIQUE (code_hash)` on `team_invites` | Look up invitation by hash and prevent duplicate token hash. |
| `(team_id, created_at)` on `audit_logs` | Read a team's history. |
| Partial index for unpublished outbox events, e.g. `WHERE published_at IS NULL` | Worker finds events needing delivery. |
| Unique skill-name index and join-table pair indexes | Skill lookup and recommendation joins. |

For the public board, likely filters include hackathon, `OPEN` status, available capacity, and creation/update ordering. We will choose the exact indexes after writing the query and inspecting `EXPLAIN (ANALYZE, BUFFERS)` results with seeded data.

---

## 9. Decisions and syntax pitfalls to remember

1. **Use `TIMESTAMPTZ`, not `TIMESTAMPZ`.** `TIMESTAMPTZ` is PostgreSQL's timestamp-with-time-zone type. It represents an absolute instant and is appropriate for creation, expiry, decision, and publication times.
2. **Use `finalized_at` as nullable.** An open team has not been finalized.
3. **`NOT NULL` is not enough to prove a relationship.** It only requires a value. A foreign key proves the referenced row exists; a composite foreign key can prove a multi-column relationship.
4. **A foreign key from `leader_user_id` to `users` does not prove team membership.** Use the composite deferred leader-membership FK.
5. **Do not add `UNIQUE (hackathon_id, team_id)` to memberships.** It would limit a team to one member.
6. **A normal unique constraint on `(team_id, requester_id)` is wrong for join-request history.** Use a partial unique index for `PENDING` rows.
7. **Do not store invitation `EXPIRED` status unless you also maintain it.** Expiry is time-derived; calculate it from `expires_at`.
8. **Do not use a cascading team foreign key for audit history.** Team deletion must not delete audit rows.
9. **Idempotency and concurrency control solve different problems.** Idempotency handles retries of the same logical request; locks and uniqueness constraints protect concurrent competing operations.
10. **The outbox is not the audit log.** Audit records explain what happened; outbox records are delivery work items.
11. **WebSocket delivery is not exactly once.** The outbox supports at-least-once publication; duplicate events must be handled.
12. **Store the invite token hash, not the raw token.** The token should be random and high entropy; rate-limit validation attempts.

---

## 10. Decisions still to finalize before migrations

These were discussed but not all were fully settled. Resolve them while writing and testing the SQL migrations:

- Whether status fields use PostgreSQL ENUM types or `VARCHAR` plus `CHECK` constraints. ENUMs are strict; CHECK constraints can be easier to evolve.
- Whether `team_memberships` uses a composite primary key `(team_id, user_id)` or its own UUID `id` plus unique constraints.
- Whether `hackathon_participants.status` is needed and, if so, its allowed values and behavior.
- Whether a team is allowed to reopen automatically if a finalized team loses members and drops below the minimum. The agreed rule is that a full `OPEN` team can accept a replacement member after someone leaves; finalized-team behavior needs an explicit decision.
- Whether a user whose account is soft-deleted may register again with the same email.
- Exact foreign-key deletion behavior for user references in audit records and other historical tables.
- Whether `team_invites` and `outbox_events` store `hackathon_id` as a direct column, and whether they use composite references or historical UUIDs without foreign keys.
- Exact outbox worker claim/lease fields, retry/backoff policy, poison-event handling, and retention period.
- Idempotency-key retention policy and treatment of deterministic failed responses.
- Exact audit action vocabulary and whether every join-request/invite action is included in the team audit trail.
- Exact recommendation formula, skill normalization, and time-zone overlap calculation.

---

## 11. What comes next

The next implementation sequence is:

1. Initialize the Git repository and project folders.
2. Start PostgreSQL with Docker Compose and a persistent volume.
3. Connect the Node.js backend to PostgreSQL using `pg`.
4. Write versioned SQL migrations in dependency order: users/hackathons, participants, teams/memberships, join requests, invitations, reliability tables, and recommendation tables.
5. Add database-level tests for the key constraints before building all API routes.
6. Implement the team-creation and approval transactions.
7. Write the automated 50-concurrent-approval test against a real PostgreSQL database.

**First major correctness milestone:** A team with three members and a maximum of four receives 50 simultaneous approval attempts for 50 different pending requests. Exactly one membership is created, 49 approvals fail because the team is full, and the final membership count is four.

---

## 12. Quick revision summary

- `users` stores identities; `hackathons` stores event rules; `hackathon_participants` records eligibility.
- `teams` stores the current leader and lifecycle; `team_memberships` stores actual members.
- `UNIQUE (hackathon_id, user_id)` on memberships enforces one team per participant per hackathon.
- A deferred composite FK from `(teams.id, teams.leader_user_id)` to `(team_memberships.team_id, team_memberships.user_id)` ensures the leader is a member.
- `join_requests` is separate from membership; partial uniqueness allows only one pending request per user/team while preserving history.
- Invitations are reusable, multiple per team, expiring and revocable; only the token hash is stored.
- Audit logs are append-only and survive team deletion.
- Idempotency keys make retries of the same logical request return the original result.
- Outbox events are committed with business changes and published asynchronously, with at-least-once delivery.
- Capacity is protected by team-row locking and transactional membership changes; membership uniqueness protects against joining two teams in one hackathon.

**Keep returning to the core principle:** the database must preserve the business invariants even when requests arrive concurrently, retry, or fail partway through an operation.
