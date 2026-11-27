# Recipe: a new supported Keycloak minor release

Read this page when Keycloak publishes a minor release that Switchyard should support, or when the oldest supported one is dropped.
`.github/supported-versions.json` states what is supported; `java .github/scripts/CheckIds.java --fix` renders it into the page [Supported Keycloak versions](../../supported-versions.md), which the release notes on GitHub repeat, and `CheckIds.java` fails while the page differs.

1. **Research**: check out the new version's sources and compare the paths the extension relies on with the newest supported version, starting with the [architecture guide's table of internals](../../architecture.md#keycloak-internals) ([research](../keycloak-research.md)).
2. **Versions**: add the minor release and its upgrade paths to `.github/supported-versions.json` and render the page with `--fix`; when it becomes the default target, update `keycloak.latest.version` in `pom.xml`, the version defaults of `examples/compose/compose.yaml`, the image and Operator pins under `examples/kubernetes/` and `switchyard-dist/src/main/assembly/dist.env`; `CheckIds.java` fails while they disagree.
3. **Write endpoints**: list the new version's write endpoints with `.github/scripts/ListWriteEndpoints.java` into `switchyard-proxy/src/test/resources/write-endpoints/<version>.txt`, classify each new one as open or frozen by `R-PRX-54` and `R-PRX-55` of the [015 spec](../../../.spec/specs/015-security-gaps/spec.md), add the version to `BuiltInRulesTest`, and adapt `builtin-rules.yaml` until it passes, so the proxy neither refuses a replicated write nor forwards a structural one while Switchyard records.
4. **Code**: probe a new or changed API at runtime, since the extension compiles against the oldest supported version, and add a stub for an interface the oldest one lacks; adapt a test that names a version.
5. **Tests**: the full verify with the new default, and each new upgrade path with `-Dkeycloak.blue.version` and `-Dkeycloak.green.version`; the extended tests on the new version.
6. **Review** what the release may have changed:
   - the [Keycloak follow-ups](../../../.spec/keycloak-follow-ups.md), since an upstream fix can remove a workaround;
   - the [known limitations](../../../.spec/known-limitations.md) that name a Keycloak version;
   - the architecture guide's table of internals;
   - the paths of the admin API v2 and of `ui-ext` that name a user or a session, which the hold expects as `users/{id}` and `sessions/{id}` (`D-212`); a version between `users` and the ID, or a new form, needs a change of `RequestHold.adminKeys`;
   - the [pitfalls](../pitfalls.md).
7. **Docs**: `README.md`, the PRFAQ, the examples' READMEs and `CONTRIBUTING.md` where they name versions.
8. **Release notes**: a line in the coming release's notes under `docs/release-notes/`, naming the version and its upgrade paths.
