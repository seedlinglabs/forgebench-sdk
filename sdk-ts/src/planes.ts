/**
 * Which of an app's two addresses a request goes to (FB-2193).
 *
 * `baseUrl` is where the app talks: the data plane, for a workspace that has one. `controlUrl` is the control
 * plane, for the methods only it serves. The patterns mirror the server's route list
 * (packages/route-contract/routes.json); tests check every method against it.
 *
 * The SDK asks `baseUrl` whether it is a data plane (`GET /health`, no key) only when the answer changes what
 * happens: before a control-plane, runs or task method, never for a model call. It asks only an address that can be
 * a plane: a plane's address is https (the control plane accepts no other, bar loopback in development), and the
 * hosted address is not one.
 *
 * The same answer lists the plane's features. A plane that lists `agent_tasks` is sent tasks, and one that lists
 * `agent_runs` is sent runs; any other is not.
 */

import {
  BaseUrlRequiredError,
  ControlUrlRequiredError,
  FeatureNotOnDataPlaneError,
  NotFoundError,
  PermissionDeniedError,
} from "./errors.js";

const HOSTED_HOST = "api.forgebench.ai";
// Agent runs and tasks: their prompts and results must not go to the control plane from a plane workspace.
const NOT_ON_PLANE = /^\/v1\/(runs|agents\/[^/]+\/(run|tasks))(\/|$)/;
// Reading one run or task the control plane already holds. The request carries only its id, so it goes there.
const HELD = /^\/v1\/(runs\/(?!pinned$)[^/]+|agents\/(?!me\/)[^/]+\/tasks\/[^/]+)$/;
const TASK = /^\/v1\/agents\/[^/]+\/tasks(\/|$)/;
// A run to create or read. A pinned run and the one-answer agent run (/v1/agents/{id}/run) have no side on a plane.
const RUN = /^\/v1\/runs(\/(?!pinned$)[^/]+)?$/;
const CONTROL = /^\/v1\/(agents|auth\/keys|keys|deployments|audit|metering|environments|workflows|skills|voice)(\/|$)/;
const CHECK_TIMEOUT_MS = 5_000;
/** How long after a refused or unreadable answer (no 429, no 5xx, no 200 with a JSON object) it is asked again. */
const ASK_AGAIN_MS = 60_000;
const HOSTED_URL = /^https:\/\/api\.forgebench\.ai(:443)?\/*$/i;
let warnedHostedDefault = false;

/** A non-empty environment variable, where `process.env` exists. */
export function envVar(name: string): string | undefined {
  return (globalThis as { process?: { env?: Record<string, string | undefined> } }).process?.env?.[name] || undefined;
}

/**
 * A control address with no base address would send prompts and the key to the hosted default. Refused, except for
 * the hosted address itself exported in the environment, which our docs tell people to do.
 */
export function requireBaseUrl(baseUrl: string | undefined, controlUrl: string | undefined): void {
  const control = controlUrl || envVar("FORGEBENCH_CONTROL_URL");
  if (baseUrl || !control) return;
  if (controlUrl || !HOSTED_URL.test(control)) {
    throw new BaseUrlRequiredError(
      "A control-plane address is set without a base address, so model calls would go to the hosted default. " +
        "Set baseUrl (or FORGEBENCH_BASE_URL) to your data plane, or to https://api.forgebench.ai if you have none; " +
        "nothing was sent",
    );
  }
  if (!warnedHostedDefault) {
    warnedHostedDefault = true;
    console.warn(
      "forgebench: FORGEBENCH_CONTROL_URL is set and FORGEBENCH_BASE_URL is not, so model calls go to " +
        "https://api.forgebench.ai. With a data plane, set FORGEBENCH_BASE_URL to it.",
    );
  }
}

export class Addresses {
  private readonly baseUrl: string;
  private readonly controlUrl?: string;
  /** Whether `baseUrl` is a data plane; undefined until it has answered. */
  private plane?: boolean;
  /** Whether that plane lists `agent_tasks`, and `agent_runs`. */
  private agentTasks = false;
  private agentRuns = false;
  private askAfter = 0; // Date.now()

  constructor(
    baseUrl: string,
    controlUrl: string | undefined,
    private readonly fetchImpl: typeof fetch,
    private readonly headers: Record<string, string> = {},
  ) {
    this.baseUrl = baseUrl.replace(/\/+$/, "");
    this.controlUrl = controlUrl?.replace(/\/+$/, "");
    // Read by pattern, so a relative or unparsable baseUrl still fails where it always did.
    const host = /^https:\/\/([^/:?#]+)/i.exec(this.baseUrl)?.[1]?.toLowerCase();
    if (!host || host === HOSTED_HOST || this.controlUrl === this.baseUrl) this.plane = false;
  }

  /**
   * The full URL (before any query) for `path`; throws, sending nothing, when a plane cannot serve it. A call whose
   * address gave no answer goes to `baseUrl`.
   * `fromControl`: the plane does not hold this run or task, so it is read from the control plane.
   */
  async resolve(path: string, fromControl = false): Promise<string> {
    const route = path.startsWith("/") ? path : `/${path}`;
    // A plane that lists the feature is asked for a run or task, a read included, so these ask what the address is first.
    const feature = !fromControl && (TASK.test(route) || RUN.test(route));
    const answer = feature ? await this.isPlane() : undefined;
    if (answer && this.listed(route)) return this.baseUrl + route;
    const held = HELD.test(route);
    const notOnPlane = !held && NOT_ON_PLANE.test(route);
    const control = held || (!notOnPlane && CONTROL.test(route));
    // Which side holds a run or task depends on the address: while that is unknown, the read stays off the control plane.
    const unknown = feature && held && answer === undefined;
    if (control && this.controlUrl && !unknown) return this.controlUrl + route;
    // Asked once per call: an address that did not answer is not asked again for the same request.
    if ((control || notOnPlane) && (feature ? answer : await this.isPlane())) {
      if (notOnPlane) {
        const turnOn =
          ". Agent tasks, and runs made with runs.create, may need to be turned on there first, and this app restarted " +
          "afterwards";
        throw new FeatureNotOnDataPlaneError(
          `${route} (agent runs and tasks) is not available on your own deployment yet; nothing was sent` +
            (TASK.test(route) || RUN.test(route) ? turnOn : ""),
        );
      }
      throw new ControlUrlRequiredError(
        `${route} is served by the control plane, and ${this.baseUrl} is a data plane. ` +
          "Set controlUrl (or FORGEBENCH_CONTROL_URL) to your Forgebench control-plane address; nothing was sent",
      );
    }
    return this.baseUrl + route;
  }

  /** Whether the plane lists the feature a task or run `route` needs. */
  private listed(route: string): boolean {
    return TASK.test(route) ? this.agentTasks : RUN.test(route) && this.agentRuns;
  }

  /**
   * Whether to read a run or task from the control plane too, after `baseUrl` refused it: it was made before the
   * workspace moved, so the plane does not hold it, or the plane serves the feature to other workspaces only. Decided
   * by where the read was sent (`sentTo`): what is known about the address may have changed since.
   */
  readsFromControl(method: string, path: string, error: unknown, sentTo: string): boolean {
    const route = path.startsWith("/") ? path : `/${path}`;
    if (method !== "GET" || !this.controlUrl || this.controlUrl === this.baseUrl) return false;
    if (sentTo !== this.baseUrl + route || !HELD.test(route)) return false;
    return (
      error instanceof NotFoundError ||
      (error instanceof PermissionDeniedError && error.code === "feature_not_on_data_plane")
    );
  }

  /**
   * Only a 200 with a JSON object says what the address is: until one comes it is unknown (undefined) and the call
   * goes to `baseUrl`. No answer, a 429 or a 5xx is asked again next time; anything else, a login page included,
   * after `ASK_AGAIN_MS`. The check is advisory, so it never fails a call.
   */
  private async isPlane(): Promise<boolean | undefined> {
    if (this.plane !== undefined) return this.plane;
    if (Date.now() < this.askAfter) return undefined;
    const headers = new Headers(this.headers);
    headers.delete("authorization");
    const controller = new AbortController();
    const timer = setTimeout(() => controller.abort(), CHECK_TIMEOUT_MS);
    try {
      const res = await this.fetchImpl(`${this.baseUrl}/health`, {
        headers,
        redirect: "manual",
        signal: controller.signal,
      });
      if (res.status === 429 || res.status >= 500) return undefined;
      const json: unknown = res.status === 200 ? await res.json().catch(() => null) : null;
      if (typeof json !== "object" || json === null || Array.isArray(json)) {
        this.askAfter = Date.now() + ASK_AGAIN_MS;
        return undefined;
      }
      const body = json as { own_data_plane?: unknown; features?: unknown };
      const plane = body.own_data_plane === true;
      const listed: unknown[] = plane && Array.isArray(body.features) ? body.features : [];
      this.agentTasks = listed.includes("agent_tasks");
      this.agentRuns = listed.includes("agent_runs");
      return (this.plane = plane);
    } catch {
      return undefined;
    } finally {
      clearTimeout(timer);
    }
  }
}
