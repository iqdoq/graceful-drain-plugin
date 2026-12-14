# Graceful Drain

A Jenkins plugin that lets running builds and Pipelines finish before an automated controller
restart (for example a container image update), and keeps waiting queue items across the restart.

## Why

The usual way to drain a controller is quiet-down ("Prepare for shutdown"). Quiet-down stops new
builds, but `workflow-cps` also **pauses every running Pipeline** while Jenkins is quieting down
(`Pausing (Preparing for shutdown)`). A Pipeline that still has a `node` block, a `sleep` or a
downstream build ahead therefore never finishes, and a helper waiting for "no builds running" waits
until its timeout.

This plugin blocks new builds through a `QueueTaskDispatcher` instead, and enters quiet-down only
once nothing runs any more.

| | quiet-down | [Lenient Shutdown](https://plugins.jenkins.io/lenient-shutdown/) | Graceful Drain |
|---|---|---|---|
| Running Pipelines keep going | no | yes | yes |
| Downstream builds of running builds | no | yes | yes |
| Queue kept blocked across the restart | no | no | yes (`hold`) |
| Driven by a host helper without an API token | no | no (web UI or CLI) | yes (request file) |

## How it works

The plugin is inactive until a request file is configured:

```
-Dcom.iqdoq.jenkins.plugins.gracefuldrain.GracefulDrain.requestFile=/run/jenkins-maintenance/request
-Dcom.iqdoq.jenkins.plugins.gracefuldrain.GracefulDrain.stateDir=/var/lib/jenkins-maintenance   # optional
```

The directory of the request file must exist when Jenkins starts, otherwise startup fails: a
configured but unreadable maintenance channel must not let a held queue start. Mount it read-only
into the controller; only the host helper writes the file. `stateDir` defaults to
`$JENKINS_HOME/graceful-drain`; its parent must exist. The plugin creates it, or tightens an existing
one, to mode `0700` and refuses a symbolic link. At every start it deletes all acknowledgements in it,
so an acknowledgement always belongs to the running controller. A helper that reads them from
outside must run as the controller's user or as root; a directory shared through a group is
tightened as well and locks such a helper out.

The helper writes one line, `<phase> <uuid> <expiry-epoch-seconds> [<deadline-epoch-seconds>]`,
replacing the file atomically (write a temporary file, then rename it). The optional deadline is
when the helper stops waiting for running builds; the plugin only shows it (see [Banner](#banner)).
Plugin versions before 12.vc5a_c1a_78fa_8a_ reject a request with a deadline as invalid, so a helper should
add it only once every controller it drives has a newer version. The request must be a plain file, not a symbolic link.
The plugin polls it every two seconds and acknowledges each phase:

| Phase | Effect | Acknowledgement |
|---|---|---|
| `drain` | new top-level builds wait; no quiet-down | `<stateDir>/<uuid>-drain` (queue item ids) |
| `quiet` | additionally quiet-down — request it once nothing runs | quiet-down reason `Graceful drain <uuid>` (`/api/json?tree=quietDownReason`) |
| `snapshot` | saves the queue right before the controller stops | `<uuid>-snapshot` (item ids) and `<uuid>-snapshot.xml` (`queue.xml`) |
| `hold` | after the restart: queue stays blocked until the request is removed; never expires | `<uuid>-hold`, once the queue has been loaded |

Removing the request file, or an expired `drain`/`quiet`/`snapshot` request, releases everything:
blocking stops, the plugin's own quiet-down is cancelled and the acknowledgements are deleted. An
invalid request (wrong format, larger than 128 bytes, not a plain file) keeps the current state —
it neither starts nor stops blocking — and is logged once. **At startup an invalid request stops
Jenkins from starting**, because a held queue must not start by accident. A quiet-down someone set by hand before a request
arrives takes precedence: the plugin then neither blocks nor touches it until a new uuid arrives.

A typical helper: write `drain`, wait for its acknowledgement, wait until no build runs, write
`quiet`, wait for the reason, write `snapshot`, stop the controller, update it, write `hold` before
the start, wait for `<uuid>-hold`, check the queue, remove the request.

[`contrib/graceful-drain-restart`](contrib/graceful-drain-restart) is such a helper for Linux hosts
(bash, curl, flock, python3). It runs the whole protocol and takes only the host-specific steps as
commands: stopping and starting the controller and reading an acknowledgement from `stateDir`,
optionally recovering the previous controller and an extra idle check. It writes `hold` before the
stop, so whatever controller starts next keeps the queue blocked until the queue is compared. A
failure before the stop releases the queue. After the stop the `hold` stays until someone checks the
controller, unless a recover hook brings the previous controller back and its queue is complete;
the next run refuses to start while a `hold` is left. Killed without a chance to clean up between
writing `hold` and the stop, it leaves the running controller blocked until the request is removed
by hand. Distinct exit codes tell a retryable failure from one that needs a person.

```
graceful-drain-restart --url https://jenkins.example.com --request /srv/jenkins/maintenance/request \
  --read-ack 'docker compose exec -T jenkins sh -c '\''f=/var/jenkins_home/graceful-drain/$1;
      test -e "$f" || exit 1; test -f "$f" -a ! -L "$f" && cat -- "$f" || exit 3'\'' sh "$1"' \
  --stop 'docker compose stop -t 300 jenkins' --start './start-and-wait-until-up' \
  --recover './start-previous-image-and-wait-until-up'
```

Its header documents every option, what the hooks must guarantee, the exit codes and what is left
behind when a step fails. Both the running and the new controller need the plugin configured;
introducing or removing it is up to the caller. Copy the file from the repository at a release tag
(it is not a release asset) and pin its checksum; `contrib/test/run` tests it against a stand-in
controller (CI job `Host helper`).

### Banner

While a request is in force, every page shows a banner for every user, in the browser's language
(English, German):

| Phase | Banner |
|---|---|
| `drain` | a restart is pending, new builds wait, running builds may finish until the deadline (without one: first), then Jenkins prepares for shutdown and restarts within a few minutes |
| `quiet`, `snapshot` | Jenkins is restarting now |
| `hold` | on the controller that saw the request first as `hold` (the new one): the restart is complete, new builds start once the queue has been checked; on the old controller, which gets `hold` before its stop: restarting now |

From `quiet` on, the page shows the banner in place of the quiet-down reason `Graceful drain <uuid>`;
the API still reports that reason. The deadline is shown in the controller's time zone, named,
with the date if it is not today; the same text is the reason of a waiting queue item. A quiet-down
set by hand keeps its own banner. The page needs JavaScript for the banner. Running builds are not
aborted at the deadline: the helper then gives up, does not restart, and the banner disappears.

`contrib/graceful-drain-restart --announce-deadline` writes the deadline (start of the drain plus
`--busy-timeout`); without the option it writes the three fields older plugin versions accept.

### What still runs during a drain

- sub-tasks of a running build (`node` blocks, matrix configurations);
- builds whose direct upstream build is still running (`build job: …`). A build started during the
  drain has passed the same check, so chains work as long as each upstream is still running; a
  downstream build triggered with `wait: false` by a build that has since finished waits.

Everything else waits with the reason *Waiting for a controller restart: new builds start
afterwards* (with a deadline: *running builds may finish until …*), including folder and
multibranch scans.

## Pausing a drain

Upgrade the plugin before enabling `--allow-pause` on the helper. It implies
`--announce-deadline` and appends a fifth field, the literal `pause`, to the drain request only.
Older helpers never enable the controls. With Overall/Manage, use **Delay by 1 h** to let
new builds start or extend the pause by one hour, up to the original deadline. **Resume**
immediately blocks new builds again. Running builds can finish. The banner shows the pause
deadline. Managers also see the full name from the Jenkins profile of the person who paused
the drain, or the account ID if no profile exists. Both actions require a POST with Jenkins
CSRF protection and log the account ID. No action is available during quiet, snapshot or hold.

Before unblocking, the plugin invalidates `<uuid>-drain` and publishes `<uuid>-pause`
containing `<uuid> <until-epoch-seconds>`. Only a matching, unexpired marker counts.
On resume or expiry the plugin blocks first, removes the marker and acknowledges drain anew.
The helper checks the current acknowledgement around the idle check. The original busy
timeout includes every pause. If it expires the helper abandons the restart.

## Reading the saved queue

Use `--read-queue 'setpriv --reuid=jenkins --regid=jenkins --clear-groups --reset-env -- /usr/bin/python3 -I -c "$1"'`
on a host with a Jenkins account. The hook receives the bundled parser as its first argument
and the bounded snapshot on standard input. It must return only the persisted IDs and exit zero.
The helper checks uniqueness, numeric format and membership in the acknowledgement. It keeps
the raw snapshot for recovery. Without this option the parser runs as the helper user.

## Security notes

- Builds that run on the built-in node can write wherever the controller process can, including
  `stateDir`, and could fake an acknowledgement. A helper should treat acknowledgements as hints and
  verify the real state through the API (as the quiet-down reason check does). Better: give the
  built-in node no executors.
- A running build can trigger any number of downstream builds, deep or wide, and so stretch a
  drain; the helper's own timeout bounds it.
- The banner is shown to everyone who can open a page, the login page included, so visitors who
  are not logged in see from `drain` on that a restart is pending and its deadline.
- Whoever can write the request file can stop new builds and, with an invalid request, prevent the
  controller from starting. Only the helper should be able to write it.

## Development

```
mvn verify            # JenkinsRule tests, SpotBugs, Spotless check
mvn spotless:apply    # format the code
mvn hpi:run           # local controller with the plugin
```

See [CONTRIBUTING.md](CONTRIBUTING.md); contributions made with AI tools must be marked as such.
Security problems: [SECURITY.md](SECURITY.md).

Pull requests and pushes to `main` are built on Linux and Windows (GitHub Actions `CI`) and checked
by the Jenkins security scan (CodeQL); pull requests also by the dependency review, which covers the
declared Maven dependencies and the GitHub Actions. OpenSSF Scorecard rates `main` weekly, and
Dependabot keeps dependencies and actions current. The `Jenkinsfile` and the incrementals setup in `.mvn/` are for
ci.jenkins.io once the Jenkins project hosts the plugin.

## License

[MIT](LICENSE)
