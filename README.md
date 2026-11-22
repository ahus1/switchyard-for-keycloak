# Switchyard

<p align="center">
  <img src="switchyard.svg" alt="Switchyard: zero-downtime upgrades, blue-green deployments for Keycloak" width="600">
</p>

Upgrade Keycloak without downtime, and roll back the same way.

Today, a Keycloak upgrade across minor or major versions means a maintenance window.
While the cluster is down, nobody can log in or refresh a token.
If the new version misbehaves, rolling back means restoring a backup and losing everything that happened since.

Switchyard turns an upgrade into a traffic switch with an undo button:

- **Two clusters, side by side.** Keep BLUE on your current version and start GREEN on the next one, on a clone of the database.
- **Kept in sync, both ways.** A small Keycloak extension reports logins, token refreshes, logouts and user changes.
  The Switchyard proxy replays them on the other cluster.
- **One call to switch.** The proxy moves public traffic from BLUE to GREEN.
  Users can log in and log out, sessions and refresh tokens keep working, and applications need no changes.
- **One call to roll back.** Sessions created on the new version still work on the old one, so going back is as safe as going forward.
- **Asleep between upgrades.** Install Switchyard once; it costs nothing until you wake it for the next upgrade.

The same switch works for other planned moves to a new cluster with its own database, on the same Keycloak version or a newer one:

- **Database upgrades.** Clone the database to the new database version, start GREEN on it, and switch.
- **New infrastructure**, such as another database host or another platform.
- **A switchover between regions**, with the proxy outside both; the latency between the regions adds to every login and refresh while Switchyard records.

## Try it on your machine

With Docker Compose or Podman Compose, the [Compose example](examples/compose/README.md) runs a minimal deployment with TLS and walks you through an upgrade and a rollback with `curl`.

To change Switchyard, the sandbox needs JDK 21 or later and Docker or Podman.

```shell
dev/sandbox.sh
```

The sandbox starts the proxy and BLUE on Keycloak 26.6, and GREEN on Keycloak 26.8 on a clone of BLUE's database when you ask for it.
Log in to the account console through the proxy, switch to GREEN, and reload: you are still logged in.
Switch back, and you still are.
The [sandbox guide](docs/sandbox.md) walks you through it step by step, including the status page and the traces of each change.

## Download

While the repository is private, the [releases](https://github.com/ahus1/switchyard/releases) are visible to preview users with read access to it.
Each release holds the Switchyard extension for Keycloak's `providers` directory, the proxy as a single JAR, a ZIP with both, and their checksums and SBOMs.
The proxy is also the public container image `quay.io/ahus1/switchyard`.
The [operations guide](docs/operations.md#download) says how to verify the files and run the image, and which Keycloak versions each release supports.

## Status

Switchyard is under active development, and its first releases go to preview users; see [Download](#download).
It supports upgrades from Keycloak 26.6 to 26.8, and from one 26.8 patch release to a later one.

What is kept in sync between the two clusters:

- **Users**, including users of a user federation, with their credentials, role, group and organization memberships, consents, identity provider links and verifiable credentials.
- **Sessions**, online and offline, including those of service accounts, and logouts.
- **Single-use records and revoked tokens**, such as device codes and used action tokens.
- **Stored user and admin events.**

Not yet kept in sync: the resources of user-managed access (UMA) that users own and the permissions they share.

During an upgrade, realm settings, clients, client scopes, roles, groups, organizations, identity providers, authentication flows and keys must not change, because Switchyard does not synchronize them.
Memberships in groups and organizations are user data and can change.
The proxy does not yet refuse such edits.
The [operations guide](docs/operations.md) lists all preconditions.

The proxy keeps its queue in memory, which is enough for an upgrade when you [size it](docs/operations.md#size-the-queue) for the time it takes to clone the database and start the new cluster.

We are looking for Keycloak operators who try it in their test environments with their own realms and upgrade paths, and tell us what breaks.
Open an issue with what you tried and what you saw.

## What Switchyard is not

- **Not multi-region.** Each change reaches the other cluster before the request completes, so the latency between regions would slow down every login; it suits a planned switchover between regions, not running in both regions concurrently.
- **Not permanent.** It runs for an upgrade; the freeze on structural edits is too restrictive for longer.
- **Not active-active.** The proxy sends the requests for a user or a session to one cluster at a time; background jobs on both clusters can still conflict.
- **Not a merge of operations.** It copies the whole state of a user or session, and the last write wins; concurrent requests are serialized to avoid conflicts and lost writes.

## Learn more

- [PRFAQ](docs/prfaq.md): why Switchyard exists and what it promises.
- [Architecture](docs/architecture.md): how it works inside Keycloak and the proxy.
- [Operations guide](docs/operations.md): preconditions, deployment, configuration and what you observe during an upgrade.
- [Threat model](docs/threat-model.md) and [security policy](SECURITY.md).

## Switchyard and Keycloak

Switchyard is a separate project from [Keycloak](https://www.keycloak.org/): it extends Keycloak through its provider interfaces and runs next to it, and the Keycloak project does not ship it.
It is maintained by the people in [`MAINTAINERS.md`](MAINTAINERS.md).
Report problems with Switchyard here, not in Keycloak's repository; [`CONTRIBUTING.md`](CONTRIBUTING.md) says how.

## Trademarks

Keycloak™ is a trademark of The Linux Foundation®.
Keycloak is a Cloud Native Computing Foundation incubating project.
For the trademarks of The Linux Foundation, see its [Trademark Usage](https://www.linuxfoundation.org/legal/trademark-usage) page.

## License

[Apache License 2.0](LICENSE.txt).
