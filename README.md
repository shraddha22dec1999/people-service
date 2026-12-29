# people-service

The people register: who works at the firm, who is about to join, and in which portal team. Part of
the self service portal. Runs on port 8086 with its own PostgreSQL database (`people`).

OPA decides with the register, so this service publishes it to OPA as `data.people` after every
change and again every `PEOPLE_OPA_SYNC_MS` (OPA keeps pushed data in memory only). Each person's
`teams` adds them to those teams' members (`portal.hierarchy.team_members` in the BFF's `opa/`),
which decides their L1 and L2. People who have left, or whose offer was withdrawn, are published
with no teams. Email addresses and HR numbers are not published.

The UI never calls this service directly: every call comes through the BFF.

## What it does

| Who | Call | What |
| --- | --- | --- |
| People team, super admins (OPA `manage_people`) | `GET /api/v1/people/records?status=` | Full records, with email and source |
| | `POST /api/v1/people/joiners` | Register a joiner: `{id, name, email?, title, teams[], startDate}`. The team's L1s and the joiner are notified |
| | `PUT /api/v1/people/joiners/{id}` | Change a joiner who has not started (not records from the HR system) |
| | `POST /api/v1/people/joiners/{id}/withdraw` | `{reason}`: the offer fell through |
| Services, through the BFF with `X-Internal-Token` | `GET /api/v1/people/internal/all` | Everyone |
| The HR integration job | `POST /api/v1/people/internal/import` | Upsert HR records `[{employeeId, username, name, email, title, teams[], status: joining\|active\|left, startDate, leaveDate}]`. Matched by employee number, then username. Bad records are reported and skipped. HR records win over portal edits and cannot be changed in the portal |
| | `POST /api/v1/people/internal/publish` | Publish to OPA now |

Other behaviour:

- **First start.** On an empty database the register OPA was started with (`opa/data.json`) is
  copied in, with teams taken from the teams' member lists. Nothing is published while the database
  is empty, so OPA's register is never wiped.
- **Joiners who started.** A joiner still `JOINING` more than `PEOPLE_JOINING_GRACE_DAYS` after
  their start date becomes `ACTIVE` (daily, 02:15 in `PORTAL_TIME_ZONE`).
- Every change is audited (`portal.audit`).

## Build and run

```
(cd ../portal-common && mvn install)
mvn spring-boot:run
```

Tests use Testcontainers (PostgreSQL). On Docker Desktop for Mac, if Testcontainers cannot reach
Docker, run them in a container:

```
docker run --rm -v ~/.m2:/root/.m2 -v "$PWD":/w -w /w \
  -v $HOME/.docker/run/docker.sock:/var/run/docker.sock -e TESTCONTAINERS_HOST_OVERRIDE=host.docker.internal \
  maven:3.9-eclipse-temurin-21 sh -c 'echo api.version=1.44 > /root/.docker-java.properties; mvn -B test'
```

## Configuration

| Variable | Default | Meaning |
| --- | --- | --- |
| `DB_HOST`, `DB_USER`, `DB_PASSWORD` | `localhost`, `portal`, `portal` | PostgreSQL (database `people`) |
| `OPA_URL` | `http://localhost:8181` | OPA |
| `KAFKA_BOOTSTRAP_SERVERS` | `localhost:9092` | Audit and notification events |
| `PORTAL_TIME_ZONE` | `Europe/London` | Calendar dates |
| `PEOPLE_OPA_SYNC_MS` | `30000` | How often the register is published again |
| `PEOPLE_JOINING_GRACE_DAYS` | `30` | Days after the start date before a joiner becomes active |
| `PEOPLE_IMPORT_FROM_OPA` | `true` | Copy OPA's register on an empty database |
