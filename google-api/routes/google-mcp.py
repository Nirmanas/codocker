import asyncio
from pathlib import Path
from threading import Lock

import httpx2
from fastmcp.exceptions import ToolError
from google.auth.credentials import TokenState
from google.auth.transport.requests import Request
from google.oauth2.credentials import Credentials

from gateway import mcp_proxy

SHEETS_MCP = "https://sheetsmcp.googleapis.com/mcp/v1self"
DRIVE_FILES = "https://www.googleapis.com/drive/v3/files"
TOKEN_FILE = Path(__file__).resolve().parents[1] / "credentials" / "google.json"


class GoogleAuth(httpx2.Auth):
    def __init__(self):
        self.credentials = None
        self.lock = Lock()

    def _access_token(self):
        # Google refreshes synchronously. Share one refresh across concurrent jobs.
        with self.lock:
            if self.credentials is None:
                self.credentials = Credentials.from_authorized_user_file(TOKEN_FILE)
            if self.credentials.token_state != TokenState.FRESH:
                self.credentials.refresh(Request())
            return self.credentials.token

    async def async_auth_flow(self, request):
        token = await asyncio.to_thread(self._access_token)
        request.headers["Authorization"] = f"Bearer {token}"
        response = yield request
        if response.status_code == 401:
            # Refresh on the next request. Never replay a possible write.
            await asyncio.to_thread(self._invalidate, token)

    def _invalidate(self, token):
        with self.lock:
            if self.credentials.token == token:
                self.credentials.token = None


def create_server():
    auth = GoogleAuth()
    proxy = mcp_proxy("Google Sheets", SHEETS_MCP, auth)

    # Sheets MCP operates on known IDs. Keep Drive discovery on the same endpoint.
    @proxy.tool(annotations={"readOnlyHint": True, "destructiveHint": False})
    async def list_spreadsheets() -> list[dict]:
        """List accessible Google Sheets files with id, name and canEdit."""
        params = {
            "q": "mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false",
            "fields": "nextPageToken,incompleteSearch,files(id,name,capabilities(canEdit))",
            "supportsAllDrives": "true",
            "includeItemsFromAllDrives": "true",
            "pageSize": 100,
        }
        files = []
        async with httpx2.AsyncClient(auth=auth, timeout=30) as client:
            while True:
                response = await client.get(DRIVE_FILES, params=params)
                response.raise_for_status()
                page = response.json()
                if page.get("incompleteSearch"):
                    raise ToolError("Google Drive returned an incomplete search")
                for item in page.get("files", []):
                    files.append(
                        {
                            "id": item["id"],
                            "name": item["name"],
                            "canEdit": item.get("capabilities", {}).get(
                                "canEdit", False
                            ),
                        }
                    )
                if not page.get("nextPageToken"):
                    return files
                params["pageToken"] = page["nextPageToken"]

    return proxy.http_app(path="/mcp", allowed_hosts=["google-api"])
