# SDK retry contract

One contract for `sdk-py`, `sdk-ts` and `sdk-java`. The machine-readable form is
[`retry.json`](retry.json); each SDK's test suite loads it and runs the same
table of cases, so drift fails CI.

Two more shared fixtures sit beside it, checked the same way by each SDK's
contract-parity test:

- [`errors.json`](errors.json): which public error class each HTTP status maps
  to in each SDK, how error bodies are parsed into a code and message, and how
  `Retry-After` is read.
- [`streaming.json`](streaming.json): how SSE wire chunks are framed into events.

Changing any of the three files means changing all three SDKs in the same pull
request. Each SDK's Nx `test` target lists `packages/sdk-contract/*.json` as an
input, so an edit to any of them reruns all three suites.

| Request | Retry on status | Retry on transport error |
|---|---|---|
| Read (`GET`, `PUT`, `DELETE`) | 408, 425, 429, 500, 502, 503, 504 | connect failure, read timeout, connection reset |
| Idempotent write (trace batches; a `POST` carrying `Idempotency-Key`; marked `idempotent`) | same as a read | same as a read |
| Other write (`POST`, `PATCH` without a key) | 429 only | connect failure only (the server cannot have seen the request) |
| Stream before it opens | as for its request (a keyed chat stream: as a read; another `POST` stream: 429 / connect failure) | as for its request |

- A stream already delivering events is never retried.
- A read timeout on a `POST`/`PATCH` without a key is ambiguous (the server may have processed it), so it is not retried.
- On a keyed call a 409 `idempotency_key_in_flight` (the first call with the key is still running; the server sends `x-should-retry: true`) is retried with the same key after its `Retry-After`. A 409 `idempotency_key_completed` (streamed, or its stored response expired) or `idempotency_key_reused` (another body) is never retried. Any other 409 is never retried. OpenAI's SDKs already retry every 409 by default.
- A 503 `idempotency_unavailable` (the key store is down; nothing was sent) is retried like any 503.
- Bounded by `max_retries` / `maxRetries` (default 2). Backoff is 0.5s doubling to 8s, jittered between half and full. A `Retry-After` in seconds replaces it (capped at 30s); an HTTP-date or invalid value is ignored. All pinned in `retry.json`.
- A caller abort (TS `AbortSignal`) is never retried; a timeout the SDK raised itself follows the table.
- Changing the table means editing `retry.json` and all three SDKs together.

## Idempotency keys

`POST /v1/chat/completions`, `/v1/responses` and `/v1/messages` (`idempotency_key.paths`)
carry an `Idempotency-Key` header (1 to 128 characters). The SDK mints one uuid4 per
logical call, or keeps the caller's own header, and sends the same value on every
retry of that call. The control plane claims the key before any budget hold or
upstream call, so a retry is never billed twice: it replays the stored response
(`Idempotent-Replayed: true`) or answers 409. A refusal, or a failure where
nothing was billed, releases the key, so the retry is served.

A retry after a read timeout usually finds the first call still running and gets
409 `idempotency_key_in_flight` (`Retry-After: 1`); the SDK waits that out and
retries with the same key, within `max_retries`. When the retries run out, the
raised error carries the key (TS `idempotencyKey`, Python `idempotency_key`, Java
`getIdempotencyKey()`) so the caller can retry it later without a second bill.

Only a per-call key counts as the caller's. An `Idempotency-Key` in the client's
default headers is dropped with one warning: every call would share it, so the
second call would be a replay or a 409.

`idempotency_key.retry_cases` pins the keyed outcomes every SDK must reproduce:
5xx, read timeout, 409 in flight (after `Retry-After`) and 503
`idempotency_unavailable` retry; 409 completed and reused do not.

Only the SDKs' own chat calls mint keys today: none of them has a `/v1/responses`
or `/v1/messages` resource yet.
