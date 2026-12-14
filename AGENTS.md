# AGENTS.md

Jenkins plugin; the README is the specification. CONTRIBUTING.md applies to agents too.

- Gate: `mvn verify` (JDK 21+). Run `mvn spotless:apply` before committing; never skip checks.
  For `contrib/`: `shellcheck contrib/graceful-drain-restart contrib/test/run` and `contrib/test/run`
  (Linux; on other systems in a container).
- Fail closed: a bad request or state directory keeps the current state, and at startup stops
  Jenkins (`fatal = true`).
- Each dispatcher change needs a test that the build runs and one that everything else waits.
- Public interface, change only compatibly: request format, phases, acknowledgement files,
  quiet-down reason, and the system property and logger names. Keep the Java package for that
  reason; on Jenkins hosting only the groupId becomes `io.jenkins.plugins`.
- Pin GitHub Actions to a full commit SHA.
- End AI-assisted commits with `Assisted-by: <tool>` (no model, no `Co-authored-by`).
- Commit, push or release only when asked. No secrets, personal data or internal host names.
