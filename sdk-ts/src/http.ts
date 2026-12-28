/**
 * Low-level HTTP transport built on the platform `fetch` (Node >=18, Deno,
 * browsers, edge runtimes — no node-only deps). Handles:
 *   - auth header injection (`Authorization: Bearer <apiKey | jwt>`)
 *   - JSON encode/decode + typed error mapping
 *   - response-header timeout via AbortController and opt-in SSE cancellation
 *   - bounded retries with exponential backoff + jitter on 429/5xx/network
 *     (writes: only 429 and connect failures — see UNSAFE_METHODS — unless
 *     idempotent; a chat call carries an Idempotency-Key and so is, and also
 *     retries a 409 `idempotency_key_in_flight`; a stream follows its
 *     request's rule before it opens)
 *   - Server-Sent-Events line parsing for streaming chat
 */

import {
  ForgebenchAPIError,
  ForgebenchConnectionError,
  ForgebenchError,
  ForgebenchStreamError,
  ForgebenchTimeoutError,
  errorFromResponse,
} from "./errors.js";
import { Addresses } from "./planes.js";
import { installTrust } from "./trust.js";
import type { ErrorBody } from "./types.js";
import { VERSION } from "./version.js";

type FetchLike = typeof fetch;

export interface TransportOptions {
  /** Where the app talks: the control plane, or the data plane (default https://api.forgebench.ai). */
  baseUrl?: string;
  /** The control plane, for an app whose `baseUrl` is a data plane. */
  controlUrl?: string;
  /** Bearer token: an API key (`sk_...`) or a control-plane session JWT. */
  token?: string;
  /** Timeout per attempt until response headers arrive (ms, default 60000). */
  timeoutMs?: number;
  /** Max retry attempts for transient failures (default 2 => up to 3 tries). */
  maxRetries?: number;
  /**
   * Extra headers merged into every request. An `Idempotency-Key` here is
   * dropped (with a warning): one key shared by every call would make the
   * second call a replay or a 409. Pass a key per call instead.
   */
  defaultHeaders?: Record<string, string>;
  /** Custom fetch implementation (tests / non-global-fetch runtimes). */
  fetch?: FetchLike;
}

export interface RequestOptions {
  method?: string;
  /** JSON-serializable body. */
  body?: unknown;
  /** Multipart body (audio uploads). Mutually exclusive with `body`; the
   * runtime sets the multipart boundary, so no Content-Type is sent. */
  form?: FormData;
  /** Query parameters; undefined/null values are skipped. */
  query?: Record<
    string,
    string | number | boolean | undefined | null | ReadonlyArray<string | number | boolean>
  >;
  headers?: Record<string, string>;
  /** Per-call response-header timeout override (ms). */
  timeoutMs?: number;
  /** Caller abort signal, composed with the response-header timeout signal. */
  signal?: AbortSignal;
  /**
   * The request has the same effect however often it is sent (trace batches,
   * stored by step id): a write marked idempotent retries like a read. A POST
   * to an {@link IDEMPOTENCY_KEY_PATHS} route is idempotent without this flag.
   */
  idempotent?: boolean;
}

const RETRYABLE_STATUS = new Set([408, 425, 429, 500, 502, 503, 504]);
const USER_AGENT = `forgebench-sdk-ts/${VERSION}`;
/**
 * Writes are retried only when the server cannot have processed them: a 429,
 * or a failure to connect. Never on a 5xx or a dropped connection, unless the
 * write is idempotent: a replay would be a second effect.
 */
const UNSAFE_METHODS = new Set(["POST", "PATCH"]);

/** Request header the control plane deduplicates billed calls by (contract: retry.json `idempotency_key`). */
export const IDEMPOTENCY_KEY_HEADER = "Idempotency-Key";
/**
 * Routes a POST to which carries an Idempotency-Key: one per logical call,
 * the same on each retry. The server claims it before any budget hold or
 * upstream call, so a retry replays the stored response or answers 409, and is
 * never billed twice; the call is therefore retried like an idempotent write.
 */
export const IDEMPOTENCY_KEY_PATHS: ReadonlySet<string> = new Set([
  "/v1/chat/completions",
  "/v1/responses",
  "/v1/messages",
]);

/** Whether a request to `path` gets an Idempotency-Key (and so retries as idempotent). */
export function mintsIdempotencyKey(method: string, path: string): boolean {
  const route = "/" + path.replace(/^\/+/, "").split("?")[0];
  return method.toUpperCase() === "POST" && IDEMPOTENCY_KEY_PATHS.has(route);
}

/** The 409 code a retry may wait out: the first call with this key is still running. */
export const IDEMPOTENCY_KEY_IN_FLIGHT = "idempotency_key_in_flight";

/** Whether a 409 with server code `code` may be retried (contract: retry.json `idempotency_key.retry_cases`). */
export function shouldRetryConflict(code: string | null | undefined): boolean {
  return code === IDEMPOTENCY_KEY_IN_FLIGHT;
}

type RandomUUID = () => string;
let nodeRandomUUID: Promise<RandomUUID | null> | undefined;

/** Node 18 has no global `crypto`: its `node:crypto` module does have randomUUID. */
function loadNodeRandomUUID(): Promise<RandomUUID | null> {
  const proc = (globalThis as { process?: { versions?: { node?: string } } }).process;
  if (!proc?.versions?.node) return Promise.resolve(null);
  // A specifier the bundlers leave alone: this branch only ever runs on Node.
  const specifier = "node:crypto";
  return import(/* webpackIgnore: true */ /* @vite-ignore */ specifier).then(
    (m: { randomUUID?: RandomUUID }) => (typeof m.randomUUID === "function" ? m.randomUUID : null),
    () => null,
  );
}

/** A fresh uuid4: `crypto.randomUUID` (Node 19+, browsers, edge), else `node:crypto` (Node 18). */
async function newIdempotencyKey(): Promise<string> {
  const c = (globalThis as { crypto?: { randomUUID?: RandomUUID } }).crypto;
  if (typeof c?.randomUUID === "function") return c.randomUUID();
  const fromNode = await (nodeRandomUUID ??= loadNodeRandomUUID());
  if (fromNode) return fromNode();
  // Last resort. The key only deduplicates this caller's own retries (the
  // server scopes it per tenant and caller), so it need be unique, not secret.
  return "10000000-1000-4000-8000-100000000000".replace(/[018]/g, (ch) =>
    (Number(ch) ^ ((Math.random() * 16) >> (Number(ch) / 4))).toString(16),
  );
}
const CONNECT_ERROR_CODES = new Set([
  "ECONNREFUSED",
  "ENOTFOUND",
  "EAI_AGAIN",
  "UND_ERR_CONNECT_TIMEOUT",
]);

/** Whether a response with `status` may be retried (contract: packages/sdk-contract/retry.json). */
export function shouldRetryStatus(method: string, status: number, idempotent = false): boolean {
  return UNSAFE_METHODS.has(method.toUpperCase()) && !idempotent
    ? status === 429
    : RETRYABLE_STATUS.has(status);
}

/**
 * Whether a failed attempt may be retried. Reads and idempotent writes retry
 * on any transport failure, including a read timeout; other writes only when
 * the failure happened while connecting.
 */
export function shouldRetryError(method: string, err: unknown, idempotent = false): boolean {
  if (!(err instanceof ForgebenchConnectionError)) return false;
  return !(UNSAFE_METHODS.has(method.toUpperCase()) && !idempotent) || isConnectFailure(err);
}

/** True when `err` (or a cause up the chain) is a connect-phase failure. */
function isConnectFailure(err: unknown): boolean {
  let e: unknown = err;
  for (let i = 0; i < 4 && e && typeof e === "object"; i++) {
    const code = (e as { code?: unknown }).code;
    if (typeof code === "string" && CONNECT_ERROR_CODES.has(code)) return true;
    e = (e as { cause?: unknown }).cause;
  }
  return false;
}
export const DEFAULT_BASE_URL = "https://api.forgebench.ai";
export const DEFAULT_MAX_RETRIES = 2;

export class Transport {
  private readonly addresses: Addresses;
  private readonly token?: string;
  private readonly timeoutMs: number;
  private readonly maxRetries: number;
  private readonly defaultHeaders: Record<string, string>;
  private readonly fetchImpl: FetchLike;

  constructor(opts: TransportOptions) {
    this.token = opts.token;
    this.timeoutMs = opts.timeoutMs ?? 60_000;
    this.maxRetries = opts.maxRetries ?? DEFAULT_MAX_RETRIES;
    this.defaultHeaders = withoutIdempotencyKey(opts.defaultHeaders ?? {});
    const f = opts.fetch ?? globalThis.fetch;
    if (typeof f !== "function") {
      throw new Error(
        "Forgebench: global fetch is not available. Use Node >=18, or pass a `fetch` implementation.",
      );
    }
    if (!opts.fetch) installTrust();
    this.fetchImpl = f.bind(globalThis);
    this.addresses = new Addresses(opts.baseUrl ?? DEFAULT_BASE_URL, opts.controlUrl, this.fetchImpl, this.defaultHeaders);
  }

  private buildUrl(address: string, query?: RequestOptions["query"]): string {
    const url = new URL(address);
    if (query) {
      for (const [k, v] of Object.entries(query)) {
        if (v === undefined || v === null) continue;
        // Arrays repeat the key (`tags=a&tags=b`), never `a,b`.
        if (Array.isArray(v)) for (const item of v) url.searchParams.append(k, String(item));
        else url.searchParams.set(k, String(v));
      }
    }
    return url.toString();
  }

  private headers(extra?: Record<string, string>, hasBody = false): Headers {
    const h = new Headers(this.defaultHeaders);
    h.set("Accept", "application/json");
    h.set("User-Agent", USER_AGENT);
    if (this.token) h.set("Authorization", `Bearer ${this.token}`);
    if (hasBody) h.set("Content-Type", "application/json");
    if (extra) for (const [k, v] of Object.entries(extra)) h.set(k, v);
    return h;
  }

  /** Perform a single fetch with timeout + abort composition. */
  private async fetchOnce(
    url: string,
    init: RequestInit,
    timeoutMs: number,
    callerSignal?: AbortSignal,
  ): Promise<Response> {
    const controller = new AbortController();
    const onAbort = () => controller.abort(callerSignal?.reason);
    if (callerSignal) {
      if (callerSignal.aborted) controller.abort(callerSignal.reason);
      else callerSignal.addEventListener("abort", onAbort, { once: true });
    }
    const timer = setTimeout(() => controller.abort(new Error("timeout")), timeoutMs);
    try {
      return await this.fetchImpl(url, { ...init, redirect: "manual", signal: controller.signal });
    } catch (err) {
      if (controller.signal.aborted && !callerSignal?.aborted) {
        throw new ForgebenchTimeoutError(`Request timed out after ${timeoutMs}ms`, err);
      }
      throw new ForgebenchConnectionError(
        err instanceof Error ? err.message : "Network request failed",
        err,
      );
    } finally {
      clearTimeout(timer);
      if (callerSignal) callerSignal.removeEventListener("abort", onAbort);
    }
  }

  /**
   * Request returning the raw `Response` (non-2xx already mapped to typed
   * errors). For binary bodies and responses whose headers matter, e.g.
   * Speech Synthesis audio and `X-Forgebench-Trace-Id`.
   */
  async requestRaw(path: string, opts: RequestOptions = {}): Promise<Response> {
    return this.send(path, opts, false);
  }

  /** JSON request returning a typed body. Retries transient failures. */
  async request<T>(path: string, opts: RequestOptions = {}): Promise<T> {
    let res: Response;
    let sentTo = "";
    try {
      res = await this.send(path, opts, false, false, (address) => (sentTo = address));
    } catch (err) {
      if (!this.addresses.readsFromControl(opts.method ?? "GET", path, err, sentTo)) throw err;
      try {
        res = await this.send(path, opts, false, true);
      } catch {
        throw err; // the control plane has no copy to give: the plane's answer stands
      }
    }
    if (res.status === 204) return undefined as T;
    const text = await res.text();
    if (!text) return undefined as T;
    try {
      return JSON.parse(text) as T;
    } catch {
      throw new ForgebenchConnectionError(`Failed to parse JSON response from ${path}`);
    }
  }

  /**
   * Streaming request: returns the raw `Response` whose body is an SSE stream.
   * Callers pass the caller signal on to {@link parseSSE}. Before the stream opens it
   * retries like any other request to `path` (a keyed chat stream like an
   * idempotent write); once the response has started nothing is retried.
   */
  async stream(path: string, opts: RequestOptions = {}): Promise<Response> {
    return this.send(path, opts, true);
  }

  private async send(
    path: string,
    opts: RequestOptions,
    streaming: boolean,
    fromControl = false,
    onAddress?: (address: string) => void,
  ): Promise<Response> {
    const method = opts.method ?? (opts.body !== undefined || opts.form !== undefined ? "POST" : "GET");
    const address = await this.addresses.resolve(path, fromControl);
    onAddress?.(address);
    const url = this.buildUrl(address, opts.query);
    const hasJson = opts.body !== undefined && opts.body !== null;
    const headers = this.headers(opts.headers, hasJson);
    if (streaming) headers.set("Accept", "text/event-stream");
    let idempotent = opts.idempotent ?? false;
    let idempotencyKey: string | null = null;
    if (mintsIdempotencyKey(method, path)) {
      // One key per logical call, kept across its retries; the caller's own per-call key wins.
      if (!headers.has(IDEMPOTENCY_KEY_HEADER)) headers.set(IDEMPOTENCY_KEY_HEADER, await newIdempotencyKey());
      idempotencyKey = headers.get(IDEMPOTENCY_KEY_HEADER);
      idempotent = true;
    }
    const init: RequestInit = {
      method,
      headers,
      body: opts.form ?? (hasJson ? JSON.stringify(opts.body) : undefined),
    };
    const timeoutMs = opts.timeoutMs ?? this.timeoutMs;

    let lastErr: unknown;
    for (let attempt = 0; attempt <= this.maxRetries; attempt++) {
      try {
        const res = await this.fetchOnce(url, init, timeoutMs, opts.signal);
        if (res.ok) return res;

        const canRetry = shouldRetryStatus(method, res.status, idempotent) && attempt < this.maxRetries;
        if (canRetry) {
          await sleep(backoffMs(attempt, res.headers.get("retry-after")));
          // Drain the body so the connection can be reused.
          await res.text().catch(() => undefined);
          continue;
        }
        const apiErr = await this.toApiError(res);
        if (
          idempotencyKey !== null && res.status === 409 && shouldRetryConflict(apiErr.code) &&
          attempt < this.maxRetries
        ) {
          // The first call with this key is still running: wait it out, then ask again with the same key.
          await sleep(backoffMs(attempt, res.headers.get("retry-after")));
          continue;
        }
        throw apiErr;
      } catch (err) {
        lastErr = err;
        // A caller abort must never retry; a timeout we raised ourselves may.
        const callerAborted = opts.signal?.aborted === true;
        if (!callerAborted && shouldRetryError(method, err, idempotent) && attempt < this.maxRetries) {
          await sleep(backoffMs(attempt, null));
          continue;
        }
        if (idempotencyKey !== null && err instanceof ForgebenchError) err.idempotencyKey = idempotencyKey;
        throw err;
      }
    }
    // Unreachable in practice; satisfies the type checker.
    throw lastErr instanceof Error ? lastErr : new ForgebenchConnectionError("Request failed");
  }

  private async toApiError(res: Response) {
    const requestId =
      res.headers.get("x-request-id") ?? res.headers.get("x-correlation-id") ?? null;
    // Never followed: it would re-send the body and custom headers elsewhere. Some runtimes hide it as status 0.
    if (res.type === "opaqueredirect" || (res.status >= 300 && res.status < 400)) {
      return new ForgebenchAPIError(res.status, `HTTP ${res.status}: redirect not followed; check baseUrl and controlUrl`, {
        requestId,
      });
    }
    const raw = await res.text().catch(() => "");
    let body: ErrorBody | string | null = raw || null;
    if (raw) {
      try {
        body = JSON.parse(raw) as ErrorBody;
      } catch {
        body = raw;
      }
    }
    return errorFromResponse(res.status, body, requestId);
  }
}

let warnedDefaultKey = false;

/** `headers` without an Idempotency-Key (any case), warning once per process when one was there. */
function withoutIdempotencyKey(headers: Record<string, string>): Record<string, string> {
  const name = IDEMPOTENCY_KEY_HEADER.toLowerCase();
  const kept = Object.fromEntries(Object.entries(headers).filter(([k]) => k.toLowerCase() !== name));
  if (Object.keys(kept).length !== Object.keys(headers).length && !warnedDefaultKey) {
    warnedDefaultKey = true;
    console.warn(
      "forgebench: ignoring the Idempotency-Key in defaultHeaders; every call would share it. " +
        "Each chat call mints its own key; pass one per call in `headers` to choose it.",
    );
  }
  return kept;
}

function sleep(ms: number): Promise<void> {
  return new Promise((r) => setTimeout(r, ms));
}

/**
 * Exponential backoff (0.5s doubling to 8s) with equal jitter (half to full);
 * honors a numeric Retry-After header, capped at 30s. The same numbers as the
 * Python and Java SDKs (packages/sdk-contract/retry.json).
 */
export function backoffMs(attempt: number, retryAfter: string | null): number {
  // Plain non-negative decimal seconds only (retry.json): not "0x10", "1_0", "5d", "1e1".
  const ra = retryAfter?.trim() ?? "";
  if (/^[0-9]+(\.[0-9]+)?$/.test(ra)) return Math.min(Number(ra) * 1000, 30_000);
  const base = Math.min(500 * 2 ** attempt, 8_000);
  return Math.floor(base / 2 + Math.random() * (base / 2));
}

/**
 * Parse a `text/event-stream` Response body into an async iterable of decoded
 * `data:` payloads. Strips SSE framing and stops at the `[DONE]` sentinel.
 * An `event: error` frame throws {@link ForgebenchStreamError}. With
 * `requireTerminal` (agent runs), a stream that ends without `[DONE]` or an
 * `agent.run.completed` event also throws. Runtime-agnostic: uses the WHATWG
 * ReadableStream reader. Caller abort or an early `break` cancels the body.
 */
export async function* parseSSE(
  res: Response,
  opts: { requireTerminal?: boolean; signal?: AbortSignal } = {},
): AsyncGenerator<string, void, void> {
  if (!res.body) throw new ForgebenchConnectionError("Streaming response has no body");
  const reader = res.body.getReader();
  const decoder = new TextDecoder();
  let buffer = "";
  let terminal = false;
  let sawDone = false;
  const callerSignal = opts.signal;
  const signal = callerSignal && typeof AbortSignal.any === "function"
    ? AbortSignal.any([callerSignal])
    : callerSignal;
  let cancellation: Promise<void> | undefined;
  let abortPoll: ReturnType<typeof setInterval> | undefined;
  let notifyAbort: () => void = () => undefined;
  const aborted = new Promise<void>((resolve) => { notifyAbort = resolve; });
  const cancel = () => cancellation ??= reader.cancel(signal?.reason).catch(() => undefined);
  const stopObservingAbort = () => {
    signal?.removeEventListener("abort", onAbort);
    clearInterval(abortPoll);
  };
  const onAbort = () => {
    stopObservingAbort();
    void cancel();
    notifyAbort();
  };
  const throwIfAborted = () => {
    if (signal?.aborted) {
      throw new ForgebenchConnectionError("Streaming request aborted", signal.reason);
    }
  };

  // Returns the data to yield, null to skip, or throws on an error frame.
  const handle = (rawEvent: string): string | null => {
    throwIfAborted();
    const { event, data } = extractEvent(rawEvent);
    if (data === null) return null;
    if (event === "error") throw streamErrorFrom(data);
    if (data === "[DONE]") {
      terminal = sawDone = true;
      return null;
    }
    if (opts.requireTerminal && !terminal && isTerminalEvent(data)) terminal = true;
    return data;
  };

  signal?.addEventListener("abort", onAbort, { once: true });
  // Older runtimes lack dependent signals. An earlier listener can stop the
  // abort event, but it cannot prevent the signal's aborted state changing.
  const legacySignal = signal === callerSignal ? signal : undefined;
  if (legacySignal) {
    abortPoll = setInterval(() => { if (legacySignal.aborted) onAbort(); }, 25);
    if (typeof abortPoll === "object") abortPoll.unref?.();
  }
  try {
    throwIfAborted();
    while (true) {
      const { done, value } = await reader.read().catch((error: unknown) => {
        throwIfAborted();
        throw error;
      });
      throwIfAborted();
      if (done) break;
      buffer += decoder.decode(value, { stream: true });

      let sep: number;
      // SSE events are separated by a blank line. Handle \n\n and \r\n\r\n.
      while ((sep = indexOfEventBoundary(buffer)) !== -1) {
        const rawEvent = buffer.slice(0, sep);
        buffer = buffer.slice(sep).replace(/^(\r?\n)+/, "");
        const data = handle(rawEvent);
        if (data !== null) yield data;
        if (sawDone) return;
      }
    }
    // Flush any trailing event without a terminating blank line.
    const tail = handle(buffer);
    if (tail !== null) yield tail;
    throwIfAborted();
    if (opts.requireTerminal && !terminal) {
      throw new ForgebenchStreamError(
        "stream ended without agent.run.completed or [DONE] (truncated)",
        "stream_truncated",
      );
    }
  } finally {
    try {
      const alreadyAborted = signal?.aborted;
      const cleanup = cancel();
      if (!alreadyAborted) {
        await (signal ? Promise.race([cleanup, aborted]) : cleanup);
        throwIfAborted();
      }
    } finally {
      stopObservingAbort();
      reader.releaseLock();
    }
  }
}

function isTerminalEvent(data: string): boolean {
  try {
    const event: unknown = JSON.parse(data);
    return event !== null && typeof event === "object"
      && "type" in event && event.type === "agent.run.completed";
  } catch {
    return false;
  }
}

function streamErrorFrom(data: string): ForgebenchStreamError {
  try {
    const err = (JSON.parse(data) as { error?: { code?: string; message?: string } }).error;
    return new ForgebenchStreamError(err?.message ?? "stream error", err?.code ?? null);
  } catch {
    return new ForgebenchStreamError(`stream error: ${data.slice(0, 200)}`);
  }
}

function indexOfEventBoundary(buf: string): number {
  const a = buf.indexOf("\n\n");
  const b = buf.indexOf("\r\n\r\n");
  if (a === -1) return b;
  if (b === -1) return a;
  return Math.min(a, b);
}

/** The `event:` name and concatenated `data:` lines of one SSE event; data is null if there are none. */
function extractEvent(rawEvent: string): { event: string | null; data: string | null } {
  const parts: string[] = [];
  let event: string | null = null;
  for (const line of rawEvent.split(/\r?\n/)) {
    if (line.startsWith("data:")) parts.push(line.slice(5).replace(/^ /, ""));
    else if (line.startsWith("event:")) event = line.slice(6).trim();
  }
  return { event, data: parts.length ? parts.join("\n") : null };
}
