# Google Sheets API

Start the service from the repository root with `docker compose up -d --build google-api`.
Compose mounts
`google-api/google-cloud-key.json` read-only at `/app/google-cloud-key.json`.
Enable the Google Sheets and Google Drive APIs for the service account's project and share each
spreadsheet with the key's `client_email` as an Editor for writes or Viewer for reads.
No caller authentication is required. Any caller that can reach the service can use
the service account's Sheets permissions. Keep the network restricted to trusted containers.

Use `http://google-api:8000` from the Compose network. No host port is published.
The service needs outbound HTTPS for Google authentication and Sheets requests.

## Examples

Run these commands from a container on that network with curl installed.
Discover spreadsheet IDs and tab titles first. Drive discovery uses the read-only
metadata scope and follows all result pages. It lists Google Sheets files outside
the trash. The file-level `canEdit` flag does not override protected ranges.
For values requests, use A1 notation and URL-encode spaces and other special characters.

```sh
base="http://google-api:8000/spreadsheets"

# List files with id, name and canEdit
curl -fsS "$base"

# Set SPREADSHEET_ID to a returned file id and list tabs with id and title
curl -fsS "$base/$SPREADSHEET_ID/sheets"

# Optional. Create a blank tab if needed. HTTP 201 returns its id and title.
curl -fsS -X POST "$base/$SPREADSHEET_ID/sheets" -H 'Content-Type: application/json' \
  -d '{"title":"Laptop Offers"}'

# Substitute the returned tab title for Sheet1 below
url="$base/$SPREADSHEET_ID/values"

# Read rows as JSON
curl -fsS "$url?range=Sheet1!A1:B20"

# Download the displayed values as a single-sheet Excel workbook
curl -fsS "$url?range=Sheet1!A1:B20&format=xlsx" -o data.xlsx

# Append rows after the table in columns A and B
curl -fsS -H 'Content-Type: application/json' -X POST \
  "$url?range=Sheet1!A:B" -d '{"values":[["Alice",10],["Bob",20]]}'

# Replace the value in B2
curl -fsS -H 'Content-Type: application/json' -X PUT \
  "$url?range=Sheet1!B2" -d '{"values":[[15]]}'
```

Writes use RAW input. Strings stay literal, including text beginning with an equals sign.
Use JSON null to skip a cell and an empty string to clear it. A POST retry can
duplicate rows if Google completed the first request before a timeout.
Excel downloads contain displayed values only. Original formatting and formulas
are omitted. Use bounded ranges because the workbook is assembled in memory.

## Tests

From this directory with Python 3.12 and a virtual environment activated, run
`python -m pip install -r requirements-test.txt` and `python -m unittest -v`.
Tests mock Google requests and require no key.
