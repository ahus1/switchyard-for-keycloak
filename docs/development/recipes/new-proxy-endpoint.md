# Recipe: a new endpoint, status code or refusal of the proxy

Read this page before you add an endpoint to the proxy, or a state, advice, preflight check or refusal that it reports, such as the preflight check was added.
The [code map](../code-map.md) says where the proxy's routes live; the [reference](../../reference.md) lists what exists.

1. **Spec and decisions.** The feature's spec names the endpoint or code, who calls it, its authentication and its answers ([new requirement](new-requirement.md)).
2. **Route**: an operator's endpoint goes on the management interface behind the shared secret; an endpoint that Keycloak or a browser calls goes on the public routes, and the routing must not forward it to a cluster.
3. **Codes**: each state, advice, check and refusal reason is a constant of the proxy's status code enum, with a message that names the reason and the next step; free text is not a code.
4. **Extension side**: if the proxy needs facts from Keycloak, the extension's endpoint goes into `….spi.apply` or `….spi.resync` behind the same secret, and its answer into `switchyard-common`.
5. **Script**: an operator's endpoint gets a helper in `dev/` that prints the request it sends, linked from the examples' `bin/`.
6. **Tests**: a unit test of the proxy against a fake cluster for each answer and refusal, and an end-to-end case only for what needs real Keycloak ([testing](../testing.md)); the reference page's unit test fails until the page lists the new code.
7. **Docs**: the [reference](../../reference.md) for the endpoint and each code, the operations guide for when an operator uses it, the status page or JSON if it reports the result, and the [threat model](../../threat-model.md) for each new endpoint and who may call it.
8. **Release notes**: a line in the coming release's notes under `docs/release-notes/`, saying what operators can now do or will see.
