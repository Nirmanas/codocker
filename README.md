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

## Job queue

The server creates a SQLite `jobs` table on startup. It uses `jobs.db` in the working directory by default. Set `JOBS_DATABASE_PATH` to use a different database file.

Both job endpoints require `Authorization: Bearer <API_KEY>`. Missing or invalid tokens receive `401 Unauthorized`. The `GET /api` endpoint is public.

- `POST /api/agents/jobs` accepts a JSON object, stores it with status `queued`, and returns `202 Accepted` with an `id` and a `Location` header.
- `GET /api/agents/jobs/{id}` returns the job's `id`, `status`, and `createdAt`. An unknown ID returns `404 Not Found`.
