import importlib.util, os, unittest
spec = importlib.util.spec_from_file_location("play_upload", os.path.join(os.path.dirname(__file__), "play-upload.py"))
pu = importlib.util.module_from_spec(spec); spec.loader.exec_module(pu)


class R:
    def __init__(self, status=200, body=None): self.status_code = status; self._b = body or {}; self.text = str(body)
    def json(self): return self._b


class Fake:
    def __init__(self, upload=None, track=None, commit=None, edit=None):
        self.calls = []; self.upload = upload or R(200, {"versionCode": 226}); self.track = track or R(); self.commit = commit or R(); self.edit = edit or R(200, {"id": "E1"})
    def post(self, url, **kw):
        self.calls.append(("POST", url))
        if url.endswith("/edits"): return self.edit
        if "/bundles" in url: return self.upload
        if url.endswith(":commit"): return self.commit
    def put(self, url, **kw): self.calls.append(("PUT", url, kw["json"])); return self.track
    def delete(self, url): self.calls.append(("DELETE", url)); return R(204)


class T(unittest.TestCase):
    def test_full_upload_commits_to_internal_only(self):
        s = Fake(); ok, msg = pu.upload(s, "p.app", b"x", log=lambda *_: None)
        self.assertTrue(ok, msg); self.assertIn("internal", msg)
        put = [c for c in s.calls if c[0] == "PUT"][0]
        self.assertTrue(put[1].endswith("/tracks/internal")); self.assertEqual(put[2]["releases"][0]["versionCodes"], ["226"])
        self.assertFalse(any(c[0] == "DELETE" for c in s.calls))           # committed edits are not deleted

    def test_dry_run_never_commits_and_discards_the_edit(self):
        s = Fake(); ok, msg = pu.upload(s, "p.app", b"x", dry_run=True, log=lambda *_: None)
        self.assertTrue(ok); self.assertIn("dry run", msg)
        self.assertFalse(any(c[0] == "PUT" or (len(c) > 1 and str(c[1]).endswith(":commit")) for c in s.calls))
        self.assertTrue(any(c[0] == "DELETE" for c in s.calls))

    def test_production_and_other_tracks_are_refused_before_any_call(self):
        for t in ("production", "beta", "alpha"):
            s = Fake(); ok, msg = pu.upload(s, "p.app", b"x", track=t); self.assertFalse(ok); self.assertEqual(s.calls, [])

    def test_unsigned_or_rejected_bundle_fails_and_discards_the_edit(self):
        s = Fake(upload=R(403, {"error": {"code": 403, "status": "PERMISSION_DENIED", "message": "All uploaded bundles must be signed."}}))
        ok, msg = pu.upload(s, "p.app", b"x"); self.assertFalse(ok); self.assertIn("must be signed", msg)
        self.assertTrue(any(c[0] == "DELETE" for c in s.calls))

    def test_same_versioncode_twice_is_not_an_error(self):
        s = Fake(upload=R(403, {"error": {"code": 403, "status": "PERMISSION_DENIED", "message": "APK specifies a version code that has already been used."}}))
        ok, msg = pu.upload(s, "p.app", b"x"); self.assertTrue(ok); self.assertIn("already", msg)

    def test_no_access_and_commit_failure_are_reported(self):
        ok, msg = pu.upload(Fake(edit=R(403, {"error": {"status": "PERMISSION_DENIED", "message": "The caller does not have permission"}})), "p.app", b"x"); self.assertFalse(ok); self.assertIn("permission", msg)
        s = Fake(commit=R(400, {"error": {"status": "INVALID_ARGUMENT", "message": "Changes cannot be sent for review"}}))
        ok, msg = pu.upload(s, "p.app", b"x", log=lambda *_: None); self.assertFalse(ok); self.assertIn("commit refused", msg)
        self.assertTrue(any(c[0] == "DELETE" for c in s.calls))


if __name__ == "__main__":
    unittest.main()
