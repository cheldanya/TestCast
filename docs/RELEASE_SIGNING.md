# Release signing (0.9.0 and later)

The release variant uses the main application ID `io.github.cheldanya.testcast`.
The Debug variant intentionally remains `io.github.cheldanya.testcast.preview`.

## One-time repository configuration

Create these four **repository Actions secrets** in GitHub:
`Settings → Secrets and variables → Actions → New repository secret`.

| Secret name | Value |
|---|---|
| `RELEASE_KEYSTORE_BASE64` | One-line Base64 contents of the private PKCS#12 keystore |
| `RELEASE_STORE_PASSWORD` | PKCS#12 store password |
| `RELEASE_KEY_ALIAS` | `testcast-release` |
| `RELEASE_KEY_PASSWORD` | Private-key password (same as store password for the generated key) |

The workflow decodes the keystore into the ephemeral GitHub Actions runner, assembles
`assembleRelease`, and uploads the signed main-package APK. It does not write signing
material to the repository or print secret values.

## Backup and continuity

- Keep the original `.p12` file and its passwords in at least two secure offline backups.
- Do not commit the keystore, Base64 export, passwords, or signing properties.
- Never regenerate the key for an update. Android will reject an update signed by a different key.
- If the key is lost, the existing signed package cannot be updated in place; users would have to uninstall it and lose app-private data.
- The certificate is self-signed and intended for direct APK distribution, not Google Play App Signing.

## Local build

Set the same four environment variables, with `RELEASE_STORE_FILE` pointing to the local
PKCS#12 file, then run:

```bash
gradle test lintDebug assembleRelease
```
