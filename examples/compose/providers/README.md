# Provider JARs

Put your own provider JARs here, for example a custom authenticator or a user storage provider.
The Keycloak images of both clusters include every JAR in this directory.
After you add or change one, run `docker compose up -d --build`; to rebuild only `GREEN`, see the [guide](../README.md#rebuild-green).
