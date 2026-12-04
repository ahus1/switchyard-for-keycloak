# Support

Switchyard for Keycloak is a separate open source project that the community maintains.
It is not an official part of Keycloak.
This page tells you where to go with a question, a problem or an idea.
Before you ask, check the [operations guide](docs/operations.md) and the list of [what Switchyard does not do yet](docs/operations.md#what-users-and-operators-may-notice).

## Ask a question

Ask how to set up or run Switchyard in the [Q&A discussions](https://github.com/ahus1/switchyard-for-keycloak/discussions/categories/q-a).
Say which Keycloak versions `BLUE` and `GREEN` run, which Switchyard version you use, and what you have tried.

## Report a problem or suggest a change

- Open an issue for a [bug](https://github.com/ahus1/switchyard-for-keycloak/issues/new?template=bug.yml) or a [feature](https://github.com/ahus1/switchyard-for-keycloak/issues/new?template=feature.yml).
  Don't attach realm exports, or logs that hold user data or host names.
- Tell us how an upgrade went in the [experience reports](https://github.com/ahus1/switchyard-for-keycloak/discussions/new?category=experience-reports), whether it worked, rolled back or failed in a rehearsal.
- To fix something yourself, read the [contributing guide](CONTRIBUTING.md).

## Report a vulnerability

Don't open an issue or a discussion.
Report it privately as the [security policy](SECURITY.md) describes.

## What the maintainers don't support

- Keycloak versions outside the [supported versions](docs/operations.md#supported-versions) of your Switchyard release.
- Older Switchyard releases: [upgrade](docs/operations.md#upgrade-switchyard) to the latest release first.
- Problems in Keycloak itself, which belong to [Keycloak](https://github.com/keycloak/keycloak/discussions).
- Help with your own infrastructure, such as your load balancer, database or Kubernetes cluster.

The maintainers work on Switchyard in their own time and can't promise an answer by a given date.
