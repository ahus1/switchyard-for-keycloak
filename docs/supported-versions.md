# Supported Keycloak versions

This release of Switchyard supports upgrades between Keycloak 26.6, 26.7 and 26.8, with the rollback to the version you started from.
A patch release of these minor releases works too.

CI tests these upgrade paths, from the version `BLUE` runs to the version `GREEN` runs:

- 26.6.4 to 26.8.2, the default path of the tests;
- 26.6.4 to 26.7.5;
- 26.7.5 to 26.8.2;
- 26.8.0 to 26.8.2.

<!-- Rendered from .github/supported-versions.json by `java .github/scripts/CheckIds.java --fix`; edit the JSON, not this page. -->
