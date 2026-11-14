# Agent instructions

This repository is developed spec-driven.
The specifications are the source of truth, and the code follows them.

## Read first

- `.spec/constitution.md`: non-negotiable rules (`C-*`).
- `.spec/architecture/routing-matrix.md`: endpoint truth table (`EP-*`).
- `.spec/components/`: SPI, proxy configuration, dev environment.
- `.spec/testing/test-matrix.md`: tests (`T-*`) and which endpoints they cover.
- `IMPLEMENTATION_PLAN.md`: phases, tasks, decision log (`D-*`), deviations (`DV-*`), assumptions (`A-*`).

## Ignore

- `attic/` is history only: do not read, search, update or rely on anything in it, and exclude it from greps and reviews, unless the user explicitly asks for a file in it.

## Rules of engagement

- Work on one plan task at a time, in plan order. Don't start a task whose phase prerequisites are open.
- If code and spec disagree, stop and report it. Do not silently change behaviour, and do not edit `.spec/` or tick plan boxes unless the task says so.
- Commit after each accepted implementation run (a plan task or batch) once the full verify is green. Agents prepare the change and report; the coordinator commits.
- No secrets, keys or certificates in the repository; the dev environment generates them into the git-ignored `dev/.generated/`.
- Never use bash `/dev/tcp` sockets (for example `exec 3<>/dev/tcp/host/port`), not in scripts and not in ad hoc probes: endpoint security flags them as a reverse shell and quarantines the machine.
  Use `curl`, or the Java programs in `dev/probe/` inside containers without `curl`.

## Build and verify

- JDK 25: `export JAVA_HOME=$HOME/.jdks/corretto-25.0.4.1`.
- Don't keep working files in `/tmp`.

## Style

- Markdown: one sentence per line.
- Comment only code that needs it.
