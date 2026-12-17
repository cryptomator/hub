# Development stack with Docker Compose

Two files, for two ways of developing Hub. If you just want to try Hub, use [`../local/`](../local/README.md) instead.

- [`compose.services.yaml`](compose.services.yaml): the backing services only, i.e. Keycloak (seeded with the dev realm) and PostgreSQL.
- [`compose.yaml`](compose.yaml): includes the services file and adds Hub itself from a locally built image.

Prerequisites:

- A checkout of this repository; all commands below run from its root. [`compose.services.yaml`](compose.services.yaml) bind-mounts the dev realm from `backend/src/main/resources/cryptomator-realm.json`.
- Docker or Podman with Compose v2 (≥ 2.23.1).

Keycloak's admin console is at <http://localhost:8180> (`admin` / `admin`), dev users are `admin` / `admin`, `alice` / `asd`, `bob` / `asd`, … from the dev realm.

## With Quarkus dev mode

Nothing to do: `./mvnw quarkus:dev` (in `backend/`) starts the backing services via [Quarkus Compose Dev Services](https://quarkus.io/guides/compose-dev-services), wires Hub up to them and leaves them running on exit, so the next start is fast and reuses them. Quarkus discovers a service by its image name (`postgres`, `keycloak`) and published container port, so keep both when editing the file. Further services can be layered on top by appending more files (e.g. a `compose.services.<name>.yaml`) to `%dev.quarkus.compose.devservices.files`.

Because the services keep running, Hub's data and Keycloak's realm are kept across restarts; the realm file is only imported into an empty database. To stop the services, run `docker compose -p cryptomator-hub-dev down`; add `-v` to also delete the data and start over. The `-p` is required because Quarkus runs the services under the project name set in `application.properties` (`quarkus.compose.devservices.project-name`) instead of the directory-derived `dev`.

## With a locally built Hub image

Use this to test a container build of Hub end-to-end, or to poke at memory settings of the native binary. Additionally requires `pnpm`.

1. Build the frontend, then the backend as a native image (the Dockerfile only copies `backend/src`, so the frontend must be built into it first):

   ```bash
   (cd frontend && pnpm install && pnpm dist)
   docker build -f backend/src/main/docker/Dockerfile.native -t ghcr.io/cryptomator/hub:native backend
   ```
2. `docker compose -f deploy/compose/dev/compose.yaml up`
3. Wait until all services are `healthy`, then open Hub at <http://localhost:8080>.

The `hub` service runs with a 48 MiB memory limit and `-XX:MaximumHeapSizePercent` / `MALLOC_ARENA_MAX` overrides for measuring the native image's footprint; adjust or drop them in `compose.yaml` when you're not interested in memory behaviour. The realm is imported on Keycloak's first boot only — `docker compose -f deploy/compose/dev/compose.yaml down -v` to start over. This stack uses its own compose project (`dev`) and volume, separate from the one Quarkus dev mode manages, but both bind Keycloak to port 8180, so stop the dev mode services first (see above).
