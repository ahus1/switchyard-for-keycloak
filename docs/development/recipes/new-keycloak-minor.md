# Recipe: a new supported Keycloak minor release

Read this page when Keycloak publishes a minor release that Switchyard should support, or when the oldest supported one is dropped.
The [operations guide](../../operations.md#supported-versions) states what is supported.

1. **Research**: check out the new version's sources and compare the paths the extension relies on with the newest supported version, starting with the [architecture guide's table of internals](../../architecture.md#keycloak-internals) ([research](../keycloak-research.md)).
2. **Versions**: add the minor release and its upgrade paths to `.github/supported-versions.json`; when it becomes the default target, update `keycloak.latest.version` in `pom.xml`, the version defaults of `examples/compose/compose.yaml`, the image and Operator pins under `examples/kubernetes/` and `switchyard-dist/src/main/assembly/dist.env`; `CheckIds.java` fails while they disagree.
3. **Code**: probe a new or changed API at runtime, since the extension compiles against the oldest supported version, and add a stub for an interface the oldest one lacks; adapt a test that names a version.
4. **Tests**: the full verify with the new default, and each new upgrade path with `-Dkeycloak.blue.version` and `-Dkeycloak.green.version`; the extended tests on the new version.
5. **Review** what the release may have changed:
   - the [Keycloak follow-ups](../../../.spec/keycloak-follow-ups.md), since an upstream fix can remove a workaround;
   - the [known limitations](../../../.spec/known-limitations.md) that name a Keycloak version;
   - the architecture guide's table of internals;
   - the [pitfalls](../pitfalls.md).
6. **Docs**: the supported versions and upgrade paths in the operations guide, `README.md`, the examples' READMEs and `CONTRIBUTING.md` where they name versions.
7. **Release notes**: a line in the coming release's notes under `docs/release-notes/`, naming the version and its upgrade paths.
