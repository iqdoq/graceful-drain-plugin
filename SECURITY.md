# Security Policy

## Reporting a vulnerability

Please **do not open a public issue** for a security problem.
Report it privately through [GitHub private vulnerability reporting](https://github.com/iqdoq/graceful-drain-plugin/security/advisories/new).
We confirm receipt within five working days and agree a disclosure date with you.

Once the plugin is hosted by the Jenkins project, the
[Jenkins security process](https://www.jenkins.io/security/reporting/) applies instead.

## Supported versions

Only the latest release receives security fixes.

## Scope

The plugin's trust model — who may write the request file, what the state directory protects, and
what builds on the built-in node can do — is described in the README under "Security notes".
Behaviour that matches those notes is not a vulnerability; a way around them is.
