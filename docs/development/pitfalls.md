# Pitfalls

Read this page before a change to capture, apply or the tests' environment, to avoid the mistakes that cost the most effort so far.
Each entry is one that took a long investigation or changed the design; mistakes that a script or helper now prevents are left out.
When you hit a new one, add it here in the same change.

## Keycloak casts what you wrap

- **Symptom:** a wrapper around a Keycloak provider or model works in tests, then fails with a `ClassCastException`, or a feature silently stops working, on a path or version that casts to Keycloak's own class.
- **Cause:** some Keycloak code casts a provider or a model to its implementation class, such as a JPA adapter, instead of using its interface.
- **Resolution:** the extension wraps with dynamic proxies that implement every interface of the wrapped object, so casts to an interface keep working; a cast to a class would still break, so the research for each new Keycloak version checks the casts on the wrapped paths (`D-54`, `D-98`, [research](keycloak-research.md)).

## Many writes fire no event

- **Symptom:** a change on `BLUE` never reaches `GREEN`, or only with the user's next login.
- **Cause:** Keycloak writes much without an event: credential counters while it validates a one-time code or a WebAuthn signature, also in a login that fails later, changes that an extension makes through the user API, and a session's state when a front-channel logout starts; admin events are optional and off by default.
- **Resolution:** capture sits under the writes, in the wrapped user provider, its user models and the federated storage, and in a listener on the session rows, not on events (`D-54`, `D-98`, `D-100`, `D-184`).

## Without the user cache there are no invalidations

- **Symptom:** a capture that relies on the user cache's invalidations works by default and misses changes with Keycloak's `stateless` feature.
- **Cause:** the feature turns the user cache off, so Keycloak sends no invalidations at all.
- **Resolution:** the wrapped providers replaced the invalidations as the capture path; what bypasses Keycloak's user API is ruled out by a precondition (`D-100`, `D-214`).

## Two nodes of one cluster race

- **Symptom:** with several nodes per cluster, `GREEN` ends with a different user or session than `BLUE`, rarely and only under concurrency.
- **Cause:** two nodes commit changes to the same user or session, and their batches reach the proxy in a different order than the commits.
- **Resolution:** a race guard after commit locks the user's and the sessions' rows, without waiting, before it sends the batch, so batches leave in commit order; a user without a stored row is locked through its federated row ([spike](../spike-multi-node-race.md), `D-37`, `D-38`, `D-99`).
  The apply on the target locks the same rows first and refuses a batch past the time in its `Switchyard-Apply-By` header, so a retried batch cannot overwrite a later one (`D-265`).
  The extended profile's multi-node test repeats the race, and checks that `GREEN` ends with the value that `BLUE` committed last (`D-277`).

## A cloned cluster joins the original

- **Symptom:** `GREEN`, cloned from `BLUE`'s database, shares `BLUE`'s caches, and tests or a real upgrade show changes that Switchyard did not deliver.
- **Cause:** the clone carries `BLUE`'s JGroups discovery rows and the certificate of JGroups' mutual TLS, so `GREEN` finds and is trusted by `BLUE`'s nodes when their JGroups versions match.
- **Resolution:** the clone deletes both before `GREEN` starts, and the operations guide requires the same and network policies between the clusters ([spike](../spike-multi-node-race.md#the-clone-and-jgroups), `C-14`).

## The extension compiles against the oldest version

- **Symptom:** code that uses a class or method of a newer Keycloak version compiles in the IDE against a newer dependency, then fails the build or at runtime on the oldest supported version.
- **Cause:** the extension supports several minor versions with one JAR.
- **Resolution:** it compiles against the oldest version, probes newer APIs at runtime, and compiles against stubs of newer interfaces that its JAR leaves out (`D-41`).

## A row lock does not delay single-use records

- **Symptom:** a test that holds a row of the target's database to build a backlog, as `holdInDatabase` does, sees a device approval or a CIBA callback applied at once, so the request it wants held is not.
- **Cause:** single-use records live in Infinispan, so their apply takes no row lock in the database.
- **Resolution:** pause the target's container for less than the hold timeout instead, as `FlowsIT`'s holds do with `KeycloakNode.pause()`; the delivery and the readiness check wait, and resume when it is unpaused.

## A used refresh token works again within the same second

- **Symptom:** with refresh token rotation and `refreshTokenMaxReuse` 0, a test that expects a used refresh token to be refused sees it accepted, now and then.
- **Cause:** Keycloak refuses a used token only when it was issued before the client session's last refresh, and compares both in whole seconds; within the same second it takes the used token for the current one and accepts it.
- **Resolution:** wait for the next second before the refresh that replaces a token the test later expects to be refused, as `FlowsIT.rotatedRefreshTokensSurviveASwitchAndARollback` does.
  A refused reuse also detaches the client's session, so a test that checks a refusal and then refreshes the same session needs a second sign-in.

## An import's report disappears before its departure

- **Symptom:** `NodeDepartureIT` sees the import process report and exit successfully, but the controller has no `departed` log line for it.
- **Cause:** an import without a cache cluster can become silent while it runs; another live node's report then removes it under the silent-node fallback, before its orderly departure arrives.
  The one-second capture interval in tests makes this race easier to reach.
- **Resolution:** assert that the import logged a successfully sent node report with its own name and `departing=true`, and that its report is absent from status afterward, rather than requiring the departure itself to remove the report.
  Keep the assertions that the serving node remains and the direct route can be selected.

## A clock reset makes a live node appear silent

- **Symptom:** after a test resets Keycloak's time offset, node reports succeed but a cutover or preflight says that the node does not report.
- **Cause:** timestamp ordering retained the report sent with the advanced clock and ignored later reports until real time caught up.
- **Resolution:** order reports within one process by their existing incarnation and sequence, retaining timestamp ordering across incarnations or without metadata.
  After a clock reset or controller pause, tests wait for fresh clock reports with `ProxyNode.awaitClockAgreement()`; they no longer restart a node to discard a future-dated report.

## Independent environments share an image tag

- **Symptom:** `SandboxIT` cannot find the locally built proxy image and tries to pull it from a registry, while the shared test environment starts containers from the same tag.
- **Risk:** both environments built independent futures under a fixed, daemon-wide image tag; awaiting one future does not prevent the other build from replacing that tag.
  The failed CI reports did not capture the exact lookup and retagging interleaving.
- **Resolution:** create every local image through `SwitchyardEnvironment.imageBuild`, which gives each build its own tag, including rebuilds, while containers within one environment reuse the same future.
  Keep parallel execution, Docker's layer cache and Testcontainers' session-scoped cleanup.

## Concurrent image builds lose a layer snapshot

- **Symptom:** an environment fails to start with `Could not build image: NotFound: parent snapshot sha256:… does not exist`, and every test of the class errors at initialisation.
- **Cause:** the environment builds the proxy, LDAP and Keycloak images at the same time, and they share base layers; on a runner's Docker daemon one build can lose the layer another one depends on.
- **Resolution:** build local images only through `SwitchyardEnvironment.imageBuild`, whose images build one at a time in a JVM.
  Containers still start in parallel, and environments still run in parallel once their images exist.

## The sandbox's checked ports are taken before Docker binds them

- **Symptom:** `SandboxIT` fails to start a container with `failed to bind host port: address already in use`.
- **Cause:** checking a port with a temporary socket does not reserve it for Docker; ports chosen with `ServerSocket(0)` come from the host's ephemeral range and can be taken by outgoing connections or automatically mapped containers.
- **Resolution:** select the sandbox's eleven consecutive test ports outside Linux's configured ephemeral range, checking every port.
  On other platforms, avoid ports 32768 through 65535 conservatively.
  This reduces collisions without changing the developer sandbox's fixed addresses, but another explicit listener can still take a checked port before Docker binds it.

## Docker Hub limits pulls

- **Symptom:** a test, the dev environment or CI fails to pull an image with a rate-limit error, only sometimes.
- **Cause:** Docker Hub limits the pulls of anonymous clients, and the CI runners and developers share addresses.
- **Resolution:** pull Docker Hub images through Google's mirror, such as `mirror.gcr.io/library/postgres` and `mirror.gcr.io/jaegertracing/jaeger`, never from Docker Hub directly; images with a registry of their own, such as `quay.io/keycloak` and the Red Hat Hardened Images on `registry.access.redhat.com/hi`, come from that registry (`D-137`).
