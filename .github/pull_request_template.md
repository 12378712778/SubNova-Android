## Summary

<!-- Briefly describe what this PR changes and why. -->

## Related Issue

<!-- Closes #123 (if applicable) -->

## Checklist

- [ ] **Zero-INTERNET & Privacy Guard**: Confirmed `AndroidManifest.xml` does NOT add `INTERNET`, `ACCESS_NETWORK_STATE`, broad storage permissions, or `allowBackup="true"`.
- [ ] **Models, Binaries & Secrets Boundary**: Confirmed no `.gguf`, `.onnx`, `.aar`, `.so`, `.jks`, `keystore.properties`, or personal secrets are committed, and MIT vs `CC-BY-NC-SA-4.0` license boundaries are respected.
- [ ] **Unit Tests & Compilation**: Ran `gradle :app:compileDebugKotlin :app:testDebugUnitTest --no-daemon` locally and verified all tests pass.

## Real-Device SoC Testing Notes

<!-- Optional but recommended for JNI / Media3 / GPU shader changes: e.g., Snapdragon 8 Elite (SM8850), Android 15, Full / Lite-Compat -->
