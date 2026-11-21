# Switchyard ${project.version}

Switchyard upgrades Keycloak without downtime, with a rollback that keeps users and sessions.
Read the [operations guide](https://github.com/ahus1/switchyard/blob/main/docs/operations.md) before you start.

## Install

1. Copy `switchyard-spi-${project.version}.jar`, the Switchyard extension, to the `providers` directory of every Keycloak node in both clusters, and run `kc.sh build` if your nodes start with `--optimized`.
2. Start the proxy with Java 21 or later, with its options as environment variables, for example `SWITCHYARD_SECRET=… java -jar switchyard-proxy-${project.version}-runner.jar`.
3. Configure the extension and the proxy, and point clients to the proxy's public port, as the operations guide describes.

The proxy is also available as the container image `quay.io/ahus1/switchyard`.

## Licence

Switchyard is licensed under the Apache License 2.0, see `LICENSE.txt`.
The JARs bundle third-party dependencies whose licences are listed in `licenses/`.
