import asyncio
import json
import tomllib
import unittest
from importlib import import_module
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import httpx2
from fastapi.testclient import TestClient
from fastmcp import FastMCP
from google.oauth2.credentials import Credentials

import login
from app import create_app

google = import_module("routes.google-mcp")
config = tomllib.loads(Path(__file__).with_name("config.toml").read_text())
URL = config["mcp_servers"]["google_sheets"]["url"]


class GatewayTest(unittest.TestCase):
    def setUp(self):
        upstream = FastMCP("Mock Google")

        @upstream.tool
        def get_values(spreadsheet_id: str) -> str:
            return f"data from {spreadsheet_id}"

        backend = upstream.http_app(
            path="/mcp/v1self",
            stateless_http=True,
            json_response=True,
            allowed_hosts=["sheetsmcp.googleapis.com"],
        )
        self.enterContext(TestClient(backend))
        transport = httpx2.ASGITransport(app=backend)
        self.requests = []

        async def send(_, request):
            self.requests.append(request)
            if request.url.host == "www.googleapis.com":
                if request.url.params.get("pageToken") == "more":
                    return httpx2.Response(
                        200, json={"files": [{"id": "2", "name": "B"}]}
                    )
                return httpx2.Response(
                    200,
                    json={
                        "files": [
                            {"id": "1", "name": "A", "capabilities": {"canEdit": True}}
                        ],
                        "nextPageToken": "more",
                    },
                )
            return await transport.handle_async_request(request)

        self.enterContext(
            patch.object(httpx2.AsyncHTTPTransport, "handle_async_request", send)
        )
        self.enterContext(
            patch.object(
                Credentials,
                "from_authorized_user_file",
                return_value=Credentials("gateway-secret"),
            )
        )
        self.client = self.enterContext(
            TestClient(
                create_app(),
                headers={
                    "accept": "application/json, text/event-stream",
                    "authorization": "Bearer caller",
                    "x-goog-user-project": "untrusted",
                },
            )
        )

    def rpc(self, method, params):
        response = self.client.post(
            URL, json={"jsonrpc": "2.0", "id": 1, "method": method, "params": params}
        )
        self.assertEqual(response.status_code, 200, response.text)
        self.assertNotIn("gateway-secret", response.text)
        data = next(
            line[6:] for line in response.text.splitlines() if line.startswith("data: ")
        )
        message = json.loads(data)
        self.assertNotIn("error", message)
        return message["result"], response.headers

    def test_google_mcp(self):
        _, headers = self.rpc(
            "initialize",
            {
                "protocolVersion": "2025-06-18",
                "capabilities": {},
                "clientInfo": {"name": "codex", "version": "1"},
            },
        )
        self.client.headers["mcp-session-id"] = headers["mcp-session-id"]
        self.client.headers["mcp-protocol-version"] = "2025-06-18"
        response = self.client.post(
            URL, json={"jsonrpc": "2.0", "method": "notifications/initialized"}
        )
        self.assertEqual(response.status_code, 202)
        listing, _ = self.rpc("tools/list", {})
        discovery = next(
            t for t in listing["tools"] if t["name"] == "list_spreadsheets"
        )
        self.assertTrue(discovery["annotations"]["readOnlyHint"])
        self.assertFalse(discovery["annotations"]["destructiveHint"])
        self.assertEqual(
            {t["name"] for t in listing["tools"]}, {"get_values", "list_spreadsheets"}
        )
        result, _ = self.rpc(
            "tools/call", {"name": "get_values", "arguments": {"spreadsheet_id": "123"}}
        )
        self.assertEqual(result["content"][0]["text"], "data from 123")
        result, _ = self.rpc(
            "tools/call", {"name": "list_spreadsheets", "arguments": {}}
        )
        self.assertEqual(
            result["structuredContent"]["result"],
            [
                {"id": "1", "name": "A", "canEdit": True},
                {"id": "2", "name": "B", "canEdit": False},
            ],
        )
        for request in self.requests:
            self.assertIn(
                str(request.url).split("?")[0], {google.SHEETS_MCP, google.DRIVE_FILES}
            )
            self.assertEqual(request.headers["authorization"], "Bearer gateway-secret")
            self.assertNotIn("x-goog-user-project", request.headers)

    def test_no_other_routes(self):
        for path in [
            "/auth/callback",
            "/mcp",
            "/google/token",
            "/spreadsheets",
            "/github/mcp",
        ]:
            self.assertEqual(self.client.get(path).status_code, 404)
        self.assertFalse(self.requests)


class OAuthTest(unittest.IsolatedAsyncioTestCase):
    async def test_refresh_and_rejection(self):
        auth = google.GoogleAuth()
        auth.credentials = Credentials(None)
        calls = []

        def refresh(request):
            auth.credentials.token = "new"

        def reject(request):
            calls.append(request.headers["authorization"])
            return httpx2.Response(401)

        with patch.object(auth.credentials, "refresh", side_effect=refresh) as renew:
            async with httpx2.AsyncClient(
                auth=auth, transport=httpx2.MockTransport(reject)
            ) as client:
                await asyncio.gather(
                    *(asyncio.to_thread(auth._access_token) for _ in range(5))
                )
                renew.assert_called_once()
                response = await client.post(google.SHEETS_MCP)
                self.assertEqual(response.status_code, 401)
                self.assertEqual(calls, ["Bearer new"])
                self.assertIsNone(auth.credentials.token)
                await client.get(google.DRIVE_FILES)
                self.assertEqual(renew.call_count, 2)

    def test_login_saves_only_offline_credentials(self):
        with (
            TemporaryDirectory() as directory,
            patch.object(login, "OUTPUT", Path(directory) / "google.json"),
            patch.object(login.InstalledAppFlow, "from_client_secrets_file") as create,
        ):
            flow = create.return_value
            flow.run_local_server.return_value = Credentials(
                "short-lived",
                refresh_token="long-lived",
                client_id="id",
                client_secret="secret",
                scopes=login.SCOPES,
            )
            login.login("client.json")
            stored = Credentials.from_authorized_user_file(login.OUTPUT)
            self.assertIsNone(stored.token)
            self.assertEqual(stored.refresh_token, "long-lived")
            self.assertEqual(stored.scopes, login.SCOPES)
            flow.run_local_server.return_value = Credentials("no-refresh")
            with self.assertRaises(RuntimeError):
                login.login("client.json")
            self.assertEqual(
                Credentials.from_authorized_user_file(login.OUTPUT).refresh_token,
                "long-lived",
            )
