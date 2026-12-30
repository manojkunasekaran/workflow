# Atomic execution claim (first reliability slice)

## Contract

A dispatch is eligible only from PENDING, QUEUED or PAUSED, preserving the
existing WAIT continuation (PAUSED) and approval/form resume (QUEUED) paths.
The engine reads the execution and resolves its pinned definition before the
claim. A missing pinned version still fails without claiming or falling back
to the mutable draft.

The persistence repository uses a Spring Data MongoDB conditional update
matching the execution ID, observed status and explicit eligible status set.
It updates only status, endTime and updatedAt in a single-document atomic
operation. The existing version pin, organization, cursor and execution data
are untouched. Only the worker observing one modified document publishes a
RUNNING event and submits work. A competing claim against the same unchanged
eligible state returns zero and performs no work.

This prevents two engine workers from winning the same state transition,
without introducing a separate lock service or requiring a Mongo transaction.
It is not exactly-once processing and does not ensure the winner completes.

## Remaining reliability gaps

- There is no lease/heartbeat, crash recovery or fencing of a worker that
  loses ownership. A crash after the claim can strand RUNNING.
- Messages contain only execution ID, no generation/resume token. A stale
  delivery can claim a later eligible status after a pause/resume cycle.
  Direct PAUSED claims remain necessary for the existing WAIT implementation;
  delayed messages and human/form state transitions must eventually carry
  distinct durable continuation tokens.
- Admission and broker dispatch remain separate operations. WAIT dispatch
  may race the commit of its pause checkpoint. For these gaps, atomic
  checkpoint/outbox and durable reconciliation are separate follow-up work.
- This is an internal execution transition; it does not add an API endpoint,
  change tenant authorization, authenticate callers or alter secrets.

## Verification

Focused engine tests race two distinct engine instances against an atomic
repository test double, assert one task invocation, cover ineligible states and
a lost PAUSED claim, and retain existing pinned-version and branch/join tests.
The in-process E2E repository test double mirrors the conditional update.
Those tests do not prove the behavior of a real MongoDB deployment; that
requires a live Mongo concurrency and worker-failure integration test.
