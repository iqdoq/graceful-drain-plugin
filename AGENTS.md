# Instructions for AI coding agents

This file is for AI agents (Claude Code, Codex, Copilot and others) working in this repository.
Human contributors start with [CONTRIBUTING.md](CONTRIBUTING.md); its rules apply to agents too.

## What this is

A Jenkins plugin that drains a controller before an automated restart without quiet-down, so that
running Pipelines finish, and keeps the queue blocked across the restart until a host-side helper
releases it. The helper talks to the plugin only through a request file and acknowledgement files;
the README describes that protocol and is its specification.

- `GracefulDrain` — reads the request file every two seconds, switches blocking on and off, enters
  and cancels its own quiet-down, writes acknowledgements to the state directory.
- `DrainDispatcher` — the `QueueTaskDispatcher` that decides which queue items may start.
- Tests in `src/test/java`: `GracefulDrainTest` (`@WithJenkins`), `HoldAcrossRestartTest` and
  `StartupFailureTest` (`JenkinsSessionExtension`).

## Commands

```
mvn verify            # the gate: tests, SpotBugs (Max/Low), Spotless check
mvn spotless:apply    # always before committing Java changes
mvn -Dtest=GracefulDrainTest test
```

JDK 21 or newer. Do not skip tests, SpotBugs or Spotless to get a green build.

## Rules that must hold

- **Fail closed.** An unreadable, oversized, irregular or malformed request keeps the current state.
  At startup it must stop Jenkins from starting (`@Initializer(fatal = true)`), because a held queue
  must never start by accident. Do not turn these errors into warnings.
- **Inactive unless configured.** Without the `requestFile` system property the plugin does nothing.
- **Acknowledgements belong to the running controller.** They are deleted at every start and every
  release and written only after the queue has been loaded. Never acknowledge a phase that has not
  taken effect.
- **A manual quiet-down takes precedence.** The plugin neither blocks nor cancels a quiet-down it did
  not set.
- **What may run during a drain** is exactly: sub-tasks of a running build, sub-tasks without an
  owner run (matrix configurations), and builds whose direct upstream build is still running.
  Widening this needs a negative test showing what still waits.
- **The protocol is a public interface.** The system property and logger names (derived from the
  Java package `com.iqdoq.jenkins.plugins.gracefuldrain`, which therefore never moves; if the Jenkins
  project ever hosts the plugin, only the Maven groupId changes to `io.jenkins.plugins`), the request
  format, phase names, acknowledgement file names and the quiet-down reason prefix are used by
  deployments and helpers outside this repository; change them only in a compatible way and update
  the README in the same change.
- No network access, no new runtime dependencies without a reason in the pull request.

## Tests

Every behaviour change comes with a test. For the dispatcher, test both sides: the build that must
run, and the build that must still wait. Prove a new test can fail (break the code briefly and watch
it fail) before relying on it. Tests that touch POSIX permissions or symbolic links must assume a
POSIX file system, because CI also runs on Windows.

## Disclosing AI assistance

Every commit you create or substantially change ends with an `Assisted-by:` trailer naming the tool,
not the model, for example `Assisted-by: Claude Code`. Never add a `Co-authored-by:`
trailer for an AI tool. Pull request descriptions you write fill in the section "AI assistance".
See CONTRIBUTING.md, "AI-assisted contributions".

## Do not

- commit, push, open pull requests or publish releases unless the person you work for asked for it;
- put secrets, personal data or data from a real Jenkins installation into code, tests, logs or
  commit messages;
- edit `.github/workflows/*` without pinning every action to a full commit SHA with the version as a
  comment.
