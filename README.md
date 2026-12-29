# agents

This project was created using the [Ktor Project Generator](https://start.ktor.io).

Here are some useful links to get you started:

* [Ktor Documentation](https://ktor.io/docs/home.html)
* [Ktor GitHub page](https://github.com/ktorio/ktor)
* [Ktor Slack chat](https://app.slack.com/client/T09229ZC6/C0A974TJ9). [Request an invite](https://surveys.jetbrains.com/s3/kotlin-slack-sign-up).

## Features

Here's a list of features included in this project:

| Name | Description |
|------|-------------|

## Building & Running

To build or run the project, use one of the following tasks:

| Task              | Description       |
|-------------------|-------------------|
| `./gradlew test`  | Run the tests     |
| `./gradlew build` | Build the project |
| `./gradlew run`   | Run the server    |

Set `API_KEY` in the server's environment before starting it. For a local run in PowerShell:

```powershell
$env:API_KEY = Read-Host -MaskInput "API key"
.\gradlew.bat run
```

If the server starts successfully, you'll see the following output:

```
2024-12-04 14:32:45.584 [main] INFO  Application - Application started in 0.303 seconds.
2024-12-04 14:32:45.682 [main] INFO  Application - Responding at http://0.0.0.0:8080
```

## Docker Compose

For Google Sheets jobs, [authorize the MCP gateway](google-api/README.md)
before starting Compose. Only the gateway loads Google credentials.

Set `API_KEY` in `.env` or in your shell before starting the service.

```sh
docker compose up --build -d
```

The API listens at `http://127.0.0.1:8080`. To authenticate Codex for jobs, set `CODEX_API_KEY` in `.env` before starting Compose or sign in once using the following command.

```sh
docker compose run --rm agents codex login --device-auth
```

- `app-data` stores the SQLite database, job workspaces, results, and logs.
- `codex-data` stores Codex credentials, configuration, and sessions.
- `github-data` stores GitHub CLI credentials and configuration.

The container runs as a non-root user with Linux capabilities dropped. Compose relaxes Docker's default seccomp and AppArmor profiles so Codex can create its own workspace sandbox with bubblewrap. The Linux host must allow unprivileged user namespaces.

## Discord notifications

Install your bot in the Discord server and give it **View Channel**, **Send Messages**, and **Embed Links** in the target channel. Copy the channel ID with Discord's Developer Mode enabled and get the bot token from the **Bot** page in the [Discord Developer Portal](https://discord.com/developers/applications).

Set these values in your local `.env` for Docker Compose. For `./gradlew run`, set the same variables in your shell before starting the server. The bot token is the credential for posting messages.

```dotenv
DISCORD_CHANNEL_ID=
DISCORD_BOT_TOKEN=
```

When both settings are present, each queued job asks Codex to produce a Discord message as its final JSON response. The worker sends the response's `content` and `embeds` directly to the channel. If Codex produces no usable Discord message, the worker posts a short job-status update. The original response stays in `result.txt`, and delivery errors are logged independently of the job status. See [the agent instructions](AGENTS.md#discord-job-output) for the response format.

Call `sendMessage` from a coroutine. Put a URL directly in the message or set an embed's `url` to make its title clickable.

```kotlin
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import nb.api.services.DiscordService

suspend fun notifyBuild() {
    val discord = DiscordService()
    discord.sendMessage("Build complete: https://example.com/builds/42")
    discord.sendMessage(
        message = "A new build is ready.",
        embeds = listOf(buildJsonObject {
            put("title", "Build #42")
            put("url", "https://example.com/builds/42")
            put("description", "All checks passed.")
        }),
    )
}
```

Pass `embeds` alone to send an embed-only message. Discord API errors surface as `IOException` with the HTTP status. See the [Discord message API](https://docs.discord.com/developers/resources/message#create-message) for embed fields and limits.

## GitHub login

The image includes GitHub CLI (`gh`) and configures Git to use it for HTTPS authentication to GitHub. After rebuilding and starting the service, sign in once:

```sh
docker compose up --build -d
docker compose exec agents gh auth login --hostname github.com --git-protocol https --web --insecure-storage
```

Follow the terminal prompts, then open the displayed link in your browser and enter the one-time code. Complete authorization in the browser and wait for the command to finish. This uses GitHub CLI's [browser login flow](https://cli.github.com/manual/gh_auth_login).

Credentials are stored as a plain text token in the `github-data` volume at `/home/agents/.config/gh`, which is set through [`GH_CONFIG_DIR`](https://cli.github.com/manual/gh_help_environment). Keep this volume private. The login survives container restarts, rebuilds, and recreation as long as the volume is retained. Jobs running as the `agents` user share this login when using `gh` or Git with HTTPS GitHub URLs.

Check or remove the login with:

```sh
docker compose exec agents gh auth status --hostname github.com
docker compose exec agents gh auth logout --hostname github.com
```

## Codex device login

Both login endpoints require `Authorization: Bearer <API_KEY>`.

- `GET /api/codex/login` starts a background `codex login --device-auth` attempt and returns `202 Accepted` immediately. Repeated requests reuse an active or successful attempt.
- `GET /api/codex/login/status` returns `status`, `active`, `authorized`, `loginLink`, and `output`. Poll this endpoint to get the browser link and one-time code in `output`, then finish signing in in your browser. Failed attempts also return an `error` and, when available, an `exitCode`.

The status is `idle` before an attempt, `pending` while it runs, and `succeeded` or `failed` after it exits. `authorized` describes this attempt's result; it does not check credentials from previous server runs. A failed attempt can be retried by calling the login endpoint again.

Closing the HTTP request does not stop login. Keep the server/container running until login succeeds. Attempt status is held in memory; the Codex CLI saves credentials in its usual location (the `codex-data` volume in Compose). The manager uses the same `CODEX_EXECUTABLE` setting as the job worker and stops any active login process when the application shuts down.

## Job queue

The server creates a SQLite `jobs` table on startup. It uses `jobs.db` in the working directory by default. Set `JOBS_DATABASE_PATH` to use a different database file.

Job endpoints require `Authorization: Bearer <API_KEY>`. Missing or invalid tokens receive `401 Unauthorized`. The `GET /api` endpoint is public.

- `GET /api/agents/jobs` lists one-time jobs with id, status, createdAt and payload, newest first. Historical jobs from before schedule tracking are included because their origin is unknown.
- `DELETE /api/agents/jobs/{id}` removes a queued or finished one-time job (204). A running job returns 409. Unknown IDs return 404. Files in the job workspace are retained.
- `POST /api/agents/jobs` accepts a JSON object, stores it with status `queued`, and returns `202 Accepted` with an `id` and a `Location` header.
- `POST /api/agents/jobs/daily` accepts the same JSON object and queues the first run immediately. It returns `202 Accepted` with `scheduleId`, `jobId` for the first run, `nextRunAt` in UTC, and a `Location` header for the first run's status.
- `GET /api/agents/jobs/daily` returns all daily schedules ordered by their next run. Each entry contains `scheduleId`, the original `payload`, and `nextRunAt` in UTC.
- `DELETE /api/agents/jobs/daily/{scheduleId}` removes a daily schedule and returns `204 No Content`, or `404 Not Found` for an unknown schedule. Runs already queued, running, or finished remain in the job queue and history.
- `GET /api/agents/jobs/{id}` returns the job's `id`, `status`, and `createdAt`. An unknown ID returns `404 Not Found`.

### Model and reasoning options

Both POST routes accept optional top-level `model` and `reasoningEffort` strings. For example, a request body can be

```json
{"prompt":"Review the build","model":"gpt-6-luna","reasoningEffort":"high"}
```

Use authenticated `GET /api/agents/jobs/options` to populate selectors. It returns `defaults` and a `models` array with `model` and `reasoningEfforts` for each entry. The server validates exact, case-sensitive values using the visible catalog captured from `codex debug models` in `JobOptions.kt`. Account access can vary. Refresh the enum when the CLI catalog changes. Invalid values, including null and unsupported combinations, return `400` before anything is queued.

Each omitted field uses its own `application.yaml` default. Set `CODEX_MODEL` (default `gpt-6.2-sol`) and `CODEX_MODEL_REASONING_EFFORT` (default `medium`) to override them. The server saves both resolved values in SQLite at submission, including for all future runs of a daily schedule. On migration, existing records receive the defaults in effect at migration time because earlier settings were never recorded.

Both POST responses, both lists, and individual job responses include the effective `model` and `reasoningEffort` at the top level. Lists retain the original request in `payload`.

### Job execution

A background worker starts one job at a time using `codex exec`. It passes the nonblank `prompt` string on standard input, or the entire JSON object when there is no nonblank string prompt. The job moves from `queued` to `running`, then to `succeeded` on exit code zero or `failed` if execution fails. Queued jobs are picked up when the server starts. An abrupt server exit can leave its current job in `running`.

Daily schedules reuse the original job payload and queue a run at 08:00 each day in `Europe/Vilnius`. They persist in SQLite across restarts. Each check queues one run for schedules whose run time has arrived, then advances them to 08:00 tomorrow. This includes one catch-up run if the server missed several days. Each successful `POST /api/agents/jobs/daily` creates a separate schedule.

Install and authenticate the Codex CLI for the account running the server. The worker uses `codex` from the server's executable search path by default. Set `CODEX_EXECUTABLE` to the full path of the native executable to override it. See [Codex non-interactive mode](https://learn.chatgpt.com/docs/non-interactive-mode).

The worker creates `job-workspaces` next to the database by default. Set `JOBS_WORKSPACE_ROOT` to place it elsewhere. Each job runs with workspace write permissions in `<root>/<id>/workspace`. Its standard output is saved to `<root>/<id>/result.txt` and its diagnostics to `<root>/<id>/codex.log`.
