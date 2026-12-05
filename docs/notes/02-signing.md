# Versions and signing (so updates install as upgrades)

- versionCode = GitHub run number, versionName = `1.0.<run>`; the screen shows `v1.0.<run>` at the start of the AI MODEL line.
- Every CI build is signed with one permanent key from the **XARVIS_KEYSTORE** repo secret (base64 PKCS12, alias `xarvis`, password `xarvis-signing-key`). CI fails if a build signed with the secret doesn't match `.github/signing-cert-sha256.txt`. Without the secret, CI warns and falls back to a throwaway debug key, and that APK can't upgrade a permanently signed install.
- Before the permanent key, every CI build had a different random debug key, so updates often failed to install ("App not installed") while Rex thought they had: that's why fixes seemed not to work. Switching keys needs one uninstall; memories come back by re-pairing with the other phone (memory sync).
- Never commit the keystore. Don't use session credentials to set repo secrets; Rex adds the secret himself.
