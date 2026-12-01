# Docker Compose in production

Runs Cryptomator Hub with bundled Keycloak and PostgreSQL on a single Docker host, behind [Traefik](https://traefik.io/) with Let's Encrypt certificates. You need [`compose.yaml`](compose.yaml) and [`.env.template`](.env.template); the comments in `compose.yaml` explain how to swap in an existing proxy, PostgreSQL or Keycloak.

Requirements: Docker Compose ≥ 2.23.1, a host reachable from the internet on ports 80 and 443, DNS records for the two hostnames.

1. `install -m 600 .env.template .env` and fill in all values in `.env` (or provide them as environment variables):

   | Variable | Meaning | Used in |
   |---|---|---|
   | `HUB_HOSTNAME` | Public hostname of Hub | Traefik router, realm redirect URI, realm `frame-ancestors` |
   | `KEYCLOAK_HOSTNAME` | Public hostname of Keycloak | Traefik router, `KC_HOSTNAME`, `HUB_KEYCLOAK_PUBLIC_URL`, `QUARKUS_OIDC_TOKEN_ISSUER`, Hub's CSP `connect-src` |
   | `ACME_EMAIL` | Contact address for Let's Encrypt | Traefik ACME resolver |
   | `HUB_ADMIN_PASSWORD` | Initial password of Hub's `admin` user; must be changed on first login | realm |
   | `KEYCLOAK_ADMIN_PASSWORD` | Password of Keycloak's bootstrap admin `admin` | `KC_BOOTSTRAP_ADMIN_PASSWORD` |
   | `HUB_SYSTEM_CLIENT_SECRET` | Secret of the `cryptomatorhub-system` client, used by Hub to sync users and groups | `HUB_KEYCLOAK_SYSTEM_CLIENT_SECRET`, realm |
   | `HUB_DB_PASSWORD` | Password of the `hub` database user | `POSTGRES_PASSWORD`, `QUARKUS_DATASOURCE_PASSWORD` |
   | `KEYCLOAK_DB_PASSWORD` | Password of the `keycloak` database user | `KC_DB_PASSWORD`, `create-keycloak-db` config |

   Generate secrets with `openssl rand -hex 32`. They end up verbatim in the realm JSON and an SQL statement, so avoid quotes, backslashes and `$`.
2. `docker compose up -d` — refuses to start while any variable is missing.
3. Wait until `docker compose ps` shows all services as `healthy`, then open `https://<HUB_HOSTNAME>` and sign in as `admin`.

Keycloak imports the realm on its first start only. Hostnames and secrets changed in `.env` later must also be changed in the Keycloak admin console (or PostgreSQL, for the database passwords).

For everything else — license, user management, backups, upgrades — see <https://docs.cryptomator.org/hub/>.
