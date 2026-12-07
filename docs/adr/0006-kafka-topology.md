# ADR-0006: Kafka topology: KRaft ×3, RF 3 / min ISR 2, key = bookingId

- **Status:** Accepted
- **Date:** 2026-12-06

## Context
Kafka carries money-related commands and events. The chaos tests (Phase 7) kill a broker mid-saga and must show zero
loss. Local resources are limited.

## Decision
- **Apache Kafka 4.x in KRaft mode** (no ZooKeeper), **3 nodes**, each in combined broker+controller mode locally.
- **Replication factor 3, `min.insync.replicas=2`**, producers use `acks=all` and idempotence (default since Kafka 3.0),
  `unclean.leader.election.enable=false`.
- **Topics created explicitly** by a script; `auto.create.topics.enable=false`.
- **12 partitions** per busy topic. **Key = `bookingId`** for booking/payment topics.
- Consumers: `enable.auto.commit=false` (commit after processing), `isolation.level=read_committed`.

## Rationale
- With RF 3 / min ISR 2, an acknowledged write is on at least 2 brokers. **Losing any one broker loses no
  acknowledged data, and the cluster stays writable.** Losing two makes writes fail rather than accept data that
  exists on only one disk. This is a deliberate consistency-over-availability (CP) choice for money.
- `unclean.leader.election=false`: an out-of-sync replica may never become leader. Otherwise acknowledged messages
  could be silently truncated.
- 12 partitions: maximum consumer parallelism of 12 per group. 12 divides evenly by 1, 2, 3, 4 and 6 consumers, so
  partitions spread evenly as we scale. More partitions add memory, open files and rebalance time for little gain at
  our target (~1k bookings/s ≈ a few thousand msgs/s, well within a handful of partitions' capacity).
- Key = `bookingId`: Kafka guarantees order within a partition, so every message of one booking is processed in
  order. Cross-booking order is irrelevant.

## Alternatives considered
| Option | Why not |
|---|---|
| Single broker | Can't demonstrate broker failure without data loss, which is a core requirement. |
| ZooKeeper mode | Removed in Kafka 4.0. KRaft is simpler (one system) and faster to fail over. |
| Dedicated controllers (3) + brokers (3) | Production best practice (isolates metadata quorum from data load). Six JVMs is too heavy locally; Helm values in Phase 8 use dedicated controllers. |
| `acks=1` | Leader-only ack: losing the leader before replication loses acknowledged data. |

## Consequences
- ➕ Survives one broker loss with zero loss and no downtime; demonstrable in chaos tests.
- ➖ ~3× disk and network for replication; higher produce latency (waits for 2 replicas).
- ➖ Combined mode locally means a broker crash also removes a controller voter (quorum of 3 tolerates 1).
- ➖ Partition count is hard to reduce later and changing it remaps keys, so it was chosen up front.

## How to defend it
> "Three brokers with RF 3 and min ISR 2, producers on acks=all: an acknowledged message lives on at least two
> disks, so killing any one broker loses nothing and keeps us writable. If two die, I'd rather reject writes, and the
> outbox simply waits in Postgres. Keys are bookingIds, so each booking's messages are strictly ordered, which is
> all the saga needs."
