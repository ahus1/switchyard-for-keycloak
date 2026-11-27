# Code map

Read this page before a change that touches code you have not worked on, to find the module and package it belongs in.
The [architecture guide](../architecture.md) explains the concepts; this page says where they live.

## Modules and packages

| Module | Package or folder | What it holds |
|---|---|---|
| `switchyard-common` | `org.keycloak.switchyard.common` | The wire contracts: the batch, its header and envelope, one record per item type, and the snapshots they carry. Pure Java, without Keycloak, Quarkus or Vert.x, since both the extension and the proxy use it. |
| `switchyard-spi` | `org.keycloak.switchyard.spi` | The extension's entry: the event listener's factory, the options, the item cipher, the meters in `SwitchyardMetrics` and the wrapping of Keycloak's providers. Keycloak dependencies are `provided`, and only `switchyard-common` is shaded into the JAR. |
| | `….spi.capture` | Capture inside Keycloak's transaction: the request's context, the snapshots read before commit, the race guard's row lock, the dispatch to the proxy after commit, the capture state, the node reports, the resync of failed batches and tracing. |
| | `….spi.user` | The wrapped user provider and federated storage, and the proxies of the user models they return, which record every write. |
| | `….spi.singleuse` | The wrapped single-use object and revoked token providers, and the keys they replicate. |
| | `….spi.events` | The wrapped event store, which mirrors stored events. |
| | `….spi.apply` | The endpoint that applies a peer's batch, and one writer per kind of data, with the echo-loop guard. |
| | `….spi.resync` | The admin endpoint that resends batches Keycloak could not send. |
| | `src/stub/java` | Interfaces of newer Keycloak versions that the extension compiles against and leaves out of its JAR. |
| `switchyard-proxy` | `org.keycloak.switchyard.proxy` | One package: the public routing and the markers, the ingestion and the sequencer, the queue and its delivery to each cluster, readiness, the cutover and its preflight, the write gate that enforces the freeze with the built-in and the operator's rules, the management routes, the persisted state, the options, the meters in `ProxyMetrics` and tracing. The queue's indexes, chains and ended futures live in `InMemoryEventStore`, which the hold in `RequestHold` waits on. The queue's spill lives in `InMemoryEventStore`, with its files in `SegmentFiles`, their encryption in `SpillCipher`, a record's plaintext in `SpillPayload`, the directory in `SpillDirectory` and the resync of parked keys in `ParkedKeyResync`. Search it by the concept's name. |
| `switchyard-e2e` | `src/main/…/e2e` | The container environment of the tests and of the [developer sandbox](../sandbox.md): Keycloak nodes, the proxy, the secrets, and a stub of CIBA's authentication channel. |
| | `src/test/…/e2e` | The end-to-end tests, one class per area, and their helpers ([testing](testing.md)). |
| `switchyard-e2e-providers` | `org.keycloak.switchyard.e2e.providers` | Providers that the tests deploy into Keycloak, such as a user federation without import and a test endpoint. |
| `switchyard-dist` | | The distribution ZIP with the JARs, the examples, the docs and the SBOMs. |

Outside the modules, `dev/` holds the sandbox and the operators' scripts, `examples/` the Compose and Kubernetes examples and, in `examples/metrics/`, the Grafana dashboard, the example alerts and the Prometheus configuration, and `.github/scripts/` the scripts of CI.

## One captured change, end to end

A user who changes a profile field on `BLUE`, followed through the packages; the [architecture guide](../architecture.md#how-a-change-travels) explains each step.

1. `….spi.user`: the user model's proxy records the write in the request's context.
2. `….spi.capture`: before commit, the snapshot reader reads the user and the guard takes the row lock; after commit, the dispatcher sends one batch to the proxy.
3. `….common`: the batch carries the item, encrypted, with its envelope in the clear.
4. `….proxy`: the ingestion gives the batch its sequence number and queues it for `GREEN`; the delivery sends it in order once `GREEN` is ready.
5. `….spi.apply`: `GREEN`'s apply endpoint decrypts the item and the user writer applies it, flagged so it is not captured again.
