import unittest
from io import BytesIO
from unittest.mock import patch

import requests
from fastapi.testclient import TestClient
from openpyxl import load_workbook

from app import app

URL = "/spreadsheets/test-id/values?range='My Sheet'!A1:B2"
TARGET = "https://sheets.googleapis.com/v4/spreadsheets/test-id/values/%27My%20Sheet%27%21A1%3AB2"
DATA = {"values": [["=test", 42], [True, None]]}


class SheetsTests(unittest.TestCase):
    def setUp(self):
        self.enterContext(patch("app.Credentials.from_service_account_file"))
        session = self.enterContext(patch("app.AuthorizedSession"))
        self.request = session.return_value.__enter__.return_value.request
        self.response = self.request.return_value
        self.response.status_code = 200
        self.response.json.return_value = DATA.copy()
        self.client = self.enterContext(TestClient(app))

    def test_read(self):
        self.assertEqual(self.client.get(URL).json(), DATA)
        self.assertEqual(self.request.call_args.args, ("GET", TARGET))
        self.response.json.return_value = {}
        self.assertEqual(self.client.get(URL).json()["values"], [])

    def test_excel(self):
        response = self.client.get(URL + "&format=xlsx")
        sheet = load_workbook(BytesIO(response.content)).active
        self.assertEqual(sheet["A1"].data_type, "s")
        self.assertEqual(sheet["A1"].value, "=test")
        self.assertEqual(sheet["B1"].value, 42)

    def test_writes(self):
        for method, suffix in [("POST", ":append"), ("PUT", "")]:
            result = self.client.request(method, URL, json=DATA)
            self.assertEqual(result.status_code, 200)
            args, kwargs = self.request.call_args
            self.assertEqual(args, (method, TARGET + suffix))
            self.assertEqual(kwargs["json"], DATA)
            params = {"valueInputOption": "RAW"}
            if method == "POST":
                params["insertDataOption"] = "INSERT_ROWS"
            self.assertEqual(kwargs["params"], params)

    def test_invalid_input(self):
        for values in ([], [[]], [{"bad": 1}], [[{}]]):
            self.assertEqual(
                self.client.put(URL, json={"values": values}).status_code, 422
            )
        self.request.assert_not_called()

    def test_failures(self):
        self.response.status_code = 403
        self.assertEqual(self.client.get(URL).status_code, 403)
        self.request.side_effect = requests.Timeout()
        self.assertEqual(self.client.get(URL).status_code, 504)

    def test_list_spreadsheets(self):
        self.response.json.side_effect = [
            {
                "nextPageToken": "next",
                "files": [
                    {"id": "a", "name": "Budget", "capabilities": {"canEdit": True}}
                ],
            },
            {
                "files": [
                    {"id": "b", "name": "Expenses", "capabilities": {"canEdit": False}}
                ]
            },
        ]
        self.assertEqual(
            self.client.get("/spreadsheets").json(),
            [
                {"id": "a", "name": "Budget", "canEdit": True},
                {"id": "b", "name": "Expenses", "canEdit": False},
            ],
        )
        first, second = self.request.call_args_list
        self.assertEqual(
            first.args, ("GET", "https://www.googleapis.com/drive/v3/files")
        )
        params = first.kwargs["params"]
        self.assertIn("trashed = false", params["q"])
        self.assertIn("application/vnd.google-apps.spreadsheet", params["q"])
        self.assertNotIn("pageToken", params)
        self.assertEqual(second.kwargs["params"]["pageToken"], "next")

    def test_empty_and_incomplete_search(self):
        self.response.json.side_effect = [{"files": []}, {"incompleteSearch": True}]
        self.assertEqual(self.client.get("/spreadsheets").json(), [])
        self.assertEqual(self.client.get("/spreadsheets").status_code, 502)

    def test_create_sheet(self):
        properties = {"sheetId": 42, "title": "Laptop Offers"}
        self.response.json.return_value = {
            "replies": [{"addSheet": {"properties": properties}}]
        }
        result = self.client.post(
            "/spreadsheets/test-id/sheets", json={"title": " Laptop Offers "}
        )
        self.assertEqual(result.status_code, 201)
        self.assertEqual(result.json(), {"id": 42, "title": "Laptop Offers"})
        args, kwargs = self.request.call_args
        self.assertEqual(
            args,
            (
                "POST",
                "https://sheets.googleapis.com/v4/spreadsheets/test-id:batchUpdate",
            ),
        )
        self.assertEqual(
            kwargs["json"],
            {"requests": [{"addSheet": {"properties": {"title": "Laptop Offers"}}}]},
        )

    def test_invalid_sheet_title(self):
        for body in ({}, {"title": "   "}, {"title": "x" * 101}, {"title": 42}):
            result = self.client.post("/spreadsheets/test-id/sheets", json=body)
            self.assertEqual(result.status_code, 422)
        self.request.assert_not_called()

    def test_create_sheet_rejected(self):
        for status in (400, 403, 404):
            self.response.status_code = status
            result = self.client.post(
                "/spreadsheets/test-id/sheets", json={"title": "Offers"}
            )
            self.assertEqual(result.status_code, status)

    def test_list_sheets(self):
        self.response.json.return_value = {
            "sheets": [{"properties": {"sheetId": 0, "title": "First"}}]
        }
        self.assertEqual(
            self.client.get("/spreadsheets/test-id/sheets").json(),
            [{"id": 0, "title": "First"}],
        )
        self.assertEqual(
            self.request.call_args.args,
            ("GET", "https://sheets.googleapis.com/v4/spreadsheets/test-id"),
        )
        self.assertEqual(
            self.request.call_args.kwargs["params"]["fields"],
            "sheets(properties(sheetId,title))",
        )
