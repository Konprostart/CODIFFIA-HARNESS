# Release signing

CODIFFIA HARNESS ships every release with **one permanent signing identity**.
A new key must never be generated for a later version: Android only accepts an
update when the new APK has the same certificate as the installed one.

## The identity

| Property | Value |
| --- | --- |
| Package | `com.androidharness.app` |
| Key alias | `codiffia-harness` |
| Keystore format | PKCS12 |
| Key | RSA 4096, 10,000 days (valid to 2054-04-21) |
| Certificate DN | `CN=CODIFFIA HARNESS, OU=Release, O=Konprostart, C=BA` |
| **Certificate SHA-256** | `70:E4:AD:69:44:C1:0C:8F:B1:65:14:E5:41:94:7B:27:3A:8B:85:BB:C7:9C:28:0C:D4:17:3A:0C:73:50:96:F0` |
| Certificate SHA-1 | `D4:EB:05:4C:BD:CC:22:0A:6A:49:22:89:85:B2:DB:FA:5D:B0:3E:F8` |
| Keystore SHA-256 | `1a6857e54de383bf131fd141cfc98a5f75d99ff38b4f139316cfbd315d80282d` |

Verify a built APK against it:

```sh
apksigner verify --print-certs app-release.apk | grep "SHA-256 digest"
```

The printed digest must equal the certificate SHA-256 above, otherwise the APK
was signed with a different key and cannot upgrade existing installs.

## The three copies

1. **GitHub Actions secrets** (repository `Konprostart/CODIFFIA-HARNESS`)
   - `SIGNING_KEYSTORE_BASE64` – the `.jks`, base64 encoded
   - `SIGNING_STORE_PASSWORD`
   - `SIGNING_KEY_PASSWORD`
   - `SIGNING_KEY_ALIAS` – `codiffia-harness`
   - `SIGNING_BACKUP_BASE64` – the encrypted recovery bundle
   - Used by `.github/workflows/release-signed.yml`. Never printed by CI.
2. **Local signing store** – app-private, outside the repository:
   `/data/user/0/com.androidharness.app/files/signing/codiffia-harness/`
   (`codiffia-harness-release.jks`, `.storepass`, `.keypass`, `.backup-pass`,
   all mode `600`, directory mode `700`).
3. **Encrypted recovery bundle** – `codiffia-harness-signing-bundle.tar.gz.enc`,
   AES-256-CBC + PBKDF2 (200,000 iterations). Contains the keystore, the
   encrypted `secrets.enc`, and a `RECOVERY.txt` describing the key.

No plaintext private key or password is ever written into the repository, a CI
log, or a report.

## Restoring after losing the machine

```sh
# 1. decrypt the bundle (passphrase kept outside this repository)
openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 \
  -in codiffia-harness-signing-bundle.tar.gz.enc -out bundle.tar.gz
gunzip -c bundle.tar.gz | tar -xf -

# 2. decrypt the passwords
openssl enc -d -aes-256-cbc -pbkdf2 -iter 200000 \
  -in secrets.enc -out secrets.txt

# 3. confirm the keystore is the right one
sha256sum codiffia-harness-release.jks
# 1a6857e54de383bf131fd141cfc98a5f75d99ff38b4f139316cfbd315d80282d

# 4. sign
apksigner sign --ks codiffia-harness-release.jks \
  --ks-key-alias codiffia-harness \
  --ks-pass "pass:<storePassword>" --key-pass "pass:<keyPassword>" \
  --out app-signed.apk app-unsigned.apk

# 5. verify the certificate matches the table above
apksigner verify --print-certs app-signed.apk
```

Delete `secrets.txt` after use, the same way the original backup was made.

## Building locally with the release key

Place the keystore at `signing-keys/release.jks` (gitignored) or export:

```sh
export CODIFFIA_KEYSTORE_BASE64="$(base64 -w0 path/to/release.jks)"
export CODIFFIA_STORE_PASSWORD='…'
export CODIFFIA_KEY_PASSWORD='…'
export CODIFFIA_KEY_ALIAS=codiffia-harness
./gradlew :app:assembleRelease
```

Without those values the release build falls back to the debug key, which is
fine for local testing and **must not be published**.
