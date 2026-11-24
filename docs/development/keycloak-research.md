# Researching Keycloak's internals

Read this page before a change that depends on how Keycloak behaves inside, such as its providers, transactions, sessions, caches or credentials, and when a new Keycloak version comes out.

## Check out the sources

Check out the sources of each supported version, as listed in [`.github/supported-versions.json`](../../.github/supported-versions.json), outside this repository, so they show up neither in its searches nor in its Git status:

```shell
git clone --filter=blob:none https://github.com/keycloak/keycloak.git ~/src/keycloak
cd ~/src/keycloak
git worktree add ../keycloak-26.6.4 26.6.4
git worktree add ../keycloak-26.8.2 26.8.2
```

The extension compiles against the oldest supported version, so a class or method that only a newer one has needs a probe at runtime, or a stub in `switchyard-spi/src/stub/java`.

## What to look for

- **Casts.** Keycloak sometimes casts a provider or a model to its own class, which breaks a wrapper; search the path of your change for casts and `instanceof` checks of the classes you wrap ([pitfalls](pitfalls.md)).
- **Transactions.** Find where the change is written and committed: the transaction it runs in, the callbacks enlisted before and after commit, and whether the request answers before or after them.
- **Caches.** Find which cache holds the data, whether its invalidations reach the other nodes, and what a feature such as `stateless` turns off.
- **Events.** Check whether the change fires an event at all; many writes do not, which is why the extension wraps providers.
- **Differences between versions.** Compare the same path in the oldest and the newest supported version, for example with `git diff 26.6.4 26.8.2 -- <path>`.

Confirm what you read with a test against a real Keycloak container before you rely on it.

## Record what you find

- An internal that the extension now relies on, or a difference between versions, goes into the [architecture guide's table of internals](../architecture.md#keycloak-internals), with the guard that catches a change.
- A change in Keycloak that would remove a workaround goes into the [Keycloak follow-ups](../../.spec/keycloak-follow-ups.md).
- A behaviour that cost much effort to find goes into the [pitfalls](pitfalls.md).
