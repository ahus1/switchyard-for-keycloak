---
section: The timeline
---

# Prepare at your pace, switch in an instant, roll back for days

<div class="sy-timeline">

1. **Wake** Switchyard records every change on BLUE _seconds_
2. **Clone** GREEN upgrades a copy to the new Keycloak _minutes to hours_
3. **Verify** Check GREEN, then decide to switch _your call_
4. **Switch** Traffic moves to GREEN _an instant_
5. **Watch** Roll back any time until the final go _hours to days_
6. **Sleep** Switchyard stops recording, BLUE retires _seconds_

</div>

<div class="sy-note">

Users keep working; the proxy refuses configuration edits until sleep.\
A no-go at any step means: back to BLUE, start over.

</div>

<!--
About 45 seconds.
Wake Switchyard before the clone, so GREEN catches up from the queue with what the copy misses.
The queue bridges a clone and an upgrade that take minutes to hours: by default about 2 hours at 10 logins and 100 refreshes per second, spilling to encrypted files on the proxy's disk.
A no-go stops GREEN, and users never notice; try again with the next clone.
The switch moves new traffic at once; for a minute by default, logins that started on BLUE finish there, and users do not notice.
Keep the rollback until the new version has seen a full cycle of your traffic, such as the month-end runs; a rollback is as safe on the last day as on the first.
A no-go rolls back to BLUE, and you can start over with a new clone; the final go is the point of no return, as BLUE then retires.
Users stay logged in and can change passwords and profiles.
From wake to sleep, the proxy refuses edits to realm settings, clients, roles, identity providers, groups, organizations and flows, so nobody has to police the freeze; Switchyard syncs users and sessions, not the configuration.
-->
