# Changelog

## Unreleased

## 1.1.0

- Skip reading files unchanged since their last upload; run a full Proton reconciliation weekly.
- Move cloud copies of locally deleted or renamed files to Proton Drive trash.

## 1.0.5

- Simplify backup cancellation, temporary staging, network handling, and runtime setup.

## 1.0.4

- Fix Proton connections on IPv6-capable devices by binding the local proxy to IPv4.
- Restore remaining-file progress during backups.

## 1.0.3

- Simplify backup batching, runtime setup, credential handling, and network proxy implementation.

## 1.0.2

- Count staged folders when validating Proton transfer summaries.

## 1.0.1

- Reject failed or incomplete Proton upload summaries instead of reporting false success.
- Update Gradle wrapper to security-fixed 8.14.4.
- Clarify that bundled Proton CLI is trusted code and loopback proxy is not a native-code sandbox.

## 1.0.0

- Back up selected Supernote Nomad folders to Proton Drive over Wi-Fi.
- Skip unchanged content and replace changed cloud copies without deleting files.
- Resume large backups in bounded batches under a foreground wake lock.
- Protect Proton credentials with Android Keystore and restrict CLI traffic to Proton HTTPS hosts.
- Disconnect and reconnect Proton Drive without clearing app data.
- Show actionable recovery steps for expired sessions, network failures, and lost folder access.

## 0.2.0-beta

- Added signed GitHub releases, CI, security hardening, branding, and backup progress.

## 0.1.1

- First Nomad test release.
