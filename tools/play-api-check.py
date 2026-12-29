#!/usr/bin/env python3
"""
Google Play Developer API access check (READ-ONLY, nothing is uploaded, changed or published).

Run it on the computer that holds the service-account JSON. The key never leaves that computer and is never printed:
only the service account's e-mail and project id are shown.

  pip install google-auth requests
  python tools/play-api-check.py --key "D:\\Work\\...\\your-key.json"
  python tools/play-api-check.py --key KEY.json --package com.smartmanager.installments.app

What it does for each package name:
  1. signs in with the service account (authentication),
  2. opens a temporary Play "edit" (this is what proves the API is enabled and the account may touch the app),
  3. reads the release tracks and uploaded bundles (highest versionCode already on Play),
  4. DELETES the temporary edit (it is never committed, so nothing is published or modified).
The failure is classified as: authentication / API not enabled / package name / Play Console permissions.
"""
import argparse, json, sys

SCOPE = "https://www.googleapis.com/auth/androidpublisher"
BASE = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications"
DEFAULT_PACKAGES = ["com.smartmanager.installments.app", "com.smartmanager.installments"]


def classify(status, body):
    text = json.dumps(body) if not isinstance(body, str) else body
    low = text.lower()
    if status == 401:
        return "AUTHENTICATION: the token was rejected (wrong key, key deleted/disabled, or system clock wrong)."
    if "accessnotconfigured" in low or "service_disabled" in low or "has not been used in project" in low or "api has not been enabled" in low:
        return "API ACTIVATION: enable 'Google Play Android Developer API' in the Google Cloud project of this service account."
    if status == 404 or "applicationnotfound" in low or "no application was found" in low:
        return ("PACKAGE NAME or PLAY CONSOLE PERMISSIONS: Play reports no such app for this account. Either the package name is not the one "
                "registered in Play Console, or the service account has no access to this app (Users and permissions -> invite the service "
                "account e-mail -> App permissions -> add this app), or the permission has not propagated yet (can take up to ~24 h, usually minutes).")
    if status == 403:
        return ("PLAY CONSOLE PERMISSIONS: the account is authenticated and the API is on, but it has no permission for this app. In Play Console: "
                "Users and permissions -> the service account -> App permissions -> add the app with release/view permissions.")
    if status == 400:
        return "BAD REQUEST (package name format?): " + text[:300]
    return f"UNEXPECTED ({status}): {text[:300]}"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--key", required=True, help="path to the service-account JSON (kept outside the project)")
    ap.add_argument("--package", action="append", help="package name to test (repeatable). Default: both SmartManager Installments ids")
    a = ap.parse_args()
    try:
        from google.oauth2 import service_account
        from google.auth.transport.requests import AuthorizedSession, Request
    except ImportError:
        sys.exit("Missing libraries. Run:  pip install google-auth requests")

    try:
        info = json.load(open(a.key, encoding="utf-8"))
        print(f"Service account : {info.get('client_email')}")
        print(f"Cloud project   : {info.get('project_id')}")
        creds = service_account.Credentials.from_service_account_info(info, scopes=[SCOPE])
        creds.refresh(Request())
        print("Authentication  : OK (access token obtained)")
    except Exception as e:  # never print the key: only the error class and message
        print(f"Authentication  : FAILED -> {type(e).__name__}: {str(e)[:300]}")
        print("Diagnosis       : AUTHENTICATION (invalid / disabled / deleted key, unreadable JSON, or wrong system clock).")
        sys.exit(2)
    del info  # drop the private key from memory

    session = AuthorizedSession(creds)
    ok_any = False
    for pkg in (a.package or DEFAULT_PACKAGES):
        print(f"\n== {pkg}")
        r = session.post(f"{BASE}/{pkg}/edits", json={})
        if r.status_code != 200:
            try: body = r.json()
            except Exception: body = r.text
            print("Access          : FAILED")
            print("Diagnosis       : " + classify(r.status_code, body))
            continue
        edit = r.json()["id"]
        ok_any = True
        print("Access          : OK (API enabled, app found, account has access)")
        try:
            d = session.get(f"{BASE}/{pkg}/edits/{edit}/details")
            if d.status_code == 200:
                j = d.json(); print(f"App details     : default language {j.get('defaultLanguage')}, contact {j.get('contactEmail')}")
            t = session.get(f"{BASE}/{pkg}/edits/{edit}/tracks")
            if t.status_code == 200:
                for tr in t.json().get("tracks", []):
                    rel = [(x.get("name"), x.get("status"), x.get("versionCodes")) for x in tr.get("releases", [])]
                    print(f"Track {tr.get('track'):<14}: {rel if rel else 'no release'}")
            b = session.get(f"{BASE}/{pkg}/edits/{edit}/bundles")
            if b.status_code == 200:
                codes = [x.get("versionCode") for x in b.json().get("bundles", [])]
                print(f"Uploaded bundles: {codes if codes else 'none yet'}  (next upload needs a higher versionCode than {max(codes) if codes else 0})")
        finally:
            session.delete(f"{BASE}/{pkg}/edits/{edit}")  # discard: nothing was changed or published
            print("Temporary edit  : deleted (nothing uploaded, nothing published)")
    print("\nRESULT:", "Google Play API connection SUCCESSFUL for at least one package." if ok_any else "No package could be accessed - see the diagnoses above.")
    sys.exit(0 if ok_any else 1)


if __name__ == "__main__":
    main()
