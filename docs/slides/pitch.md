---
theme: default
favicon: ./switchyard-favicon.svg
title: Upgrade and roll back Keycloak, while your users stay logged in
colorSchema: auto
aspectRatio: 16/9
canvasWidth: 1280
fonts:
  provider: none
  sans: Barlow
  serif: Barlow Condensed
  mono: JetBrains Mono
mdc: true
addons:
  - "@/brand"
layout: cover
deck: Upgrade and roll back Keycloak, while your users stay logged in
---

<SwitchyardLogo class="sy-logo-cover" />

Upgrade and roll back Keycloak, while your users stay logged in

For teams whose Keycloak must not go down

<!--
Introduce yourself.
Switchyard is a community project for Keycloak.
Target time for this deck: 3 minutes.
-->

---
section: The problem
---

# Today, a minor or major Keycloak upgrade means downtime

- During the maintenance window nobody can log in or refresh tokens
- A rollback means restoring a backup, losing everything since

<div class="sy-note">

The new minor or major version migrates the database schema.

So old and new versions cannot run side by side.

</div>

<!--
Ask the audience who has scheduled a maintenance window for a Keycloak upgrade.
If asked about rolling updates: between patch releases, Keycloak's own rolling update may be enough; minor and major versions migrate the schema, so they need a second cluster.

***
**By 0:15**
-->

---
src: ./shared/how-it-works.md
---

---
section: The switch
---

# Switch with one call, and back the same way

- Sessions and refresh tokens survive the switch
- User profiles, credentials, consents and memberships stay in sync
- Realm settings, clients, roles and groups stay frozen during the upgrade
- Applications need no changes
- Upgrades between Keycloak 26.6, 26.7 and 26.8, each tested end-to-end

```bash
curl -X POST -d '{"mode":"GREEN"}' "$CONTROLLER/q/switchyard/cutover"   # switch
curl -X POST -d '{"mode":"BLUE"}'  "$CONTROLLER/q/switchyard/cutover"   # and back
```

<!--
Rollback uses the same mechanism as the forward switch.
The calls are shortened: they go to the controller's regular port, with a token.
Switchyard keeps users and sessions in sync, not the configuration, so the configuration stays frozen: the proxy refuses edits to realm settings, clients, roles, groups, identity providers, organizations and flows, so nobody has to police the freeze.
Supported: upgrades between Keycloak 26.6, 26.7 and 26.8, and between 26.8 patch releases.
A rollback is not a downgrade: it switches back to BLUE, which still runs the old version on its own database.

***
**By 1:30**
-->

---
src: ./shared/timeline.md
---

---
layout: cover
---

<SwitchyardLogo class="sy-logo-end" />

# Try it in the sandbox

<div />

One script starts both clusters, a controller and a proxy: [github.com/ahus1/switchyard-for-keycloak](https://github.com/ahus1/switchyard-for-keycloak#switchyard)

In preview: try it in your test environment and [tell us what breaks](https://github.com/ahus1/switchyard-for-keycloak/blob/main/docs/feedback.md).

<!--
Point to the sandbox guide; if a demo slot follows, switch to the terminal now.
Ask for feedback: what would you need to try Switchyard in your setup?
If asked about availability: several public proxies can serve, but one controller coordinates them; a controller restart loses no change, as the clusters send them again.

***
**By 2:45**, end by 3:00
-->
