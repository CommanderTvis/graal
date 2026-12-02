# AGENTS.md

## Fork Goal
- The goal of the `master` branch in this fork (`CommanderTvis/graal`) is to port AWT/Swing support from Liberica Native Image Kit (NIK) to GraalVM with Crema (run-time class loading, `-H:+RuntimeClassLoading`). NIK is open source, so porting from it is allowed.
- Work directly on `master` and actively rebase it onto upstream `master` (`oracle/graal`).
- Keep exactly two commits on top of upstream `master`, so that rebasing stays easy. The first is one atomic commit with the NIK integration. The second holds the IntelliJ IDEA work and the ports of JetBrains Runtime features, including the fork `README.md`. Squash new changes into the commit they belong to.

## Orientation
- GraalVM is split into `compiler/`, `espresso/`, `espresso-compiler-stub/`, `espresso-shared/`, `regex/`, `sdk/`, `substratevm/`, `sulong/`, `tools/`, `truffle/`, `visualizer/`, `vm/`, `wasm/`, and `web-image/`; each suite is managed with `mx`.
- Read the local `AGENTS.md` or `README.md` for the suite you change.

## Build & Quality
- Run `mx` from the relevant suite directory. Default to the `vm` suite when no better target is obvious, for example `mx -p vm build`.
- Common commands: `mx build`, `mx clean`, `mx unittest`, `mx help`, and `mx help <command>`.
- Unless explicitly asked otherwise, run `mx build` with `--build-logs=silent`.
- Never run multiple `mx build` or `mx checkstyle` commands concurrently in the same workspace. They can race on shared `mx build` outputs and produce misleading failures or corrupt intermediate artifacts.

## Docs
- Documentation sources live under `docs/`. Update the matching page for user-facing changes.
- When working on documentation or editing Markdown files, consult `docs/AGENTS.md` for GraalVM documentation terminology, style, and Markdown conventions.
- Apply `docs/AGENTS.md` to new or modified content only; do not refactor existing documentation in bulk just to match it.

## Before Submitting
- [ ] Ensure formatting and checkstyle pass (`mx checkstyle`).
- [ ] Confirm tests or builds relevant to your suite succeed (`mx build`, targeted tests, etc.).
- [ ] Verify documentation updates are included when behavior changes.
- [ ] Flag and ask for extra permission for changes related to security (e.g., touching cryptographic code).
