# Spike: multi-node race

This report answers whether two `BLUE` nodes that change the same user or session at the same time leave `GREEN` with a different state than `BLUE`, and whether the candidate guard of `R-SPK-5` removes those differences (`R-SPK-4`).
Its conclusion becomes a decision in `.spec/decisions.md` after review.

## Setup

- Two `BLUE` nodes on Keycloak 26.8.2 share one PostgreSQL database and form one Infinispan cluster; `GREEN`, also 26.8.2, runs on a clone with its own database (`R-SPK-1`).
- All requests go directly to one of the `BLUE` nodes; the proxy runs in mode `BLUE` and delivers the batches to `GREEN`.
- Each scenario runs concurrently, with both requests released by one latch, and sequentially as a control (`R-SPK-2`).
- After the queue has drained, the spike compares on `BLUE` and `GREEN` the user's representation, its credentials, its online sessions with their clients, and the sessions' start and last access times (`R-SPK-3`).
- Each scenario and variant ran 50 times, once with the guard off and once with it on.

The spike's code was removed in T-46.
Its scenarios run on as `MultiNodeIT` in the Maven profile `extended`, with the guard of `D-38`:

```shell
./mvnw -B install -DskipTests -q
./mvnw -B -o verify -Pextended -pl switchyard-e2e -Dmultinode.runs=50 -Dtest=none -Dsurefire.failIfNoSpecifiedTests=false
```

The report goes to `switchyard-e2e/target/multi-node/report.txt`.

### The clone and JGroups

The first run was invalid: `GREEN` joined `BLUE`'s Infinispan cluster.
The clone carries `BLUE`'s JGroups discovery rows (`JGROUPS_PING`) and the certificate of JGroups' mutual TLS (`SERVER_CONFIG` key `crt_jgroups`), so `GREEN` found `BLUE`'s nodes and was trusted by them.
With the same Keycloak version on both sides, their JGroups versions are compatible, and the three nodes formed one cluster; the regular tests run different versions, and there `GREEN` stayed alone.
The test clone now deletes both before `GREEN` starts, and the spike fails when `GREEN` sees a cluster view with more than one member.
The constitution (`C-14`) and the [operations guide](operations.md) now require the same for real clones, together with network policies that block the cluster traffic between `BLUE` and `GREEN`.

## Results without the guard

| Scenario | Concurrent | Sequential |
|---|---|---|
| Profile update on both nodes | 0/50 | 0/50 |
| Password change on one node, profile update on the other | 50/50 | 0/50 |
| Refresh of one session on both nodes | 0/50 | 0/50 |
| Logout on one node, refresh on the other | 2/50 | 0/50 |

The numbers are the runs with differences; no batch failed in any run.

- Password and profile: `GREEN` keeps the old first name in every concurrent run.
  The password change's transaction reads its snapshot in its prepare hook, before the profile update commits, but its batch reaches the proxy after the profile update's batch, so the older snapshot gets the higher `seqId` and wins.
  The JVM-local user locks (`C-3`, `D-6`) don't help, because the two transactions run on different nodes.
- Logout and refresh: in 2 of 50 runs, the session that `BLUE` removed lives on in `GREEN`.
  The refresh read the session before the logout removed it, and its `SESSION_SYNC` reached the proxy after the `SESSION_LOGOUT`.
  The refresh succeeded on `BLUE` in 3 of the 50 runs; in the other 47 the logout came first and the refresh failed with `invalid_grant`, as it should.
- Profile updates on both nodes and refreshes on both nodes showed no differences; the two writes to the same row or session serialize in the database or the cache, and in these runs the snapshots happened to arrive in commit order.
  The race is still possible for them, as it has the same cause; it was not observed.

## The candidate guard

The prototype sits in `CaptureContext`, behind the system property `switchyard.spike.guard`, and is never enabled outside the spike:

- The prepare hook still takes the JVM-local locks, but reads nothing.
- After the commit, the SPI opens a new transaction, and locks the `USER_ENTITY` rows of the batch's users with `SELECT … FOR UPDATE`, in ID order.
- Under that lock, it reads the snapshots, sends the batch synchronously, and commits, which releases the lock.

So the batches of one user leave the `BLUE` cluster one at a time, and each reads the state that its predecessors' commits left.
A session target whose session is gone at that point is dropped, as before; the logout's own batch removes it.

## Results with the guard

All eight scenario variants showed no differences in 50 of 50 runs each, and no capture failed.
The outcomes on `BLUE` were the same as without the guard: in the logout and refresh scenario, the refresh still succeeded on `BLUE` in 3 of 50 concurrent runs, but these sessions did not live on in `GREEN`.

## Conclusion for Milestone 2b

The race is real and frequent for changes of different fields of one user, and rare but present for a logout racing a refresh.
The candidate guard removed every measured difference, so Milestone 2b should build on it rather than on a sequence or clock stamped by Keycloak and checked by the target.

To adopt it, Milestone 2b needs to:

- Amend `C-3`: the SPI reads the snapshot after the commit, in a transaction of its own that holds the user's row lock while it sends, instead of in the prepare hook of the triggering transaction.
  The post-commit step then touches the database.
- Bound the wait for the row lock by the dispatch timeout, as for the JVM-local locks, and fail open when it expires (`C-5`).
  The prototype waits without a bound.
- Take the lock in a way that works on every database Keycloak supports, for example with JPA's `PESSIMISTIC_WRITE` on the user entity, and not with native SQL.
- Decide what to do for a batch without a stored user row: a removed session without a stored row (`R-SPI-21`) and users that exist only in a user storage provider have no row to lock, and stay unguarded.
- Measure the cost before it ships: every batch, including each token refresh, now runs one more transaction with a row lock, and another node's change to the same user waits until the batch is sent, at most the dispatch timeout.
  The spike did not measure latency or load.
- Keep or drop the JVM-local user locks (`D-6`): with the row lock, they only shorten the wait within one node.

The spike did not run with more than two `BLUE` nodes, against other databases, or with the external Infinispan of `L-14`.
