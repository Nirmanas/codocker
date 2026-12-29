"""Run on the operator's computer, separate from the gateway and agents."""

import argparse
import os
from pathlib import Path
from tempfile import NamedTemporaryFile

from google_auth_oauthlib.flow import InstalledAppFlow

SCOPES = [
    "https://www.googleapis.com/auth/spreadsheets",
    "https://www.googleapis.com/auth/drive.metadata.readonly",
]
OUTPUT = Path(__file__).resolve().parent / "credentials" / "google.json"


def login(client_file: str):
    flow = InstalledAppFlow.from_client_secrets_file(client_file, SCOPES)
    credentials = flow.run_local_server(
        host="127.0.0.1", port=8001, access_type="offline", prompt="consent"
    )
    if not credentials.refresh_token:
        raise RuntimeError("Google did not grant offline access. No file was changed.")

    OUTPUT.parent.mkdir(mode=0o700, exist_ok=True)
    with NamedTemporaryFile(
        mode="w", dir=OUTPUT.parent, delete=False, encoding="utf-8"
    ) as temp:
        temp.write(credentials.to_json(strip=["token", "expiry"]))
    os.replace(temp.name, OUTPUT)
    print(f"Saved Google OAuth credentials to {OUTPUT}. Restart the gateway.")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("client_file", help="Path to the Google OAuth client JSON")
    login(parser.parse_args().client_file)
