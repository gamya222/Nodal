# Nodal repository instructions

- Inspect relevant code and documentation before changing it.
- Follow the approved development phase. Do not implement a later phase without explicit approval.
- Preserve confirmed technical decisions; record material changes and trade-offs in `docs/DECISIONS.md`.
- Prefer the simplest maintainable implementation. Avoid speculative abstractions and unnecessary dependencies.
- Do not invent APIs, dependency versions, build results, or test results.
- Use structured concurrency and lifecycle-aware scopes. Keep blocking work off the main thread; handle errors and cancellation deliberately.
- Do not log secrets, message bodies, credentials, or unnecessary personal information. Never hardcode credentials.
- Do not introduce a backend, telemetry, Google Play Services communication dependency, or external service without approval.
- Do not perform destructive Git commands, modify global machine configuration, commit, or push unless explicitly authorized.
- Do not overwrite unrelated user files.
- Run relevant builds and tests after significant changes and report exact outcomes.
- Update documentation and `PROGRESS.md` after each approved phase, then stop for approval before the next phase.

## Android compatibility and validation efficiency

- Design for the broadest practical range of compatible Android devices. Treat connected phones as representative test devices and preserve working functionality.
- Prefer standard Android APIs, capability detection, robust state handling, and graceful fallback. Avoid device-specific hacks, hardcoded identities or addresses, and timing workarounds designed to pass on particular phones.
- Distinguish app defects from Android, hardware, permission, and manufacturer limitations. Fix demonstrated generalizable defects and document unresolved limitations without endless retries.
- Reuse successful validation. Run targeted tests for changes and plausible regressions. Expand testing when shared components, dependencies, or architecture justify it.
- Use physical devices for focused checks. Avoid repeated clean builds, full suites, installations, radio cycling, and prolonged trials without new evidence. Prioritize useful implementation progress and credit efficiency.
- Report verified outcomes and limitations honestly. Never fake transport success or describe simulated communication as physical verification.

