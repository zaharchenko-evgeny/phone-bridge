# Releasing

A tag that starts with `v` (for example `v0.10.0`) starts the [Release workflow](../.github/workflows/release.yml). It runs the gateway checks and tests, bundles the gateway into the APK assets, builds a signed release APK and publishes a GitHub release with the APK and its SHA-256. A tag with a hyphen (for example `v0.10.0-rc1`) makes a pre-release.

The version name comes from the tag without the `v`. The version code is `1000 + run number`, so it always increases.

## One-time setup: signing key

Create the release key once, on your own computer, outside the repository. Keep a backup of the file and the passwords. If you lose the key, Android cannot update installed copies of the app.

```sh
keytool -genkeypair -v -keystore ~/phone-bridge-release.jks -alias phone-bridge \
  -keyalg RSA -keysize 4096 -validity 10000
```

Add four repository secrets in **Settings → Secrets and variables → Actions**:

| Secret | Value |
|---|---|
| `SIGNING_KEYSTORE_BASE64` | Output of `base64 -i ~/phone-bridge-release.jks` |
| `SIGNING_STORE_PASSWORD` | Keystore password |
| `SIGNING_KEY_ALIAS` | `phone-bridge` (or the alias you chose) |
| `SIGNING_KEY_PASSWORD` | Key password |

Or with the GitHub CLI:

```sh
base64 -i ~/phone-bridge-release.jks | gh secret set SIGNING_KEYSTORE_BASE64
gh secret set SIGNING_STORE_PASSWORD
gh secret set SIGNING_KEY_ALIAS
gh secret set SIGNING_KEY_PASSWORD
```

Never commit a keystore. `.gitignore` excludes `*.jks` and `*.keystore`.

## Make a release

```sh
git tag v0.10.0
git push origin v0.10.0
```

## Local release build

Without the signing variables, `gradle -p android assembleRelease` produces an unsigned APK. To sign locally, set `SIGNING_KEYSTORE_PATH`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS` and `SIGNING_KEY_PASSWORD` in the shell first.

Note: the first signed install replaces debug builds only after you uninstall them, because the signing key differs.

## Laya model files

The app installs Laya from the release `laya-android-v1` of this repository: `policy.onnx` and `tokenizer.bin`, made by [export_bridge.py](../model-lab/laya/export_bridge.py). Their sizes and SHA-256 are pinned in [Laya.kt](../android/src/main/java/bridge/phone/Laya.kt), so a different export needs new values there. Publish the files once. Either run the **Laya model** workflow in the Actions tab (it exports on Linux, checks the hashes and creates the release), or publish an existing export:

```sh
cd .private/laya/bridge
shasum -a 256 policy.onnx tokenizer.bin   # must match Laya.kt
gh release create laya-android-v1 policy.onnx tokenizer.bin --latest=false --prerelease \
  --title "Laya Android for Phone Bridge" \
  --notes "ONNX export of ByunByun/laya-android (Apache-2.0), built on Laya by Convai Innovations and mmBERT-base (MIT)."
```
