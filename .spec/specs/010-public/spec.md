# 010 Once the repository is public

Status: draft, a collection of ideas; not reviewed.

## Goal

Collect what becomes possible, or free, once `ahus1/switchyard-for-keycloak` is public, so that making it public is one planned step and not a series of surprises.
Each idea names where it comes from; the review turns the ideas into EARS requirements or drops them.

## Scope

In scope: CI, release and repository settings that GitHub offers only for public repositories, or only with Enterprise Cloud for private ones; and the documentation and outreach that serve a public launch or need measurements from real migrations, moved from [008](../008-adoption/spec.md).

Out of scope:

- Changes to the extension's or the proxy's behaviour ([009](../009-hardening/spec.md)).
- Documentation for adopters of the first releases ([008](../008-adoption/spec.md)).
- Publishing to Maven Central, which [007](../007-release/spec.md) leaves out for reasons unrelated to visibility.
- A developer guide for contributors and agents, which does not wait for the repository to go public ([014](../014-developer-guide/spec.md)).

## Ideas

### Before the repository goes public

- A secret scan in the release and the nightly workflows, which fails the run before anything is published: Trivy's secret scanner checks the files of the ZIP, including the JARs, and the proxy image built for `amd64` and loaded locally, since `build-image.sh` builds and pushes in one step today.
  - Trivy reads both the image's layers and the files, works offline and found nothing in a manual scan of 2026-11-24, so it needs no allowlist; TruffleHog verifies its findings with the providers' services and reported unverified false positives, the JDBC URLs of the docs and the Compose example and the base image's RPM database.
  - Trivy is pinned with its version and checksum in `.github/tools.env` and downloaded as a release binary, as lychee is (`D-187`), and not through `aquasecurity/trivy-action`, since Trivy's actions and one of its releases were compromised in March 2026.
  - Alternative: Gitleaks, a single binary without network access, which needs the image exported to scan it.
- A one-time scan of the whole Git history, as making the repository public publishes every commit.
  - Decide whether to publish the history or to start the public repository from a fresh first commit; the history holds `attic/`, with the design conversation that started the project, and every internal note of the specs' drafts.
- The name cleared with the Linux Foundation's legal team before the first public release, since renaming later breaks operators' options (`switchyard.*`), metrics, span names, dashboards and image names (user input, 2026-11-27).
  - "Switchyard": a US application for SWITCHYARD, serial 99436256, filed on 2025-10-10, is pending in classes 9 and 42 for marketing and advertising software; Switchyard falls into class 9 as a downloadable extension and proxy, for a different purpose and different buyers; JBoss SwitchYard, dormant since about 2016, has no registered mark, and `switchyard.org` still redirects to it.
  - "for Keycloak": the Linux Foundation's trademark policy says a mark should not be part of a product or domain name, so "Switchyard for Keycloak" and domains such as `keycloak-switchyard.org` need its approval; fair use covers factual statements such as "an upgrade tool for Keycloak".
  - Hold the domain until the name is cleared; `switchyard.page` was unregistered on 2026-11-27.
- The README states who maintains Switchyard and how mature it is, so readers don't take it for an official part of Keycloak while it is a separate project (`D-157`).
- The licences checked for everything that ships or is published: the NOTICE files of the shaded extension JAR and the proxy image, the redistribution terms of the Red Hat Hardened Images base image, and the fonts and icons of the slides.
- Contributions made with AI assistants checked against the Linux Foundation's generative AI policy, in case Switchyard moves under the CNCF, and the contributor guide saying how contributors disclose them.
- A statement of how fast Switchyard follows a new Keycloak minor, in `SUPPORT.md` or the operations guide's supported versions, since each minor can break the extension and adopters will expect it to follow.

### Supply chain

- Build provenance attestations for each file of a release and a snapshot, and for the container image per architecture, verified with `gh attestation verify`, as `R-REL-6` first asked; respins attest their image too (`D-152`).
- An SBOM of the container image, generated with Syft and attested with the image, besides the licence list of `R-REL-17`.
- The operations guide explains how to verify the attestations, next to the checksums.
- OpenSSF Scorecard as a weekly workflow, with its badge in the README.

### Respins

- A daily check that compares the packages of the current base image with their versions, as Red Hat's catalog lists them, with those under the latest release's image and under the snapshot's image, and respins each image whose packages differ without a maintainer; the snapshot's image keeps the tag `nightly`; a digest that changed with the same packages causes no respin; a failed respin opens an issue or comments on the open one, as nightly failures do (`D-139`, formerly `R-REL-11` of 007).
- The check compares the `amd64` package list, since both architectures come from the same packages, and skips a digest that the catalog does not list yet; the catalog answers slowly and may lag the registry.

### Code and dependency scanning

- CodeQL code scanning for Java and for the workflows.
- Secret scanning with push protection.
- The dependency review action on pull requests, which fails on a new dependency with a known vulnerability.
- Dependabot security alerts and security updates for the Maven dependencies, in addition to the action updates that the 007 plan proposes.

### Security reports

- Private vulnerability reporting through GitHub's security advisories, linked from `SECURITY.md`.

### CI

- GitHub's standard runners cost no minutes for public repositories; while the repository is private, the matrix and the nightly runs count against the account's monthly minutes, and 007 may need to run fewer jobs until then.
- The extended tests run daily instead of weekly, and the test against Keycloak's nightly build runs on a daily schedule instead of only on demand, with an issue on failure as for the other scheduled runs (`D-153`).
- The `arm64` runners for public repositories allow an end-to-end run on `arm64`, which `A-58` skips.

### Community files and repository settings

From a review of what a public project needs besides the code of conduct (`R-DOC-42`):

- `SUPPORT.md`, which GitHub shows when someone opens an issue: questions go to Discussions, the guides to read first, what the maintainers do not support, such as a Keycloak version outside the supported ones, and vulnerabilities to [`SECURITY.md`](../../../SECURITY.md).
- `GOVERNANCE.md`: how decisions are made, through the specifications and their reviews, how a contributor becomes a maintainer, and the path to a sub-project of Keycloak (`D-157`), modelled on Keycloak's governance.
- Rulesets on `main`: the CI checks required before a merge, a check that every commit of a pull request is signed off (DCO), and no force pushes or deletion; the release branches get the same.
- Labels for newcomers, `good first issue` and `help wanted`, and a few area labels, such as `proxy`, `extension` and `docs`, which the issue forms set where they can.
- The repository's description, its topics, such as `keycloak`, `blue-green-deployment` and `zero-downtime`, and a social preview image made from the [logo](../../../docs/logo/README.md).
- The OpenSSF Best Practices badge, next to the Scorecard's, once the project meets its passing criteria.

### Visibility

- Preview users no longer need read access to the repository to download a release (`D-153`).

- Announce Switchyard to the Keycloak community, for example in the Keycloak mailing list and in Discussions; no spec plans this yet.

### Outreach and later documentation

From the walkthroughs of [008](../008-adoption/spec.md):

- A demo kit for a stage: a script that runs the upgrade and the rollback step by step, a probe that keeps a user signed in, refreshes a token every second and counts the errors during each switch, and a step that pulls and builds all images ahead of time for poor conference networks; it shows the supported path and back, and optionally a preview upgrade to Keycloak's nightly build, labelled as not supported; slides as the fallback.
- A short comparison with Keycloak's own rolling update, a blue-green upgrade with a read-only or downtime window, and a multi-site setup, saying when each fits.
- One public roadmap section that the README and the PRFAQ link to, and a public part of the PRFAQ that stands alone, without links into `.spec/`.
- The diagrams exported as SVG for slides, and sample latency numbers from the sandbox's traces.
- For migration consultants, once real migrations give measurements: an estimate of the migration window (clone, `GREEN`'s schema migration, drain, and the time until a rollback can be given up), other moves to a new cluster with its own database, such as a database upgrade, new infrastructure or a switchover between regions with its latency, and short checklists for virtual machines and the Keycloak Operator.
- The user docs published on GitHub Pages, built with Antora from AsciiDoc, which Keycloak's own docs use, so Keycloak contributors know the format; Antora builds a version of the docs from each release branch.
  It converts `docs/` from Markdown to AsciiDoc, renders the Mermaid diagrams through Kroki or with Mermaid's JavaScript in the browser, which the plan chooses, and replaces markdownlint and lychee for the converted files with checks for AsciiDoc; `.spec/` stays Markdown.
  Alternative: MkDocs Material, which keeps the Markdown and its checks, but differs from Keycloak's docs.
- A call in the README, in the operations guide after the checklist's last step, and in each release's notes to share experiences, not only bugs and features: successful setups and migrations, rehearsals that failed, rollbacks, and setups nobody foresaw.
  - The Discussions category "Experience reports" with the form in `.github/DISCUSSION_TEMPLATE/experience-reports.yml`, whose fields apart from the story are optional: Keycloak versions from and to, the Switchyard version, nodes per cluster, rough numbers of users and sessions, the platform and database, custom extensions and user federation, the length of the window, and the outcome; the category exists while the repository is private, so the form is tried before the announcement.
  - Private reports to the maintainers, by email, for those who cannot post under their GitHub account or name their organisation; GitHub has no anonymous posts.
    The maintainers publish from a private report only what the reporter agrees to, without naming them, for example as a summary in the category.
  - Case studies as posts on Keycloak's blog or talks, with the reporter's agreement.
  - Each channel says not to share realm exports, logs with user data or host names, and points to `SECURITY.md` for anything that touches security.
  - No telemetry: Switchyard never reports back by itself.
  - Why: reports show which limitations hurt in practice and feed `.spec/known-limitations.md`, the order of hardening and the persona pages; while the repository is private, the links would have nowhere to point, so 008 leaves it out.
- The entries in `.spec/keycloak-follow-ups.md` rewritten for upstream readers, with impact and reproduction steps and without internal IDs, and follow-ups for the riskiest internals, once the maintainers engage upstream.

## Open questions

None; the first release does not wait for the repository to go public (`D-153`).

## Sources

The review of the 007 plan, which found that attestations need Enterprise Cloud in a private repository (`D-152`) and moved the daily respin here to save CI minutes (`D-139`).
