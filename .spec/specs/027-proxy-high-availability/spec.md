# 027 Proxy high availability

Status: idea, a conversation starter; not reviewed.

## Goal

An operator can run several proxy instances, so that the loss or the restart of one instance neither stops the users nor loses a change.
While Switchyard sleeps, and while it records without a queue, the instances are interchangeable.
In the critical phases, the drain and the recording with a queue, the instances act as one: a single sequencer, a single queue and a single hold.

This lifts `L-4` and the rule that the proxy runs as one instance while Switchyard records (`D-60`, `D-130`, `CA-25`).
The idea is a step beyond [026](../026-durable-replication/spec.md), whose direct route leaves the proxy with no replication in the steady state.

## The idea to discuss

Split the proxy into roles, run from the same binary and chosen by an option, so operators still get one artifact (`D-128`):

- The data plane routes the public traffic by the mode, the login markers and the freeze rules.
  It holds no queue, so any number of instances run behind a load balancer, and operators scale and restart them like any web tier.
- The control plane serves the management API and the status, runs the drain's state machine, and pushes the desired state, such as the mode, the freeze, the canary rules and the route, to every data-plane instance, which confirms the version it applies.
  A command that needs every instance, such as a cutover, waits for every confirmation, as the switch of the route waits for every node (`R-PRX-114`).
- The sequencer takes the replication batches, numbers, queues and delivers them, and tells the data plane which users and sessions still wait for a change, for the hold.
  It is needed only while replication passes through the proxy: during a drain, on the proxy route, and on Keycloak 26.6.

The control plane and the sequencer run as one instance, outside the public traffic path.
Both are singletons, and the drain's state machine decides on the queue's state, so in one process these are calls, not a protocol between instances.
A restart of that instance pauses the commands, while the data plane keeps serving users with the desired state it last received.
With the direct route in a steady mode, nothing passes through the sequencer, so its restart loses no change ([026](../026-durable-replication/spec.md)).

This needs no leader election, and the data-plane instances need no shared volume; only the control plane keeps the state file.
A highly available control plane, with a leader elected among several instances, is a later step, to which the election ideas below apply.

## When the sequencer is lost during a drain

The data plane fails open: it ends the drain early and routes every user to the drained-to cluster, as the operator asked for.
Operators most likely want this, as users keep signing in and the upgrade or the rollback goes on.
What it costs:

- The batches that the sequencer had queued but not delivered are lost in both directions, as on a restart today (`L-4`), and the users and sessions they touched need a resync; a sign-out among them does not hold on the drained-to cluster until then.
- Logins in progress on the drained-from cluster start over.
- Without the hold, a user may reach the drained-to cluster before a change still on its way.
- Nodes that cannot reach the sequencer write outbox entries on Keycloak 26.7 and later (`R-SPI-72`), which the relay sends once a destination answers, and log the resync body on 26.6.

## Questions

- Where is the state that all instances must agree on?
  The mode, the freeze, the canary rules and the readiness of each cluster are small and rarely change; the queue, the `seqId` and the spill are large and change with every batch.
- How does the data plane tell a lost sequencer from a slow one, and how long does it wait before it fails open?
- Could a node also write an outbox entry when the sequencer answers `queued` during a drain, so that a lost queue loses nothing?
  Probably not: the relay sends the entity's state as it reads it later, which can overwrite a newer change that the other cluster made meanwhile and that the sequencer would have ordered, the last-write-wins race of `L-37` and `L-50`.
- How does the control plane's desired state reach every data-plane instance, and what does an instance do that starts while the control plane is down?
  The leading idea is a long poll, as in Kubernetes watches or Consul's blocking queries: each instance asks for the desired state with its instance ID and the version it applies, and the control plane answers at once with a newer version, or holds the request until the version changes or a timeout passes.
  The next request acknowledges what the instance applied, so the control plane knows the instances it saw within the timeout and the version of each, which a switch waits for.
  A failed request is retried with a backoff, which is plain polling, so there is no second path to test; it is plain HTTP through an ordinary Service, needs no permissions on the Kubernetes API, and works the same on Compose and virtual machines.
  It is rejected to push to the instances found through a headless Service, whose DNS answers lag and miss a pod that starts between two lookups, or through EndpointSlices, which need permissions and Kubernetes.
  An instance's readiness depends only on having received a desired state, not on reaching the control plane, so that its loss does not take every instance out of the traffic.
  An instance that cannot reach the control plane during a drain acts on its stale state for a bounded time and then fails open to the drained-to cluster.
- For a highly available control plane, how does the election on the shared volume stay safe?
  It uses atomic file operations (an atomic create or rename) and a heartbeat, never file locks, as they are unreliable on network volumes; the clocks of the nodes and the volume differ, so the lease carries an epoch that the leader increments.
  A first version starts simple, without fencing: that the volume is shared by every instance is a precondition that the operations guide states (ReadWriteMany on Kubernetes), as the proxy cannot tell a volume that is not shared from a single instance.
  Later, each send carries the proxy's instance ID and epoch, and an extension that sees two instances with the same epoch reports it, so the preflight check fails on a volume that is not shared; rejecting an older epoch (fencing) follows after that.
- Could the queue survive the sequencer's loss, beyond failing open?
  The queue and the spill are local to the sequencer; with the direct route the queue is empty in the steady state, but during the drain it holds every change in flight.
  The options are to replicate the queue to a follower, to have the extensions resend what the proxy had not acknowledged, or to accept that the drain fails and starts again.
- For a highly available control plane, how is a split brain prevented, so that two instances never sequence at once?
- What does the extra hop cost the users' requests in the critical phases, and which requests really need the sequencer?
- How does the hold know the changes in flight when a data-plane instance receives the user's request and the sequencer the batch?
- How is the control plane's own restart for a new configuration done, as in [026](../026-durable-replication/spec.md)'s out of scope?
- How are lifecycle events kept during a rolling update, when the new instance starts before the old one stops?
  Today each instance writes its own in-memory timeline to the shared state file, so a start or stop can overwrite the other's entry, and the new instance can mistake the old one's overlap for a crash.
  One idea is to write lifecycle events to a separate file per instance, without rewriting the shared state file for those events, and merge them by timestamp for the status.
  It needs a way to distinguish a running instance from a crashed one with no stop, and a bound on retained files.

## Out of scope

- Instances of different Switchyard versions (`C-2`).
- A third-party data plane, such as Envoy, as an alternative to Switchyard's own proxy: its xDS can push the desired state, and its external processing can run the markers and the hold; a later version may offer it once the roles are split.
- Scaling the sequencer's throughput; the data plane scales with its instances, but the goal is availability.
