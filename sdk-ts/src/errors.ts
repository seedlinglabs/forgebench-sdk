/**
 * Typed error hierarchy. Every non-2xx HTTP response is mapped to a subclass of
 * {@link ForgebenchAPIError} so callers can branch on the failure mode — most
 * importantly {@link BudgetExceededError} (HTTP 402), which the governed
 * chokepoint raises BEFORE any provider call when a tenant is over budget.
 */

import type { ErrorBody, TokenCapLevel } from "./types.js";

/** Base class for all SDK-raised errors. */
export class ForgebenchError extends Error {
  /**
   * The `Idempotency-Key` the failed call sent (a chat call), else null. A retry
   * you make yourself should send it again (`headers: {"Idempotency-Key": key}`),
   * so the control plane replays or refuses it instead of billing it twice.
   */
  idempotencyKey: string | null = null;
  constructor(message: string) {
    super(message);
    this.name = new.target.name;
    // Restore prototype chain when targeting older runtimes / transpilers.
    Object.setPrototypeOf(this, new.target.prototype);
  }
}

/** Raised when a request fails before/without an HTTP response (network, DNS, abort). */
export class ForgebenchConnectionError extends ForgebenchError {
  readonly cause?: unknown;
  constructor(message: string, cause?: unknown) {
    super(message);
    this.cause = cause;
  }
}

/**
 * Raised when a stream fails after it opened: an SSE `event: error` frame, or a
 * stream that ended without `agent.run.completed` / `[DONE]` (code `stream_truncated`).
 */
export class ForgebenchStreamError extends ForgebenchError {
  readonly code: string | null;
  constructor(message: string, code: string | null = null) {
    super(message);
    this.code = code;
  }
}

/** Raised when a request exceeds the configured timeout. */
export class ForgebenchTimeoutError extends ForgebenchConnectionError {}

/** Raised for any non-2xx HTTP response from the control plane. */
export class ForgebenchAPIError extends ForgebenchError {
  readonly status: number;
  /** Server-provided machine code, when present (`ErrorResponse.code`). */
  readonly code: string | null;
  /** Best-effort parsed response body. */
  readonly body: ErrorBody | string | null;
  /** Selected response headers (e.g. request-id) for support escalation. */
  readonly requestId: string | null;

  constructor(
    status: number,
    message: string,
    opts: { code?: string | null; body?: ErrorBody | string | null; requestId?: string | null } = {},
  ) {
    super(message);
    this.status = status;
    this.code = opts.code ?? null;
    this.body = opts.body ?? null;
    this.requestId = opts.requestId ?? null;
  }
}

/** 400. */
export class BadRequestError extends ForgebenchAPIError {}
/** 401. Bad/missing/expired credentials. */
export class AuthenticationError extends ForgebenchAPIError {}
/** 403. Authenticated but lacks the required role/scope (RBAC). */
export class PermissionDeniedError extends ForgebenchAPIError {}
/**
 * 403 `workspace_on_data_plane`: the control plane refused data for a workspace with its own data plane. Point
 * `baseUrl` at {@link dataPlaneOrigin}; the SDK never resends the call there itself.
 */
export class WorkspaceOnDataPlaneError extends PermissionDeniedError {
  /** The data plane's address, or null if the control plane has none to give. */
  get dataPlaneOrigin(): string | null {
    const body = (this.body && typeof this.body === "object" ? this.body : {}) as Record<string, unknown>;
    for (const where of [body.detail, body.error, body]) {
      const origin = (where as { data_plane_origin?: unknown } | null | undefined)?.data_plane_origin;
      if (typeof origin === "string") return origin;
    }
    return null;
  }
}
/** `controlUrl` was given without `baseUrl`, so model calls would go to the hosted default. */
export class BaseUrlRequiredError extends ForgebenchError {}
/** A control-plane method was called on a data plane without `controlUrl`. The call was not sent. */
export class ControlUrlRequiredError extends ForgebenchError {}
/**
 * A method that a workspace with a data plane does not have: a pinned run or a one-answer agent run, and agent runs or
 * tasks while its deployment does not list them. Those may need to be turned on there, and the app restarted
 * afterwards. The call was not sent.
 */
export class FeatureNotOnDataPlaneError extends ForgebenchError {
  readonly code = "feature_not_on_data_plane";
}
/** 404. */
export class NotFoundError extends ForgebenchAPIError {}
/** 409. */
export class ConflictError extends ForgebenchAPIError {}
/**
 * 402. The tenant is over its budget. The governed chokepoint returns this
 * BEFORE making any provider call, so no spend occurs on a rejected request.
 */
export class BudgetExceededError extends ForgebenchAPIError {}

/**
 * 402 `token_cap_exceeded`. A token cap (tenant, model, agent or API key; monthly
 * or daily) would be exceeded by this call. A {@link BudgetExceededError} subclass,
 * so existing 402 handlers keep catching it; branch on this class (or `level`) to
 * tell a token cap from a spend cap. Raised before any provider call.
 */
export class TokenCapExceededError extends BudgetExceededError {
  private field(name: string): unknown {
    const b = this.body;
    const d = b && typeof b === "object" ? (b.detail as Record<string, unknown> | undefined) : undefined;
    return d && typeof d === "object" ? d[name] : undefined;
  }
  /** Which scope's cap fired. */
  get level(): TokenCapLevel | null {
    return (this.field("level") as TokenCapLevel | undefined) ?? null;
  }
  /** `"monthly"` or `"daily"`. */
  get period(): "monthly" | "daily" | null {
    return (this.field("period") as "monthly" | "daily" | undefined) ?? null;
  }
  /** The model / agent id / key id the cap belongs to; null for the tenant cap. */
  get scopeId(): string | null {
    return (this.field("scope_id") as string | null | undefined) ?? null;
  }
  get limitTokens(): number | null {
    return (this.field("limit_tokens") as number | undefined) ?? null;
  }
  get usedTokens(): number | null {
    return (this.field("used_tokens") as number | undefined) ?? null;
  }
  get attemptedTokens(): number | null {
    return (this.field("attempted_tokens") as number | undefined) ?? null;
  }
}
/** 422. Request body failed server-side validation. */
export class UnprocessableEntityError extends ForgebenchAPIError {}
/** 429. */
export class RateLimitError extends ForgebenchAPIError {}
/** 5xx. */
export class InternalServerError extends ForgebenchAPIError {}

/** Map an HTTP status + parsed body into the most specific error subclass. */
export function errorFromResponse(
  status: number,
  body: ErrorBody | string | null,
  requestId: string | null,
): ForgebenchAPIError {
  // Two response shapes reach this code: the generic ErrorResponse
  // ({detail: string, code: string | null}) and a structured error body,
  // where FastAPI nests the raise's `detail=` dict under "detail" rather than
  // hoisting its "code" key to the top level ({detail: {message, code}}).
  let nestedDetail =
    body && typeof body === "object" && body.detail && typeof body.detail === "object"
      ? (body.detail as Record<string, unknown>)
      : null;
  // OpenAI-style envelope on the compatible audio routes:
  // {error: {code, message}} or {error: "model_not_allowed"}.
  if (!nestedDetail && body && typeof body === "object" && body.detail === undefined && body.error) {
    nestedDetail =
      typeof body.error === "string"
        ? { code: body.error, message: body.error }
        : (body.error as Record<string, unknown>);
  }
  const detail =
    typeof body === "string"
      ? body
      : nestedDetail
        ? typeof nestedDetail.message === "string"
          ? nestedDetail.message
          : undefined
        : body && typeof body.detail === "string"
          ? body.detail
          : undefined;
  const code = nestedDetail
    ? typeof nestedDetail.code === "string"
      ? nestedDetail.code
      : typeof nestedDetail.error === "string"
        ? nestedDetail.error
        : null
    : typeof body === "object" && body && typeof body.code === "string"
      ? body.code
      : null;
  const message = detail ? `HTTP ${status}: ${detail}` : `HTTP ${status}`;
  const opts = { code, body, requestId };

  switch (status) {
    case 400:
      return new BadRequestError(status, message, opts);
    case 401:
      return new AuthenticationError(status, message, opts);
    case 402:
      return code === "token_cap_exceeded"
        ? new TokenCapExceededError(status, message, opts)
        : new BudgetExceededError(status, message, opts);
    case 403:
      return code === "workspace_on_data_plane"
        ? new WorkspaceOnDataPlaneError(status, message, opts)
        : new PermissionDeniedError(status, message, opts);
    case 404:
      return new NotFoundError(status, message, opts);
    case 409:
      return new ConflictError(status, message, opts);
    case 422:
      return new UnprocessableEntityError(status, message, opts);
    case 429:
      return new RateLimitError(status, message, opts);
    default:
      if (status >= 500) return new InternalServerError(status, message, opts);
      return new ForgebenchAPIError(status, message, opts);
  }
}
