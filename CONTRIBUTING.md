# Contributing

Thank you for helping. This plugin decides whether builds may start while a controller is about to
restart, so a wrong change either stalls a drain or lets a held queue start. Please read the README
first, in particular "How it works" and "Security notes".

## Building and testing

You need JDK 21 or newer and Maven 3.9 or newer.

```
mvn verify              # tests, SpotBugs, Spotless check
mvn spotless:apply      # format the code before committing
mvn hpi:run             # local controller with the plugin
```

`mvn verify` must pass before you open a pull request; CI runs the same build on Linux and Windows.
A local build is versioned `999999-SNAPSHOT (private-<commit>-<your login name>)`; do not hand such
an `.hpi` to others. Releases are built by CI only.
Every pull request is also checked by the Jenkins security scan (CodeQL) and by the GitHub
dependency review, which fails on a newly added dependency or action with a known vulnerability.

Tests use `JenkinsRule` (`@WithJenkins`); behaviour across a restart uses `JenkinsSessionExtension`.
A change to what is blocked or let through needs **both** a test that the intended build runs and a
test that everything else still waits — a blocking rule that is never exercised negatively is not
tested.

## Pull requests

- Work on a topic branch, not on `main`.
- Write the title as the changelog entry; one logical change per pull request.
- Fill in every section of the pull request template.
- Keep commits focused. Use [Conventional Commits](https://www.conventionalcommits.org/) subjects
  (`fix: …`, `feat: …`, `docs: …`); the body explains why.

## AI-assisted contributions

**Every contribution made with the help of an AI tool must be marked as such.** This applies to code,
tests, documentation, commit messages, pull request descriptions, issues and review comments,
whether the tool wrote the content or substantially changed it. Spell checking and plain code
completion of a single line do not need to be marked.

Mark it in two places:

1. **Pull request:** the section "AI assistance" of the template names the tools and models used
   and what they produced. Write "None" if no AI tool was used.
2. **Commits:** every affected commit ends with one trailer per tool:

   ```
   Assisted-by: <tool>
   ```

   for example `Assisted-by: Claude Code`. Name the tool, not the model; the model belongs in the
   pull request description. Do not use `Co-authored-by:` for an AI tool; it is not an author, and
   that trailer is reserved for people.

Issues and review comments written with an AI tool say so in their text.

Whoever submits a contribution is responsible for it, regardless of the tools used:

- You have reviewed every line, understand it, and can explain it in the review.
- You have run the tests yourself; a claim that something was tested must be true.
- The contribution contains nothing you are not allowed to publish under the MIT license — no code
  copied from incompatible sources, no secrets, no personal or customer data in prompts, tests or
  logs.

A pull request with undisclosed AI assistance, or one whose submitter cannot explain it, may be
closed without further review. Automated agents working in this repository follow
[AGENTS.md](AGENTS.md).

## Reporting bugs and security issues

Use the issue templates for bugs and feature requests. Report security problems privately as
described in [SECURITY.md](SECURITY.md), never in a public issue.

## License

By contributing you agree that your contribution is licensed under the [MIT License](LICENSE).

## Releases

A maintainer releases when it suits, never automatically on a merge: **Actions → Release → Run
workflow** on `main`. The workflow builds and tests the current `main`, names the version after it
(`<commit count>.v<commit hash>`, e.g. `5.vd873cc072266`), and creates a tag and a GitHub release of
that name with the `.hpi`, its SHA-256 and a build provenance attestation. Releases cannot be changed
once published. A tag alone proves nothing; check a downloaded `.hpi` with

```
gh attestation verify graceful-drain-<version>.hpi --repo iqdoq/graceful-drain-plugin \
  --signer-workflow iqdoq/graceful-drain-plugin/.github/workflows/release.yml --source-ref refs/heads/main
```

Without a GitHub login, add `--bundle graceful-drain-<version>.hpi.sigstore.json` (a file of the release).

The release notes are generated from the pull request titles, grouped by label
(`.github/release.yml`); label a pull request `skip-changelog` to leave it out.
