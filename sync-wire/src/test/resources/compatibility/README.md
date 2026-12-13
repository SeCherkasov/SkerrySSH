# Synthetic wire compatibility fixtures

`wire.json` contains invented identifiers, placeholder proof/token text and short base64 strings.
It contains no account exports, valid credentials or encrypted user content. The strings are opaque
wire examples, not cryptographic test vectors.

The legacy fixtures intentionally omit optional additions: registration `platform` is null,
login `reactivated` is false, delta `compactedIds` is empty, and summary `serverVersion` is empty.
Team rotation fields default to epoch zero and null envelopes; member activity/device metadata and
activity subjects remain unknown (null). An omitted activity total decodes as zero; current responses
always encode that total, including zero. Summary `lastSeenAt` is nullable but required on the wire.

Account and team records share `RecordDto` and the delta/push DTOs. Their cursor is independent of
the record version. The fixtures include zero and 9007199254740993 (above exact JavaScript-number
integer precision) to detect loss of the Kotlin Long value. JSON comparisons ignore property order
and whitespace while pinning field names, values, explicit nulls and default omission.

`WireCompatibilityTest` uses `Json { ignoreUnknownKeys = true }`, matching the production server
`configureServer` and client `KtorSyncClient.syncClientConfig` settings inspected for this suite.
The fixtures check DTO serialization directly; they do not claim HTTP, crypto, or live old-binary
interoperability coverage. Run `:sync-wire:test -PserverOnly` through the project harness.
