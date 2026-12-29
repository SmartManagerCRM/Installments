#!/usr/bin/env python3
"""
Uploads a SIGNED Android App Bundle to the Google Play INTERNAL TESTING track (never production) with the Google Play Developer API.

  python tools/play-upload.py --aab signed.aab --package com.smartmanager.installments.app [--dry-run]

* Credentials: the service-account JSON is read from the file named in the PLAY_SERVICE_ACCOUNT_FILE environment variable
  (CI writes it from an encrypted secret into a temporary file and deletes it afterwards). It is never printed, never stored in the repo.
* --dry-run uploads into a temporary Play "edit" and then DELETES it: Play validates the bundle (signature, versionCode, package) but nothing is
  committed or published.
* Only the `internal` track is allowed. Promoting to closed / open testing / production stays a manual decision in Play Console.
* Re-running for a versionCode that Play already has is not an error (reported as "already uploaded").
Exit codes: 0 uploaded / already uploaded / dry-run OK, 1 failed (reason printed), 2 usage / credentials problem.
"""
import argparse, json, os, sys

SCOPE = "https://www.googleapis.com/auth/androidpublisher"
API = "https://androidpublisher.googleapis.com/androidpublisher/v3/applications"
UPLOAD = "https://androidpublisher.googleapis.com/upload/androidpublisher/v3/applications"
ALLOWED_TRACKS = {"internal"}


def make_session(path):
    from google.oauth2 import service_account
    from google.auth.transport.requests import AuthorizedSession
    creds = service_account.Credentials.from_service_account_file(path, scopes=[SCOPE])
    return AuthorizedSession(creds)


def err(r):
    try:
        e = r.json().get("error", {})
        return f"{r.status_code} {e.get('status', '')}: {e.get('message', r.text[:200])}"
    except Exception:
        return f"{r.status_code}: {r.text[:200]}"


def upload(session, package, aab_bytes, track="internal", dry_run=False, name=None, log=print):
    """Returns (ok, message). `session` is any requests-like object (tests pass a fake)."""
    if track not in ALLOWED_TRACKS:
        return False, f"track '{track}' is not allowed: only {sorted(ALLOWED_TRACKS)} (promote to production manually in Play Console)"
    r = session.post(f"{API}/{package}/edits", json={})
    if r.status_code != 200:
        return False, "cannot open a Play edit - " + err(r)
    edit = r.json()["id"]
    committed = False
    try:
        r = session.post(f"{UPLOAD}/{package}/edits/{edit}/bundles?uploadType=media", data=aab_bytes, headers={"Content-Type": "application/octet-stream"})
        if r.status_code != 200:
            msg = err(r)
            if "already" in msg.lower() and ("version" in msg.lower() or "uploaded" in msg.lower()):
                return True, "already uploaded (Play already has this versionCode): " + msg
            return False, "bundle upload refused - " + msg
        code = int(r.json()["versionCode"])
        log(f"Play accepted the bundle: versionCode {code}")
        if dry_run:
            return True, f"dry run OK: versionCode {code} validated by Play (the temporary edit is discarded, nothing published)"
        body = {"track": track, "releases": [{"name": name or str(code), "versionCodes": [str(code)], "status": "completed"}]}
        r = session.put(f"{API}/{package}/edits/{edit}/tracks/{track}", json=body)
        if r.status_code != 200:
            return False, "cannot set the internal track release - " + err(r)
        r = session.post(f"{API}/{package}/edits/{edit}:commit", json={})
        if r.status_code != 200:
            return False, "commit refused - " + err(r)
        committed = True
        return True, f"uploaded to the {track} testing track: versionCode {code}"
    finally:
        if not committed:
            try: session.delete(f"{API}/{package}/edits/{edit}")
            except Exception: pass


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--aab", required=True)
    ap.add_argument("--package", required=True)
    ap.add_argument("--track", default="internal")
    ap.add_argument("--name", default=None, help="release name shown in Play Console")
    ap.add_argument("--dry-run", action="store_true")
    a = ap.parse_args()
    key = os.environ.get("PLAY_SERVICE_ACCOUNT_FILE")
    if not key or not os.path.isfile(key):
        print("PLAY_SERVICE_ACCOUNT_FILE is not set / not a file"); sys.exit(2)
    try:
        session = make_session(key)
        data = open(a.aab, "rb").read()
    except Exception as e:  # never print key material, only the error class
        print(f"credentials or bundle unreadable: {type(e).__name__}"); sys.exit(2)
    ok, msg = upload(session, a.package, data, a.track, a.dry_run, a.name)
    print(("OK: " if ok else "FAILED: ") + msg)
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
