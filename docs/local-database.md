# Local PostgreSQL setup

Use Docker Desktop with a running engine, Docker Compose v2, and Java 21 for the host application. From the repository root, copy `.env.example` to `.env` if you do not already have one. Fill in `POSTGRES_DB`, `POSTGRES_USER`, and `POSTGRES_PASSWORD`. Choose local values and keep the completed file private. Compose rejects missing or empty inputs. Process environment variables take precedence over values in the file.

## Start PostgreSQL

```powershell
docker pull postgres:16.16
docker compose --env-file .env config --quiet
docker compose --env-file .env up -d --wait --wait-timeout 90 postgres
docker compose --env-file .env ps postgres
docker compose --env-file .env port postgres 5432
```

The Compose file pins the `postgres:16.16` version tag. The tag can be republished. An image digest identifies immutable content. The published address should be `127.0.0.1:5433`. The `port postgres 5432` command queries the container port to show that host mapping. A fresh volume initializes TCP password authentication with SCRAM-SHA-256. Use `config --quiet` for validation so resolved credentials stay out of the terminal. [Compose interpolation](https://docs.docker.com/reference/compose-file/interpolation/) · [PostgreSQL initdb options](https://www.postgresql.org/docs/16/app-initdb.html)

`pg_isready` checks whether the PostgreSQL TCP server accepts connections. A healthy status does not verify the application password or migrated schema. Compose manages the database container. The API, worker and executor run as independent host JVMs and start separately. [PostgreSQL readiness check](https://www.postgresql.org/docs/16/app-pg-isready.html)

## Configure the host JVMs

Use one IntelliJ Java 21 run configuration for each role. Copy the matching `.env.api.example`, `.env.worker.example`, or `.env.executor.example` to the corresponding ignored filename without `.example`. Fill in the values, then open **Run → Edit Configurations → Environment variables** and enter the keys and values from that one file. Spring Boot reads the process environment. Compose's `--env-file` applies only to Compose.

| JVM variable | Value |
| --- | --- |
| `TRIAGE_RUNTIME_ROLE` | `api`, `worker`, or `executor` as selected in the matching example |
| `TRIAGE_GITHUB_REPOSITORY_OWNER` | Target GitHub owner |
| `TRIAGE_GITHUB_REPOSITORY_NAME` | Target GitHub repository name |
| `SPRING_DATASOURCE_URL` | `jdbc:postgresql://127.0.0.1:5433/triage` for a database named `triage`. Replace the database path if `POSTGRES_DB` differs. Update this URL in any existing local role files or IntelliJ configurations. |
| `SPRING_DATASOURCE_USERNAME` | Login matching the initialized database. On a fresh volume this is `POSTGRES_USER`. |
| `SPRING_DATASOURCE_PASSWORD` | Password for that login. On a fresh volume this is `POSTGRES_PASSWORD`. |

Keep credentials out of the JDBC URL. Only the API owns Flyway migrations. Start it first against a new development database. Never point a new build at a preserved acceptance database. For an offline startup use different random synthetic hex strings for each empty GitHub field in the API and worker examples. Keep the read probes disabled, worker fake and executor inactive. Do not send events or start OAuth with these placeholders.

The API requires GITHUB_WEBHOOK_SECRET, GITHUB_READ_TOKEN, GITHUB_OAUTH_CLIENT_ID, GITHUB_OAUTH_CLIENT_SECRET, TRIAGE_REVIEW_ORIGIN (bare HTTPS origin) and TRIAGE_REVIEWERS (positive numeric IDs separated by commas). Worker requires its own GITHUB_READ_TOKEN. Never load API variables into another role. Use the [runbook](operations.md) before considering any connected deployment.

## Startup and health

Each JVM waits for an authenticated PostgreSQL connection and a successful `SELECT 1` before continuing startup. The defaults are a 60-second deadline and a 2-second retry interval. Override them with `TRIAGE_STARTUP_DATABASETIMEOUT` and `TRIAGE_STARTUP_RETRYINTERVAL`. Both must be positive, and the interval must be shorter than the deadline. Confirmed authentication errors fail immediately.

The application sets the JVM-wide timezone to UTC before JDBC connects, regardless of the host timezone. Maven and packaged application launches use the same initializer. Local launch settings can omit the temporary `JAVA_TOOL_OPTIONS=-Duser.timezone=UTC` workaround.

| API endpoint | Meaning |
| --- | --- |
| `GET /actuator/health` | Aggregate health status. |
| `GET /actuator/health/liveness` | JVM liveness. A database outage does not change liveness. |
| `GET /actuator/health/readiness` | Boot is accepting traffic and an authenticated PostgreSQL probe succeeds. |

Query these paths on API management loopback only, for example `Invoke-RestMethod http://127.0.0.1:8081/actuator/health/readiness` on a host JVM. Details are hidden. Worker and executor have no HTTP listener. They check the migrated schema before startup and never run Flyway.

## Verify with Testcontainers

Use Java 21 and a running Docker daemon with Linux container support. From the repository root, run `.\mvnw.cmd clean verify`. The build runs the focused tests and the real PostgreSQL integration suite. Testcontainers pulls `postgres:16.16`, assigns its own ports, and removes its test container at suite teardown. The suite uses synthetic credentials and a separate database for every case. It does not use the Compose service or the native PostgreSQL listener.

Use `.\mvnw.cmd test` for the Docker-independent tests, including the local WireMock exchange. Full verification requires Docker. There is no automatic fallback to an embedded or mocked database.

## Storage, shutdown and troubleshooting

```powershell
docker compose --env-file .env down
```

Plain `down` preserves the project's named `postgres_data` volume. Keep the same Compose project name when restarting the database. The image applies the initialization variables only to a new data directory. Editing `.env` does not update an existing database name, role or password. Use the credentials from the initialized database or update that role explicitly through an authorized database session. Preserve the volume when troubleshooting. [PostgreSQL image initialization](https://github.com/docker-library/docs/blob/master/postgres/README.md#environment-variables)

- **Missing input** — Fill in the named key and check for a shell variable that overrides the file.
- **Port already in use** — Identify the owner of host port 5433 before starting Compose. The mapping leaves native PostgreSQL installations on host port 5432 undisturbed.
- **Authentication failure with a healthy container** — Check the JVM credential values against the initialized database.
- **Connection refused** — Check container health and confirm the JDBC URL uses the published hostname and port.
- **Image pull failure** — Check the exact `postgres:16.16` tag against the registry and your Docker platform before changing the pin.
