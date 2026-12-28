# Deployment

Ledger is a sandbox. Deploy it only with synthetic data, behind HTTPS, and with demo mode off
anywhere other people can reach it.

## Docker Compose

```bash
cp .env.example .env      # set POSTGRES_PASSWORD and LEDGER_DEMO_PASSWORD
docker compose up --build -d
docker compose ps         # wait until api and worker are healthy
```

The web app is published on `127.0.0.1:${LEDGER_WEB_PORT:-8090}`. Nothing else is published.

| Service | Image | Role |
|---|---|---|
| `db` | `postgres:17-alpine` | Database, volume `db-data` |
| `broker` | `apache/kafka:4.4.0` | Single-node KRaft broker, volume `broker-data` |
| `api` | built from `backend/Dockerfile` | HTTP API only (`LEDGER_ROLE_API=true`). Runs Flyway and seeds an empty database in demo mode |
| `worker` | same image | Outbox relay and receipt consumer (`LEDGER_ROLE_API=false`) |
| `web` | built from `web/Dockerfile` | nginx: the SPA plus a proxy for `/api`, `/v3/api-docs` and `/swagger-ui` |

The API does not depend on the broker. If `broker` is stopped, transfers keep posting and their
events wait in the outbox (`docker compose stop broker`, then `start`).

Operational commands use the same image:

```bash
docker compose run --rm -e LEDGER_COMMAND=verify -e LEDGER_PORT=0 -e LEDGER_ROLE_API=false api   # integrity check, exit 0 or 2
docker compose run --rm -e LEDGER_COMMAND=seed   -e LEDGER_PORT=0 -e LEDGER_ROLE_API=false api
docker compose down -v                                                                         # delete all data
```

## Configuration

| Variable | Default | Meaning |
|---|---|---|
| `LEDGER_DB_URL`, `LEDGER_DB_USER`, `LEDGER_DB_PASSWORD` | `jdbc:postgresql://localhost:54817/ledger`, `ledger`, `ledger` | Database connection. The defaults match the local devstack |
| `LEDGER_DB_POOL_SIZE` | 20 | Hikari pool size |
| `LEDGER_KAFKA_BOOTSTRAP` | `localhost:29092` | Kafka bootstrap servers |
| `LEDGER_PORT` | 8817 | HTTP port |
| `LEDGER_ROLE_API`, `LEDGER_ROLE_RELAY`, `LEDGER_ROLE_CONSUMER` | all `true` | Which roles this process runs |
| `LEDGER_DEMO_MODE` | `true` | Seed sandbox data, list demo users on the sign-in page, allow the test poison message and `reset` |
| `LEDGER_SEED_ON_EMPTY` | `true` | Seed when the database is empty (demo mode only) |
| `LEDGER_DEMO_PASSWORD` | `sandbox-demo-2026` locally; required in Compose | Password of every seeded user |
| `LEDGER_COOKIE_SECURE` | `false` | Set `true` behind HTTPS |
| `LEDGER_BCRYPT_STRENGTH` | 12 | BCrypt cost |
| `LEDGER_COMMAND` | empty | `seed`, `verify` or `reset`: run once and exit |

Posting, outbox and reconciliation limits (`lock-timeout-ms`, `max-retries`, `max-attempts`,
`max-file-bytes` and others) are in `backend/src/main/resources/application.yml` under `ledger.*`.

## Before exposing it

* Put TLS in front of nginx and set `LEDGER_COOKIE_SECURE=true`.
* Set `LEDGER_DEMO_MODE=false`, and create users another way. With demo mode off there is no
  seeding and no user directory on the sign-in page.
* Use strong, unique database credentials and keep `.env` out of version control.
* Kafka here has no TLS or SASL. Keep it on a private network.
* Run one API instance, or replace the in-memory rate limiter first.

See [THREAT-MODEL.md](THREAT-MODEL.md) for the rest.
