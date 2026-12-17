# Recipe: dependency updates

Read this page when Dependabot opens a pull request for a Maven dependency or plugin, when you update the Keycloak 26.8 test target, or when a security alert has no update that fits.
[Testing](../testing.md) describes the checks that every pull request runs.

Dependabot checks the Maven dependencies and plugins every weekday and opens pull requests against `main`; nothing merges by itself.
A new release waits seven days before Dependabot proposes it, except for a security update and a Quarkus patch, which carries fixes of its third-party dependencies.
Its configuration is in `.github/dependabot.yml`; the pinned actions have their own entry.

1. **Find the results**: the pull requests carry the label `dependencies`; the update log is under the repository's Insights, Dependency graph, Dependabot; the alerts are under Security.
2. **Review a pull request**: a Keycloak, Quarkus or Java change must keep the constraints of `C-2` in the [constitution](../../../.spec/constitution.md), and a build dependency must match the selected Quarkus release.
   Merge the pull request only when CI passes.
3. **What Dependabot does not propose**: Quarkus major and minor releases, the Keycloak artifacts, and Jackson, Micrometer and Infinispan.
   The extension compiles against the versions of the oldest supported Keycloak version, which these three follow; they change with it, as [new Keycloak minor](new-keycloak-minor.md) describes, not with a newer Keycloak patch release.
   Vert.x has no version of its own; the Quarkus platform supplies it.
4. **Update the Keycloak 26.8 test target** to a new patch release by hand, because Dependabot cannot see it:
   1. Change `keycloak.latest.version` in `pom.xml`.
   2. Set the new `green` version in `.github/supported-versions.json` wherever the old patch stands, and run `java .github/scripts/CheckIds.java --fix`.
   3. Change what `CheckIds.java` still reports, which is the version in `examples/compose/compose.yaml` and its README, the manifests and README under `examples/kubernetes/`, and `switchyard-dist/src/main/assembly/dist.env`.
   4. Run `dev/ci.sh upgrade-paths docs` and commit with a plain sentence, such as "Keycloak 26.8.3 is the test target".
5. **A dependency that Dependabot cannot update**: a fix may be missing or may not fit a supported Keycloak or Quarkus version.
   Leave the pull request open or close it with the reason.
   When users are exposed, add a limitation to `.spec/known-limitations.md`.
6. **Do not rely on silence**: Dependabot's coverage is incomplete, so no pull request does not mean that the build has no known vulnerabilities.
7. **Maintained branches**: Dependabot targets `main` only, so backport the updates that a branch needs.
