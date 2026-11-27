---
section: How it works
clicks: 1
---

# Switchyard: two clusters, one proxy, kept in sync

<HowItWorks />

<!--
About 45 seconds.
Each cluster has its own database. The extension reports logins, refreshes and logouts; the proxy replays them on the other cluster moments later, in both directions.
The extension is a Keycloak provider that each node of both clusters loads.
GREEN starts on a clone, a copy of BLUE's database, and catches up from the queue.
Click for the switch: the traffic goes to GREEN, and GREEN's changes flow back to BLUE the same way, so a rollback keeps them.
-->
