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
  Users can log in and log out, sessions and refresh tokens keep working, and applications notice nothing.
- **One call to roll back.** Sessions created on the new version still work on the old one, so going back is as safe as going forward.
- **Asleep between upgrades.** Install Switchyard once; it costs nothing until you wake it for the next upgrade.

## Try it on your machine

All you need is JDK 21 or later and Docker or Podman.

```shell
dev/sandbox.sh
```

The sandbox starts the proxy and BLUE on Keycloak 26.6, and GREEN on Keycloak 26.8 on a clone of BLUE's database when you ask for it.
Log in to the account console through the proxy, switch to GREEN, and reload: you are still logged in.
Switch back, and you still are.
The [sandbox guide](docs/sandbox.md) walks you through it step by step, including the status page and the traces of each change.

## Status

Switchyard is under active development and not released yet.
We are looking for Keycloak operators who try it in their test environments with their own realms and upgrade paths, and tell us what breaks.
Open an issue with what you tried and what you saw.

## Learn more

- [PRFAQ](docs/prfaq.md): why Switchyard exists and what it promises.
- [Architecture](docs/architecture.md): how it works inside Keycloak and the proxy.
- [Operations guide](docs/operations.md): preconditions, deployment, configuration and what you observe during an upgrade.
- [Threat model](docs/threat-model.md) and [security policy](SECURITY.md).

## License

[Apache License 2.0](LICENSE.txt).
