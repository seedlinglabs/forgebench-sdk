/**
 * Which of an app's two addresses a request goes to (FB-2193).
 *
 * `baseUrl` is where the app talks: the data plane, for a workspace that has one. `controlUrl` is the control
 * plane, for the methods only it serves. The patterns mirror the server's route list
 * (packages/route-contract/routes.json); tests check every method against it.
 *
 * The SDK asks `baseUrl` whether it is a data plane (`GET /health`, no key) only when the answer changes what
 * happens: before a control-plane or runs method, never for a model call. It asks only an address that can be a
 * plane: a plane's address is https (the control plane accepts no other, bar loopback in development), and the
 * hosted address is not one.
 */

import { BaseUrlRequiredError, ControlUrlRequiredError, FeatureNotOnDataPlaneError } from "./errors.js";

const HOSTED_HOST = "api.forgebench.ai";
// Agent runs and tasks: their prompts and results have no home on a plane, and must not go to the control plane.
const NOT_ON_PLANE = /^\/v1\/(runs|agents\/[^/]+\/(run|tasks))(\/|$)/;
// Reading one run or task the control plane already holds. The request carries only its id, so it goes there.
const HELD = /^\/v1\/(runs\/(?!pinned$)[^/]+|agents\/(?!me\/)[^/]+\/tasks\/[^/]+)$/;
const CONTROL = /^\/v1\/(agents|auth\/keys|keys|deployments|audit|metering|environments|workflows|skills|voice)(\/|$)/;
const CHECK_TIMEOUT_MS = 5_000;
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

  /** The full URL (before any query) for `path`; throws, sending nothing, when a plane cannot serve it. */
  async resolve(path: string): Promise<string> {
    const route = path.startsWith("/") ? path : `/${path}`;
    const held = HELD.test(route);
    const notOnPlane = !held && NOT_ON_PLANE.test(route);
    const control = held || (!notOnPlane && CONTROL.test(route));
    if (control && this.controlUrl) return this.controlUrl + route;
    if ((control || notOnPlane) && (await this.isPlane())) {
      if (notOnPlane) {
        throw new FeatureNotOnDataPlaneError(
          `${route} (agent runs and tasks) is not available on your own deployment yet; nothing was sent`,
        );
      }
      throw new ControlUrlRequiredError(
        `${route} is served by the control plane, and ${this.baseUrl} is a data plane. ` +
          "Set controlUrl (or FORGEBENCH_CONTROL_URL) to your Forgebench control-plane address; nothing was sent",
      );
    }
    return this.baseUrl + route;
  }

  /**
   * No answer, a 429 or a 5xx leaves the address unknown: the call goes to `baseUrl` as it always did, and the
   * next one asks again. The check is advisory, so it never fails a call.
   */
  private async isPlane(): Promise<boolean> {
    if (this.plane !== undefined) return this.plane;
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
      if (res.status === 429 || res.status >= 500) return false;
      const body = (await res.json().catch(() => null)) as { own_data_plane?: unknown } | null;
      return (this.plane = body?.own_data_plane === true);
    } catch {
      return false;
    } finally {
      clearTimeout(timer);
    }
  }
}
