/**
 * Chat completions — the governed chokepoint.
 *
 * Every call here flows through the server's single tenant transaction:
 * budget pre-gate (Valkey) -> provider key injection from vault -> gateway
 * call -> one metering_event + one hash-chained audit_log row. The SDK never
 * sends a provider `api_key`/`api_base`; the server strips them anyway.
 */

import type { Transport } from "../http.js";
import { parseSSE } from "../http.js";
import { ForgebenchConnectionError } from "../errors.js";
import { validateTraceId } from "../trace.js";
import { currentTraceScope, type Tracer } from "../tracing/tracer.js";
import type {
  ChatCompletionChunk,
  ChatCompletionRequest,
  PromptRef,
  ChatCompletionResponse,
} from "../types.js";

const CHAT_PATH = "/v1/chat/completions";

/**
 * Request header that nests a governed call under a previous one. Its value
 * is that call's `call_id` (see `ChatCompletionResponse.call_id`).
 */
export const PARENT_CALL_HEADER = "X-Parent-Call";
/** Trace-id response header of the chat routes (audio routes: `AUDIO_TRACE_ID_HEADER`). */
export const TRACE_ID_HEADER = "X-Trace-Id";

/**
 * Request header naming the observation (a tracing step) a governed call was
 * made from; the server nests the call's generation under it. Set by the SDK
 * itself inside `observe` / `startActiveObservation`.
 */
export const PARENT_OBSERVATION_HEADER = "X-Parent-Observation";

export interface ChatCallOptions {
  /** Cancels the request and any open SSE body. */
  signal?: AbortSignal;
  /** Per-call response-header timeout override (ms). */
  timeoutMs?: number;
  /**
   * The `call_id` of the governed call that CAUSED this one — the
   * orchestrating turn whose answer led here, or the previous turn of a tool
   * loop. The server records this call as its child, so the ledger holds the
   * workflow as a tree (cost rolls up to the root, the console draws who
   * called what). Never affects whether the call is allowed or what it costs;
   * omit it and this call is a root.
   */
  parentCallId?: string | null;
  /**
   * Extra headers for this call only. They win over the client's own, so setting
   * `Authorization` here sends THIS call with another credential (a workflow step's key);
   * a stray value silently changes who the call is billed and audited as.
   */
  headers?: Record<string, string>;
}

/**
 * The wire body and headers of a governed call. Inside an observed step the
 * call joins that step's trace as its child: `trace_id` and the trace's user /
 * session are filled in, and the step's id rides `X-Parent-Observation`.
 */
function prepareCall(
  tracer: Tracer | undefined,
  body: ChatCompletionRequest,
  opts: ChatCallOptions,
  stream: boolean,
): { wire: Record<string, unknown>; headers: Record<string, string> | undefined } {
  const scope = tracer ? currentTraceScope(tracer, body.trace_id) : undefined;
  const traced = scope
    ? {
        ...body,
        trace_id: scope.traceId,
        user: body.user ?? scope.userId,
        session_id: body.session_id ?? scope.sessionId,
      }
    : body;
  const headers: Record<string, string> = { ...opts.headers };
  if (opts.parentCallId) headers[PARENT_CALL_HEADER] = opts.parentCallId;
  if (scope) headers[PARENT_OBSERVATION_HEADER] = scope.parentObservationId;
  return { wire: wireBody(traced, stream), headers: Object.keys(headers).length ? headers : undefined };
}

/**
 * A streamed completion: iterate it with `for await`. `traceId` / `callId`
 * are set once the response headers arrive (first iteration) and confirmed by
 * the server's terminal correlation chunk, which is consumed, not yielded.
 */
export type ChatStream = AsyncGenerator<ChatCompletionChunk, void, void> & {
  traceId: string | null;
  callId: string | null;
};

/** Build `prompt:` for `chat.create`: `{ model, prompt: promptRef("claims-summary", { label: "production", variables }) }`. */
export function promptRef(
  id: string,
  opts: { label?: string; version?: number; variables?: Record<string, unknown> } = {},
): PromptRef {
  return { id, variables: opts.variables ?? {}, ...(opts.label !== undefined && { label: opts.label }), ...(opts.version !== undefined && { version: opts.version }) };
}

/** Wire body: validates `trace_id`, folds `dimensions` into `metadata.dimensions`. */
function wireBody(body: ChatCompletionRequest, stream: boolean): Record<string, unknown> {
  validateTraceId(body.trace_id);
  const { dimensions, ...rest } = body;
  const out: Record<string, unknown> = { ...rest, stream };
  if (dimensions) {
    const meta = { ...(body.metadata ?? {}) };
    meta.dimensions = { ...((meta.dimensions as Record<string, string> | undefined) ?? {}), ...dimensions };
    out.metadata = meta;
  }
  return out;
}

function requireMessagesOrPrompt(body: ChatCompletionRequest): void {
  if (!body.prompt && body.messages === undefined) throw new TypeError("chat.create needs messages or a prompt");
}

export class ChatResource {
  constructor(
    private readonly transport: Transport,
    private readonly tracer?: Tracer,
  ) {}

  /**
   * Create a chat completion. Defaults to the offline `mock-gpt` model, which
   * requires no provider key.
   *
   * Sends one `Idempotency-Key` (minted, or yours from `opts.headers`) on
   * every retry of this call, so a retry is never billed twice.
   *
   * @throws BudgetExceededError (402) when the tenant is over budget — raised
   *   before any provider call, so no spend occurs.
   */
  async create(
    body: ChatCompletionRequest,
    opts: ChatCallOptions = {},
  ): Promise<ChatCompletionResponse> {
    requireMessagesOrPrompt(body);
    const { wire, headers } = prepareCall(this.tracer, body, opts, false);
    return this.transport.request<ChatCompletionResponse>(CHAT_PATH, {
      method: "POST",
      body: wire,
      headers,
      signal: opts.signal,
      timeoutMs: opts.timeoutMs,
    });
  }

  /**
   * Create a streaming chat completion. Returns an async iterable of parsed
   * `chat.completion.chunk` objects. Iterate with `for await`.
   *
   * The budget gate still runs first, so a 402 is thrown before the stream
   * opens. Before it opens, a 429, 5xx or transport failure is retried with
   * the call's Idempotency-Key; once events are flowing nothing is retried.
   *
   * @example
   * for await (const chunk of forgebench.chat.stream({ messages })) {
   *   process.stdout.write(chunk.choices[0]?.delta.content ?? "");
   * }
   */
  stream(body: ChatCompletionRequest, opts: ChatCallOptions = {}): ChatStream {
    requireMessagesOrPrompt(body);
    const { wire, headers } = prepareCall(this.tracer, body, opts, true);
    const transport = this.transport;
    async function* run(): AsyncGenerator<ChatCompletionChunk, void, void> {
      const res = await transport.stream(CHAT_PATH, {
        method: "POST",
        body: wire,
        headers,
        signal: opts.signal,
        timeoutMs: opts.timeoutMs,
      });
      s.traceId = res.headers.get(TRACE_ID_HEADER) ?? s.traceId;
      s.callId = res.headers.get("x-call-id") ?? s.callId;
      for await (const data of parseSSE(res, { signal: opts.signal })) {
        let chunk: ChatCompletionChunk;
        try {
          chunk = JSON.parse(data) as ChatCompletionChunk;
        } catch {
          throw new ForgebenchConnectionError(`Malformed SSE chunk: ${data.slice(0, 120)}`);
        }
        if (!chunk.choices?.length && chunk.trace_id !== undefined && chunk.call_id !== undefined) {
          s.traceId = chunk.trace_id;
          s.callId = chunk.call_id;
          continue;
        }
        yield chunk;
      }
    }
    const s = Object.assign(run(), { traceId: null as string | null, callId: null as string | null });
    return s;
  }

  /**
   * Convenience: stream a completion and accumulate it into the full text of
   * the first choice. Useful when you want streaming transport semantics (early
   * budget rejection, lower latency to first byte) but a single final string.
   */
  async streamToText(
    body: ChatCompletionRequest,
    opts: ChatCallOptions & { onToken?: (t: string) => void } = {},
  ): Promise<string> {
    let acc = "";
    for await (const chunk of this.stream(body, opts)) {
      const piece = chunk.choices[0]?.delta.content ?? "";
      if (piece) {
        acc += piece;
        opts.onToken?.(piece);
      }
    }
    return acc;
  }
}
