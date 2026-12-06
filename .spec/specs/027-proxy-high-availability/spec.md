# 027 Proxy high availability

Status: idea, a conversation starter; not reviewed.

## Goal

An operator can run several proxy instances, so that the loss or the restart of one instance neither stops the users nor loses a change.
While Switchyard sleeps, and while it records without a queue, the instances are interchangeable.
In the critical phases, the drain and the recording with a queue, the instances act as one: a single sequencer, a single queue and a single hold.

This lifts `L-4` and the rule that the proxy runs as one instance while Switchyard records (`D-60`, `D-130`, `CA-25`).
The idea is a step beyond [026](../026-durable-replication/spec.md), whose direct route leaves the proxy with no replication in the steady state.

## The idea to discuss

Elect a leader among the instances.
Commands, such as a change of the mode, the cutover and the resync, run only on the leader; a follower forwards them.
In the critical phases, a follower forwards the requests that need the order, the replication batches and the users' traffic that the hold covers, to the leader first, which sequences them.
Outside the critical phases every instance answers on its own.

The instances already share a volume.
They write their status as files there, the leader is the one that started first, and a random ID is the tie breaker; one instance alone is the same case with one candidate, so the code needs no separate single-instance path.
The leader's loss during the drain is tackled later.

## Questions

- Where is the state that all instances must agree on?
  The mode, the freeze, the canary rules and the readiness of each cluster are small and rarely change; the queue, the `seqId` and the spill are large and change with every batch.
- How does the election on the shared volume stay safe?
  It uses atomic file operations (an atomic create or rename) and a heartbeat, never file locks, as they are unreliable on network volumes; the clocks of the nodes and the volume differ, so the lease carries an epoch that the leader increments.
  A first version starts simple, without fencing: that the volume is shared by every instance is a precondition that the operations guide states (ReadWriteMany on Kubernetes), as the proxy cannot tell a volume that is not shared from a single instance.
  Later, each send carries the proxy's instance ID and epoch, and an extension that sees two instances with the same epoch reports it, so the preflight check fails on a volume that is not shared; rejecting an older epoch (fencing) follows after that.
- What does a leader's loss cost?
  The queue and the spill of the old leader are local; with the direct route and its markers the queue is empty in the steady state, but during the drain it holds every change in flight.
  The options are to replicate the queue to a follower, to have the extensions resend what the proxy had not acknowledged, or to accept that the drain fails and starts again.
- How is a split brain prevented, so that two instances never sequence at once?
- What does the extra hop cost the users' requests in the critical phases, and which requests really need the leader?
- How does the hold know the changes in flight when a follower receives the user's request and the leader the batch?
- How is the leader's own restart for a new configuration done, as in [026](../026-durable-replication/spec.md)'s out of scope?
- How are lifecycle events kept during a rolling update, when the new instance starts before the old one stops?
  Today each instance writes its own in-memory timeline to the shared state file, so a start or stop can overwrite the other's entry, and the new instance can mistake the old one's overlap for a crash.
  One idea is to write lifecycle events to a separate file per instance, without rewriting the shared state file for those events, and merge them by timestamp for the status.
  It needs a way to distinguish a running instance from a crashed one with no stop, and a bound on retained files.

## Out of scope

- Instances of different Switchyard versions (`C-2`).
- Scaling the proxy's throughput; the goal is availability.
