# FM1-RM v0.2.0

Android offline wrapper around fm1-emu v0.6.0 by Joakim Eriksson (MIT).
GitHub Actions builds upstream WebAssembly and bundles the web UI in the APK.
No runtime Internet permission. Open a locally obtained .fwsc file; firmware and flash saves are handled by the upstream application on the local origin. No firmware packages are distributed in this APK. Existing saves on the v0.1.0 remote origin do not migrate automatically. Backup export via blob URL remains unsupported by the Android wrapper. External links open in the browser.
Build only through GitHub Actions. Device audio and offline boot require validation.
