# Recipe: a new item type

Read this page before you replicate a new kind of data between the clusters, such as stored events were added.
The [architecture guide](../../architecture.md#what-the-extension-captures) explains what the extension captures; the [code map](../code-map.md) names the packages.

1. **Spec and decisions.** The feature's spec names the data, when it is captured, and what the target does when it does not apply; the plan decides the capture path ([new requirement](new-requirement.md)).
2. **Research.** Find where Keycloak writes the data, in which transaction, and whether it fires an event or only a write through a provider you can wrap ([research](../keycloak-research.md), [pitfalls](../pitfalls.md)).
3. **Wire contract** in `switchyard-common`: a record for the item with its `TYPE`, listed in the payload's subtypes and its `permits`, the user it names or `null`, and any field the proxy needs in the envelope; a case in the module's wire contract test.
4. **Capture** in `switchyard-spi`: record the target in the request's capture context during the transaction, read and serialize it after commit in the race guard's transaction, and add it to the resync of failed batches; wrap the provider in a package of its own when no event covers the write, and register the wrapper's factory in `META-INF/services`.
5. **Apply** in `….spi.apply`: one writer for the item, called from the batch applier, which applies under the echo-loop guard so the target does not send it back, and is idempotent, since a batch can arrive twice.
   Decide whether the item is an end, an update or neither, which entity it belongs to, and what it covers and replaces, as the [architecture guide](../../architecture.md#crossing-changes) defines them, and add it to `CrossingRefusals` and `Settling` accordingly, so a crossing change is refused and the cluster's own replaced changes are settled.
6. **Proxy**: only if the envelope needs a new clear field for the hold or the order; the controller has no rules per item type and forwards every item unchanged.
7. **Tests**: unit tests for the capture context and the writer's edge cases, and an end-to-end case in the test class of its area, with a user of its own ([testing](../testing.md)).
8. **Docs**: the architecture guide's section on what the extension captures, the operations guide if operators see it, the threat model if the data is sensitive or adds a trust path, the [known limitations](../../../.spec/known-limitations.md) and [follow-ups](../../../.spec/keycloak-follow-ups.md) it adds or removes, and the PRFAQ's list of what Switchyard replicates.
9. **Release notes**: a line in the coming release's notes under `docs/release-notes/`, saying what now reaches the other cluster.
