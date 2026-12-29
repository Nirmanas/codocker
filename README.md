# Codocker

Codocker is a self-hosted API for running Codex jobs once or on a daily schedule. It stores jobs in SQLite and can send results to Discord or work with Google Sheets.

## Run on Linux with Docker Compose

You'll need Docker Engine with the Compose plugin, OpenSSL, curl, and a Codex account. Your Linux host must allow unprivileged user namespaces.

From the repository root, generate a private API key on first setup. Skip this step if you already have an `.env` file with `API_KEY` set.

```bash
(umask 077; set -eC; key=$(openssl rand -hex 32); echo "API_KEY=$key" > .env)
```

Start the services and follow the sign-in instructions in your terminal. Compose saves your Codex login across restarts.

```bash
docker compose up -d --build
docker compose exec agents codex login --device-auth
```

Check that the API returns `API v. 1`.

```bash
curl -fsS http://127.0.0.1:6653/api
```

Keep `.env` private and the API bound to localhost. Anyone with `API_KEY` can run jobs that use your connected accounts without further approval.

To stop the services and keep your data, run `docker compose down`.
