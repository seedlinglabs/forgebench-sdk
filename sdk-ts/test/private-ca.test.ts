/** A deployment behind a private CA: refused without FORGEBENCH_CA_BUNDLE, reached with it. */

import { execFileSync } from "node:child_process";
import { mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createServer } from "node:https";
import { tmpdir } from "node:os";
import { join } from "node:path";
import tls from "node:tls";
import test, { after } from "node:test";
import assert from "node:assert/strict";

import { ForgebenchConnectionError, Forgebench } from "../dist/index.js";

const dir = mkdtempSync(join(tmpdir(), "fb-sdk-ca-"));
const openssl = (...args: string[]) => execFileSync("openssl", args, { cwd: dir, stdio: "ignore" });
writeFileSync(join(dir, "ca.cnf"), "[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=v3\n[dn]\nCN=Test Private CA\n[v3]\nbasicConstraints=critical,CA:TRUE\nkeyUsage=critical,keyCertSign,cRLSign\nsubjectKeyIdentifier=hash\n");
writeFileSync(join(dir, "leaf.ext"), "subjectAltName=DNS:localhost\nextendedKeyUsage=serverAuth\nbasicConstraints=CA:FALSE\nauthorityKeyIdentifier=keyid\n");
openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", "ca.key", "-out", "ca.pem", "-days", "30", "-config", "ca.cnf");
openssl("req", "-newkey", "rsa:2048", "-nodes", "-keyout", "leaf.key", "-out", "leaf.csr", "-subj", "/CN=localhost");
openssl("x509", "-req", "-in", "leaf.csr", "-CA", "ca.pem", "-CAkey", "ca.key", "-CAcreateserial", "-out", "leaf.pem", "-days", "30", "-extfile", "leaf.ext");
const servers: ReturnType<typeof createServer>[] = [];
/** One server per call: a resumed TLS session would skip the chain check. */
async function deployment(): Promise<string> {
  const server = createServer({ key: readFileSync(join(dir, "leaf.key")), cert: readFileSync(join(dir, "leaf.pem")) }, (_, res) => {
    res.writeHead(200, { "content-type": "application/json", connection: "close" });
    res.end('{"ok":true}');
  });
  await new Promise<void>((resolve) => server.listen(0, resolve));
  servers.push(server);
  return `https://localhost:${(server.address() as { port: number }).port}`;
}
after(() => {
  for (const server of servers) server.close();
  rmSync(dir, { recursive: true, force: true });
});
const skip = typeof (tls as { setDefaultCACertificates?: unknown }).setDefaultCACertificates !== "function" && "this Node cannot add roots at run time";
const call = async (baseUrl: string) => new Forgebench({ token: "sk_test", baseUrl, maxRetries: 0 }).whoami();

test("a private CA is refused without the bundle and trusted with it", { skip }, async () => {
  delete process.env.FORGEBENCH_CA_BUNDLE;
  await assert.rejects(call(await deployment()), ForgebenchConnectionError);
  process.env.FORGEBENCH_CA_BUNDLE = join(dir, "ca.pem");
  await call(await deployment());
});
