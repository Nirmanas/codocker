import os
from contextlib import asynccontextmanager
from io import BytesIO
from typing import Annotated, Literal
from urllib.parse import quote

import requests
from fastapi import FastAPI, HTTPException, Path, Query, Response
from google.auth.exceptions import GoogleAuthError
from google.auth.transport.requests import AuthorizedSession
from google.oauth2.service_account import Credentials
from openpyxl import Workbook
from openpyxl.utils.exceptions import IllegalCharacterError
from pydantic import BaseModel, ConfigDict, Field

SCOPES = [
    "https://www.googleapis.com/auth/spreadsheets",
    "https://www.googleapis.com/auth/drive.metadata.readonly",
]
DRIVE_FILES = "https://www.googleapis.com/drive/v3/files"
BASE_URL = "https://sheets.googleapis.com/v4/spreadsheets"
XLSX = "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"


@asynccontextmanager
async def lifespan(app: FastAPI):
    key_path = os.getenv("GOOGLE_APPLICATION_CREDENTIALS", "/app/google-cloud-key.json")
    app.state.credentials = Credentials.from_service_account_file(
        key_path, scopes=SCOPES
    )
    yield


app = FastAPI(title="Google Sheets", lifespan=lifespan)
SpreadsheetId = Annotated[str, Path(pattern=r"^[a-zA-Z0-9_-]+$")]
Range = Annotated[str, Query(alias="range", min_length=1, pattern=r"\S")]
Row = Annotated[list[str | bool | int | float | None], Field(min_length=1)]


class Rows(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, allow_inf_nan=False)
    values: list[Row] = Field(min_length=1)


def sheets(method: str, spreadsheet_id: str, cell_range: str, rows: Rows | None = None):
    url = f"{BASE_URL}/{spreadsheet_id}/values/{quote(cell_range, safe='')}"
    params = {}
    if rows:
        params["valueInputOption"] = "RAW"
    if method == "POST":
        url += ":append"
        params["insertDataOption"] = "INSERT_ROWS"

    return google_request(method, url, params, rows.model_dump() if rows else None)


def google_request(method: str, url: str, params: dict, body: dict | None = None):
    service = "Google Drive" if url == DRIVE_FILES else "Google Sheets"
    try:
        with AuthorizedSession(app.state.credentials) as session:
            result = session.request(
                method,
                url,
                params=params,
                json=body,
                timeout=(5, 30),
            )
        if result.status_code in (400, 403, 404, 429):
            raise HTTPException(
                result.status_code,
                {
                    400: "Invalid Google API request",
                    403: f"{service} denied access. Check API enablement and sharing.",
                    404: "Spreadsheet not found or inaccessible",
                    429: f"{service} quota exceeded",
                }[result.status_code],
            )
        result.raise_for_status()
        return result.json()
    except requests.Timeout as exc:
        raise HTTPException(504, f"{service} timed out") from exc
    except (GoogleAuthError, requests.RequestException) as exc:
        raise HTTPException(502, f"{service} request failed") from exc


class Spreadsheet(BaseModel):
    id: str
    name: str
    canEdit: bool


class Sheet(BaseModel):
    id: int
    title: str


class CreateSheet(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    title: str = Field(min_length=1, max_length=100)


@app.get("/spreadsheets")
def list_spreadsheets() -> list[Spreadsheet]:
    params = {
        "q": "mimeType = 'application/vnd.google-apps.spreadsheet' and trashed = false",
        "fields": "nextPageToken,incompleteSearch,files(id,name,capabilities(canEdit))",
        "supportsAllDrives": "true",
        "includeItemsFromAllDrives": "true",
        "pageSize": 100,
    }
    files = []
    while True:
        page = google_request("GET", DRIVE_FILES, params)
        if page.get("incompleteSearch"):
            raise HTTPException(502, "Google Drive returned an incomplete search")
        for item in page.get("files", []):
            files.append(
                Spreadsheet(
                    id=item["id"],
                    name=item["name"],
                    canEdit=item.get("capabilities", {}).get("canEdit", False),
                )
            )
        if not (token := page.get("nextPageToken")):
            return files
        params = {**params, "pageToken": token}


@app.get("/spreadsheets/{spreadsheet_id}/sheets")
def list_sheets(spreadsheet_id: SpreadsheetId) -> list[Sheet]:
    data = google_request(
        "GET",
        f"{BASE_URL}/{spreadsheet_id}",
        {"fields": "sheets(properties(sheetId,title))"},
    )
    return [
        Sheet(id=tab["properties"]["sheetId"], title=tab["properties"]["title"])
        for tab in data.get("sheets", [])
    ]


@app.post("/spreadsheets/{spreadsheet_id}/sheets", status_code=201)
def create_sheet(spreadsheet_id: SpreadsheetId, sheet: CreateSheet) -> Sheet:
    data = google_request(
        "POST",
        f"{BASE_URL}/{spreadsheet_id}:batchUpdate",
        {},
        {"requests": [{"addSheet": {"properties": {"title": sheet.title}}}]},
    )
    properties = data["replies"][0]["addSheet"]["properties"]
    return Sheet(id=properties["sheetId"], title=properties["title"])


def excel_file(values: list) -> Response:
    book = Workbook()
    sheet = book.active
    sheet.title = "Data"

    output = BytesIO()
    try:
        for i, row in enumerate(values, 1):
            for j, value in enumerate(row, 1):
                if isinstance(value, str) and len(value) > 32767:
                    raise HTTPException(422, "Cell exceeds Excel text limit")
                item = sheet.cell(i, j, value)
                if isinstance(value, str):
                    # Preserve text, including strings beginning with "=".
                    item.data_type = "s"
        book.save(output)
    except IllegalCharacterError as exc:
        raise HTTPException(
            422, "A cell contains characters unsupported by Excel"
        ) from exc
    return Response(
        output.getvalue(),
        media_type=XLSX,
        headers={"Content-Disposition": 'attachment; filename="data.xlsx"'},
    )


@app.get("/spreadsheets/{spreadsheet_id}/values")
def read_values(
    spreadsheet_id: SpreadsheetId,
    cell_range: Range,
    format: Literal["json", "xlsx"] = "json",
):
    data = sheets("GET", spreadsheet_id, cell_range)
    data.setdefault("values", [])
    if format == "xlsx":
        return excel_file(data["values"])
    return data


@app.post("/spreadsheets/{spreadsheet_id}/values")
def append_rows(spreadsheet_id: SpreadsheetId, cell_range: Range, rows: Rows):
    return sheets("POST", spreadsheet_id, cell_range, rows)


@app.put("/spreadsheets/{spreadsheet_id}/values")
def update_values(spreadsheet_id: SpreadsheetId, cell_range: Range, rows: Rows):
    return sheets("PUT", spreadsheet_id, cell_range, rows)
