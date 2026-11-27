# Switchyard for Keycloak ${project.version}

Switchyard upgrades Keycloak without downtime, with a rollback that keeps users and sessions.
This ZIP holds everything you run with this release.

## Try it with Docker Compose

You need Docker Compose v2 or Podman Compose, and nothing else.
From the directory of this README:

```shell
cd examples/compose
docker compose run --rm setup
docker compose up -d
```

Then open <https://switchyard.localhost:8443/realms/demo/account>, accept the browser's warning for the generated certificate authority, and log in as `test` with the password `password`.
The [Compose guide](examples/compose/README.md) explains the example, walks you through an upgrade and a rollback, and shows how to run the smoke test.
The example takes the proxy from the published image `quay.io/ahus1/switchyard:${project.version}`.

## What is in this ZIP

| Path | Content |
|---|---|
| `switchyard-spi-${project.version}.jar` | The Switchyard extension: copy it to the `providers` directory of every Keycloak node in both clusters, and run `kc.sh build` if your nodes start with `--optimized`. |
| `switchyard-proxy-${project.version}-runner.jar` | The proxy: start it with Java 21 or later, with its options as environment variables, for example `SWITCHYARD_SECRET=… java -jar switchyard-proxy-${project.version}-runner.jar`. The proxy is also available as the container image `quay.io/ahus1/switchyard:${project.version}`. |
| `builtin-rules.yaml` | The proxy's built-in rules, which classify writes as open or frozen while Switchyard records, as a reference for your own rules file; the proxy holds them and does not read this file. |
| `examples/` | The [Compose example](examples/compose/README.md) with its `compose.dist.yaml` and `.env`, which take the extension from this ZIP and the published proxy image, its helper scripts in `examples/compose/bin/`, which call the proxy's management API and print each `curl` command they run, and `smoke-test.sh`, which logs in, switches to `GREEN` and back. |
| `docs/` | The [Keycloak versions this release supports](docs/supported-versions.md), the guides: [operations](docs/operations.md), [architecture](docs/architecture.md), [threat model](docs/threat-model.md), [reference](docs/reference.md), the page for [application owners](docs/applications.md), to forward to them, and the release notes. |
| `LICENSE.txt`, `licenses/` | The Apache License 2.0, and the licences of the third-party dependencies that the JARs bundle. |

Read the [operations guide](docs/operations.md) before you start an upgrade.
Links in the guides to files that this ZIP does not hold lead to the same file at the tag of this release on GitHub.

## Licence

Switchyard is licensed under the Apache License 2.0, see `LICENSE.txt`.
The security policy is in [SECURITY.md](SECURITY.md).
