# Security

## Reporting a vulnerability

Report it privately, through GitHub: on this repository's **Security** tab, choose **Report a vulnerability**. Only the maintainers see the report. Please don't open a public issue or pull request for it, because that publishes the problem before a fix exists.

A useful report says:

- which module and version it affects, such as `com.oddlyclever.kgit:kgit:0.1.1`
- what an attacker could do with it, and what they need first, such as control of a repository the application opens, or of the server it clones from
- how to reproduce it: a failing test, a sample input, or the steps

You'll get a reply on the report itself. When the problem is confirmed, the fix ships in a new release and the advisory is published with that release, crediting you unless you'd rather not be named.

## What counts

kgit reads repositories and talks to servers that someone else made, so these are the reports that matter most:

- a repository, or a server, that makes kgit write outside the working tree or the repository's own folder, or into `.git` from a checkout
- credentials sent to a host the application did not give them for
- input that makes kgit use memory or time without bound, past the limits [`GitLimits`](core/README.md#opening-a-repository-someone-else-made) sets
- `kgit-ssh` made to run anything but the `ssh` it was given, or to give it an option from an address

## Supported versions

Every module is released together, at one version. Until 1.0, fixes go into the next release only, not into older versions, so the fix for a vulnerability is to update to the release that contains it.
