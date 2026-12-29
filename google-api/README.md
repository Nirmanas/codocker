# MCP gateway

The Compose service keeps the name `google-api`. Codex reads
[config.toml](config.toml) at `/etc/codex/config.toml` in the agents container.
The only configured server is `google_sheets`, using Streamable HTTP at
`http://google-api:8000/google/mcp`. No gateway port is published.

The worker sets `default_tools_approval_mode = "approve"` for this server.
Codex can call all its tools, including writes and clears, without a human
prompt. Google can still require consent or deny an operation.

The gateway uses FastMCP to proxy Google's [Sheets MCP tools](https://developers.google.com/workspace/sheets/api/reference/mcp)
at `https://sheetsmcp.googleapis.com/mcp/v1self`. This is Google's self-mode
endpoint for clients without interactive approval prompts. Google policies
can still block actions. A local `list_spreadsheets` tool uses Drive metadata
to find file IDs and edit permissions. The old REST endpoints and XLSX export
have been removed.

## Authorize Google once

**Choose the account carefully.** Any caller on the private network can use
the tools with the authorized account's permissions. A personal account can
expose more files than the previous service account. For comparable isolation,
use a dedicated Google account with only the intended sheets shared to it.
Keep the gateway on a trusted network.

1. Follow [Google's Sheets MCP setup](https://developers.google.com/workspace/sheets/api/guides/configure-mcp-server).
   Enable the Sheets API, Sheets MCP API and Drive API. Use an OAuth client
   with **Use this client for an AI-powered agent** enabled. Allow the
   `spreadsheets` and `drive.metadata.readonly` scopes. Add the account as a
   test user if required.
2. Download the OAuth client JSON to a private location outside the repository.
   Use a desktop client with loopback redirects or a web client with the exact
   redirect URI `http://127.0.0.1:8001/`. The old `google-cloud-key.json`
   service-account key cannot be used for this flow.
3. On a computer with a browser, from this directory in a Python 3.12 virtual
   environment, run the following with the actual client file path.

   ```sh
   python -m pip install -r requirements-login.txt
   python login.py /private/path/client_secret.json
   ```

   The temporary loopback listener closes after authorization. The helper
   writes `credentials/google.json` with the refresh token and client details.
   Keep this file private. For a remote server, securely copy only that file
   to `google-api/credentials/google.json` on the Docker host. Restrict its
   permissions to the operator and gateway. Never put it in a job workspace.
4. From the repository root, rebuild the services and check Codex configuration.

   ```sh
   docker compose up -d --build
   docker compose exec agents codex mcp get google_sheets
   ```

   Check live access with a read-only job asking Codex to call
   `list_spreadsheets` and `get_spreadsheet` for a known file. The configuration
   check alone does not verify Google's permissions.

Only the gateway mounts the credentials directory, read-only. Access tokens
are cached in memory and refreshed on demand. A 401 invalidates the cached
token for the next request. The gateway does not retry the failed write.
If consent expires or is revoked, run the helper again, replace the file
and run `docker compose restart google-api`. There are no login, callback or
token routes in the running gateway.

## Add an integration

Create a module in `routes/` following [google-mcp.py](routes/google-mcp.py).
Use `gateway.mcp_proxy` with a fixed HTTPS endpoint and the provider's
`httpx2.Auth` implementation. Return the server's HTTP app at `/mcp`, register
its prefix in `app.py`, and add its internal URL to `config.toml`. For unattended
calls, set `default_tools_approval_mode = "approve"` in each new server's
`[mcp_servers.<name>]` section. Mount any
additional secrets only in the gateway. Rebuild and restart after changes.

## Local tests

From this directory with a Python virtual environment active, run
`python -m pip install -r requirements-test.txt` and `python -m unittest -v`.
Tests use a simulated upstream and temporary credentials.
