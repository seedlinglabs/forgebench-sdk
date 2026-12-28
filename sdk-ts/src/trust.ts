/**
 * Trust a private CA: with FORGEBENCH_CA_BUNDLE set, Node also trusts that PEM file and the OS store.
 *
 * It only ever adds roots, so certificate and hostname checks stay on. It changes Node's process-wide
 * default, which is why nothing happens without the variable. No static `node:` import: the SDK also
 * runs in browsers and edge runtimes. Bun, Deno and Node older than 22.19 / 24.5 need NODE_EXTRA_CA_CERTS.
 */

import { envVar } from "./planes.js";

export const CA_BUNDLE_ENV = "FORGEBENCH_CA_BUNDLE";

type Tls = {
  getCACertificates?: (kind: "default" | "system") => string[];
  setDefaultCACertificates?: (certs: string[]) => void;
};
type Fs = { readFileSync: (path: string, encoding: "utf8") => string };

let installed: string | undefined;

export function installTrust(warn: (message: string) => void = console.warn): void {
  const file = envVar(CA_BUNDLE_ENV);
  if (!file || file === installed) return;
  const host = (globalThis as { process?: { getBuiltinModule?: (name: string) => unknown; versions?: { bun?: string } } })
    .process;
  const tls = host?.getBuiltinModule?.("node:tls") as Tls | undefined;
  const fs = host?.getBuiltinModule?.("node:fs") as Fs | undefined;
  if (host?.versions?.bun || !fs || !tls?.getCACertificates || !tls.setDefaultCACertificates) {
    warn(`Forgebench: this runtime cannot add ${CA_BUNDLE_ENV}; set NODE_EXTRA_CA_CERTS to the same file`);
    return;
  }
  try {
    const found = fs.readFileSync(file, "utf8").match(/-----BEGIN CERTIFICATE-----[\s\S]+?-----END CERTIFICATE-----/g);
    if (!found) throw new Error("it holds no PEM certificate");
    tls.setDefaultCACertificates([
      ...new Set([...tls.getCACertificates("default"), ...tls.getCACertificates("system"), ...found]),
    ]);
    installed = file;
  } catch (error) {
    warn(`Forgebench: could not load ${CA_BUNDLE_ENV}=${file}: ${(error as Error).message}`);
  }
}
