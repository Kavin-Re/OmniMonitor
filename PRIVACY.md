# OmniMonitor Privacy Policy

**OmniMonitor** is an offline-first, open-source (`GPL-3.0-only`) Android device telemetry application.

- **Zero Telemetry / Zero Analytics:** OmniMonitor does not contain ad SDKs, crash-reporting SDKs, or remote analytics. No data ever leaves your device unless you explicitly export a file (CSV, JSON, or TXT) or run the on-demand Internet Health Check (`connectivitycheck.gstatic.com/generate_204`).
- **Local-Only Storage:** All collected samples (battery, network counters, usage events, hotspot sessions, and notification metadata) are stored locally in `omnimonitor.db` with `android:allowBackup="false"`.
- **Tiered Notification Privacy:** By default, only package name, timestamp, and notification category are stored. Notification titles are opt-in, and notification bodies are never persisted.
- **Explicit Access:** Restricted capabilities (Usage Access, Notification Listener, All Files Access, VPN, Shizuku) are opt-in and clearly reported in **Settings & API Diagnostics**.
