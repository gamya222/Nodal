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

