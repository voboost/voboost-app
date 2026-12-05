# App logging specification

## Purpose

Define the bounded, retry-safe handoff of `ru.voboost` diagnostics to the daemon-owned canonical log.

## Requirements

### Requirement: The app emits only closed-level bounded batches

The app SHALL accept only `debug`, `info`, and `error`. It SHALL redact secrets and bound every record before admission. It SHALL close a batch after an `error`, 250 ms, 64 records, or 256 KiB, whichever happens first, and atomically persist it as `batch-<128-bit-id>.json` before transmission.

#### Scenario: A batch reaches a boundary

- **WHEN** any batch record, byte, time, or error boundary is reached
- **THEN** the app closes the batch without admitting a record beyond that boundary

#### Scenario: A producer message contains a known secret form

- **WHEN** a message contains a token, password, cookie, secret, or authorization bearer value
- **THEN** the app replaces the secret value before the record enters persistent diagnostic storage

# Gate: ./gradlew testUnit --tests 'ru.voboost.AppLogBatchTest.exactRecordAndTimeLimitsCloseBatch'

Gate contract: Maps: Requirement `The app emits only closed-level bounded batches`; Scenario `A batch reaches a boundary`. Preconditions: The host fixture submits exact record, byte, time, and error boundaries. Observable result: The batch closes at each boundary without accepting the next record. Evidence boundary: Host batching policy only; Android scheduling and daemon delivery remain separate evidence.

# Gate: ./gradlew testUnit --tests 'ru.voboost.LoggerTest.secretsAreRedactedBeforePersistence'

Gate contract: Maps: Requirement `The app emits only closed-level bounded batches`; Scenario `A producer message contains a known secret form`. Preconditions: The host fixture submits one message containing each closed known secret form. Observable result: Persisted diagnostic bytes contain redaction markers and none of the supplied values. Evidence boundary: Host logger serialization only; producer coverage on a physical vehicle remains a separate review and device gate.

### Requirement: App batches are acknowledged idempotently

The app SHALL send a persisted batch through the fixed daemon socket after a bounded connect and kernel root-peer check, configure read timeout only after connect, and complete the framed write/ACK exchange within a three-second deadline. It SHALL durably mark the head before attempting transmission and retry it first with the same ID and bytes after a timeout, reconnect, or restart. It SHALL remove the marked batch on an ACK carrying the exact batch ID. Existing `batch-<id>.json` files SHALL be read as persisted. The app SHALL NOT accept an ACK for a different ID; a persistently mismatching batch SHALL be moved into a bounded quarantine so later batches stay deliverable, and the quarantine itself SHALL be bounded and remove its oldest entries. Spool enumeration, read, rename, and removal SHALL remain relative to a retained private-directory authority, accept only app-owned `0600` single-link regular files, and reject a symlink, hard link, changed inode, or replacement path without reading or deleting its target.

#### Scenario: Delivery is interrupted after daemon persistence

- **WHEN** the app retries a batch whose first ACK was lost and the spool had to discard queued data meanwhile
- **THEN** the app retries the same ID and wire bytes first and drains the remaining backlog after acknowledgment

#### Scenario: The daemon acknowledges a different batch ID

- **WHEN** the daemon acknowledges a different batch ID
- **THEN** the batch is quarantined and the app can deliver later batches

#### Scenario: A spool batch pathname is substituted

- **WHEN** a spool batch name is a symlink, hard link, or changes identity during read, ACK, rename, or removal
- **THEN** the app rejects the batch without following the path or deleting the substituted target

# Gate: ./gradlew testUnit --tests 'ru.voboost.AppLogBatchTest.lostAckOfLegacyBatchSurvivesConcurrentOverflowAndRestart'

Gate contract: Maps: Requirement `App batches are acknowledged idempotently`; Scenario `Delivery is interrupted after daemon persistence`. Preconditions: A host sender records a legacy batch and loses its ACK while a producer writes another batch under pressure. Observable result: A reopened spool sends the original bytes and ID before transmitting a later batch, and both are removed on matching ACKs. Evidence boundary: Host filesystem and spool behavior with a sender double; daemon persistence and Android peer credentials remain separate evidence.

# Gate: ./gradlew testUnit --tests 'ru.voboost.AppLogBatchTest.ackQuarantinesMismatchInsteadOfBlockingDelivery'

Gate contract: Maps: Requirement `App batches are acknowledged idempotently`; Scenario `The daemon acknowledges a different batch ID`. Preconditions: The daemon ACKs a different batch ID for one persisted batch. Observable result: The mismatched batch is quarantined and never replayed. Evidence boundary: Host sender and spool behavior only; daemon persistence and Android peer credentials remain separate evidence.

# Gate: ./gradlew testUnit --tests 'ru.voboost.AppLogBatchTest.overdueQuarantineKeepsLaterBatchesDeliverable'

Gate contract: Maps: Requirement `App batches are acknowledged idempotently`; Scenario `The daemon acknowledges a different batch ID`. Preconditions: The host sender refuses the first batch and acknowledges the next one. Observable result: The first batch is quarantined and delivery of the next batch completes. Evidence boundary: Host spool behavior only; real socket exchange remains separate evidence.

# Gate: ./gradlew testUnit --tests 'ru.voboost.AppLogBatchTest.spoolRejectsSymlinkAndHardlinkWithoutTouchingVictim'

Gate contract: Maps: Requirement `App batches are acknowledged idempotently`; Scenario `A spool batch pathname is substituted`. Preconditions: The host fixture places symlink and hard-link batch names beside one victim file in an app-private-mode directory. Observable result: Delivery rejects both names, preserves victim bytes, and never invokes the sender. Evidence boundary: Host retained-directory implementation; Android kernel and app UID enforcement remain device evidence.

### Requirement: The app spool remains bounded

The app’s pending spool SHALL not exceed 2 MiB. Overflow SHALL discard whole queued batches, oldest first among batches of the same maximum record severity. A queued batch containing an `error` has higher priority than an `info` or `debug` batch. The marked retry head SHALL be protected from pressure. Error loss SHALL produce one pending, nonrecursive `error` loss notice when it fits alongside the protected retry head.

#### Scenario: A mixed error batch competes with a debug batch

- **WHEN** the app cannot fit both a batch containing `debug` and `error` records and a batch containing only `debug`
- **THEN** the debug-only batch is discarded and the mixed batch is delivered intact

#### Scenario: Only error records remain during overflow

- **WHEN** admitting another error batch would exceed the quota and only error batches are eligible to discard
- **THEN** the oldest eligible error batch is removed and one bounded loss record is admitted without recursively producing another loss record

# Gate: ./gradlew testUnit --tests 'ru.voboost.AppLogBatchTest.overflowPreservesTheWholeBatchThatContainsAnError'

Gate contract: Maps: Requirement `The app spool remains bounded`; Scenario `A mixed error batch competes with a debug batch`. Preconditions: A reduced spool is offered a mixed error batch and a debug-only batch that together exceed the quota. Observable result: The mixed batch is sent intact and the debug-only batch is discarded. Evidence boundary: Host spool policy only; Android filesystem durability remains platform evidence.

# Gate: ./gradlew testUnit --tests 'ru.voboost.AppLogBatchTest.errorOnlyOverflowCreatesOneNonrecursiveLossRecord'

Gate contract: Maps: Requirement `The app spool remains bounded`; Scenario `Only error records remain during overflow`. Preconditions: The host fixture fills a reduced spool with error-only batches and continues admission after reopening it. Observable result: The oldest error batches are discarded, one loss notice is retained, and the pending bytes stay within the quota. Evidence boundary: Host spool policy only; Android filesystem durability remains platform evidence.

### Requirement: Android log connection precedes socket options

The sender SHALL create/connect the Android LocalSocket before configuring read timeout and SHALL send no bytes before confirming root peer credentials.

#### Scenario: SDK28 socket receives a batch

- **WHEN** a successful root-peer socket is connected and returns the exact framed batch ACK
- **THEN** timeout configuration follows connect and the wire contains one length prefix plus the exact batch bytes

# Gate: ./gradlew testUnit --tests ru.voboost.ReviewAndroidLogSocketTest.sdk28LogSocketConnectsBeforeOptionsAndTransfersExactBatch

Gate contract: Maps: Requirement `Android log connection precedes socket options`; Scenario `SDK28 socket receives a batch`. Preconditions: The production factory runs on a SDK28 Robolectric socket mock that rejects options before connect and supplies a root peer and exact ACK. Observable result: The sender returns the ACK, configures options only after connection and emits the exact frame. Evidence boundary: Production adapter call order and framing only; actual Android kernel IO remains device evidence.
