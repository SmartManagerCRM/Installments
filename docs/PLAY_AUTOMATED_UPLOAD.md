# Automated Google Play upload (internal testing track)

Every commit whose message contains `[release]` (and every `v*` tag) already publishes the in-app update. When the three secrets below
exist, the same CI run also **signs the Play bundle with your upload key and uploads it to the Play INTERNAL testing track**.
It never touches closed / open testing or production: promoting a release stays a manual decision in Play Console.

## One-time setup (GitHub -> repository -> Settings -> Secrets and variables -> Actions -> New repository secret)
| Secret name | Value |
|---|---|
| `PLAY_SERVICE_ACCOUNT_JSON` | The whole content of the Google Cloud service-account JSON (the one added to Play Console with app permissions). |
| `PLAY_UPLOAD_KEY_FILE` | The whole text of your `smartmanager-play-upload-key.smiupl` backup (License Manager, tab 5). Open it with a text editor and paste it. |
| `PLAY_UPLOAD_KEY_PASSPHRASE` | The passphrase you chose when you created the upload key. |

Nothing is stored in the repository. During the run the files are written to a temporary folder with owner-only permissions and deleted at the end.
If a secret is missing the step is skipped and says why in `PLAY_UPLOAD_STATUS.txt` (branch `ci-artifacts`); the app release is never blocked.

## What the step does
1. Signs `SmartManagerInstallments-play-subscription-UNSIGNED.aab` with the upload key and checks the signature (`jarsigner`).
2. Opens a Play "edit", uploads the bundle, sets it as the release on the `internal` track, commits.
3. Writes the result (uploaded / already uploaded / why it failed) to `PLAY_UPLOAD_STATUS.txt`.

Play only accepts a bundle signed by the upload key registered for the app. If the status says the signature was refused, the key in the secret is not
the one Play has on record (the License Manager can also sign with the app key: see tab 5 "Sign with").

## Tools
* `tools/play-api-check.py` - read-only connection test (`--key service-account.json`).
* `tools/play-upload.py` - the uploader (`--dry-run` validates a bundle with Play and discards the edit).
* `tools/test_play_upload.py` - offline self-test, run in CI.

## Verifying the setup
Push a commit with `[release]` in its message, then read `PLAY_UPLOAD_STATUS.txt` on the `ci-artifacts` branch.

## Note
A push to the same branch cancels a running build (concurrency group): wait for a release build to finish before pushing again.
