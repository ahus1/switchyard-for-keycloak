---
section: How it works
---

# Switchyard: two clusters, one proxy, kept in sync

```mermaid
flowchart LR
    users["Browsers and<br/>applications"] --> proxy
    subgraph proxy["Switchyard proxy"]
        queue[("Queues")]
    end
    subgraph blue["BLUE: current version"]
        blueNodes["Keycloak<br/>with the extension"]
    end
    subgraph green["GREEN: new version, on a clone"]
        greenNodes["Keycloak<br/>with the extension"]
    end
    proxy -- "traffic" --> blueNodes
    proxy -. "after the switch" .-> greenNodes
    blueNodes <-- "changes" --> queue
    queue <-- "changes" --> greenNodes
    class blue blue
    class green green
```

<!--
About 45 seconds.
Each cluster has its own database. The extension reports logins, refreshes and logouts; the proxy replays them on the other cluster moments later, in both directions.
The extension is a Keycloak provider that each node of both clusters loads.
GREEN starts on a clone, a copy of BLUE's database, and catches up from the queue.
After the switch, GREEN's changes flow back to BLUE the same way, so a rollback keeps them.
-->
