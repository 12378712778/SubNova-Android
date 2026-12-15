# Security Policy

## Supported Versions

| Version | Supported |
| :--- | :--- |
| `10.0.x` (Full & Lite) | :white_check_mark: Supported |
| `< 10.0.0` | :x: Unsupported |

## OS-Level Pure-Offline Threat Model

SubNova is engineered around a strict **zero-network, local-only** security boundary enforced at both the Android OS manifest level and CI:

- **Zero Network Permissions**: `app/src/main/AndroidManifest.xml` declares neither `android.permission.INTERNET` nor `ACCESS_NETWORK_STATE`. Audio streams, video frames, transcripts, and translated text cannot leave the device over the network.
- **Zero Broad Storage Permissions**: No `READ_EXTERNAL_STORAGE`, `WRITE_EXTERNAL_STORAGE`, `MANAGE_EXTERNAL_STORAGE`, `READ_MEDIA_VIDEO`, or `READ_MEDIA_AUDIO`. Local video picking and gallery exports strictly use Android **Scoped Storage / SAF / MediaStore**.
- **Cloud Backup Disabled**: `android:allowBackup="false"` is explicitly enforced, and unpacked AI model weights reside under `noBackupFilesDir/models/`.
- **Service Isolation**: Both `SubtitleForegroundService` and `OfflineVideoSubtitleService` are declared `android:exported="false"`. All `PendingIntent` instances use `FLAG_IMMUTABLE`.
- **Automated CI Enforcement**: Every push and pull request to `main` is verified by the [`Zero-INTERNET & Privacy Guard`](.github/workflows/ci.yml) GitHub Actions workflow, which fails the build if any forbidden permission or `allowBackup="true"` is introduced.

## Reporting a Vulnerability

If you discover a security or privacy vulnerability (for example, path traversal in file/asset handling, unintended Intent exposure, native JNI memory safety issues, or manifest permission regressions), **please do not open a public GitHub issue**.

Report it privately via GitHub Security Advisories:

- **Private Security Advisory**: https://github.com/12378712778/SubNova-Android/security/advisories/new

Please include:
1. Affected version / commit hash and build flags (`Full` vs `Lite`, `-PsubnovaArmArch`).
2. Device model / SoC and Android version.
3. Minimal reproduction steps, proof-of-concept, or crash/logcat trace.

We will acknowledge valid reports promptly and coordinate a fix before public disclosure.
