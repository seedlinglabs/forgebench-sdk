package ai.forgebench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Map;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;
import java.security.cert.CertificateFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** A private CA is refused without the bundle and trusted with it. */
class TrustTest {
    private static final char[] PASS = "changeit".toCharArray();

    private static void run(Path dir, String... command) throws Exception {
        Process process = new ProcessBuilder(command).directory(dir.toFile()).redirectErrorStream(true).start();
        process.getInputStream().readAllBytes();
        assertEquals(0, process.waitFor(), String.join(" ", command));
    }

    @Test
    void theBundleAddsTheCaAndNothingElseDoes(@TempDir Path dir) throws Exception {
        Files.writeString(dir.resolve("ca.cnf"), "[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=v3\n[dn]\n"
                + "CN=Test Private CA\n[v3]\nbasicConstraints=critical,CA:TRUE\nkeyUsage=critical,keyCertSign,cRLSign\n"
                + "subjectKeyIdentifier=hash\n");
        Files.writeString(dir.resolve("leaf.ext"), "subjectAltName=DNS:localhost\nextendedKeyUsage=serverAuth\n"
                + "basicConstraints=CA:FALSE\nauthorityKeyIdentifier=keyid\n");
        run(dir, "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", "ca.key", "-out", "ca.pem",
                "-days", "30", "-config", "ca.cnf");
        run(dir, "openssl", "req", "-newkey", "rsa:2048", "-nodes", "-keyout", "leaf.key", "-out", "leaf.csr",
                "-subj", "/CN=localhost");
        run(dir, "openssl", "x509", "-req", "-in", "leaf.csr", "-CA", "ca.pem", "-CAkey", "ca.key", "-CAcreateserial",
                "-out", "leaf.pem", "-days", "30", "-extfile", "leaf.ext");
        run(dir, "openssl", "pkcs12", "-export", "-inkey", "leaf.key", "-in", "leaf.pem", "-out", "leaf.p12",
                "-passout", "pass:changeit");

        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(dir.resolve("leaf.p12"))) {
            store.load(in, PASS);
        }
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(store, PASS);
        SSLContext serving = SSLContext.getInstance("TLS");
        serving.init(keys.getKeyManagers(), null, null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serving));
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        try {
            HttpRequest request = HttpRequest.newBuilder(
                    URI.create("https://localhost:" + server.getAddress().getPort() + "/")).build();
            assertThrows(IOException.class,
                    () -> client(Trust.context(null)).send(request, HttpResponse.BodyHandlers.discarding()));
            assertEquals(204, client(Trust.context(dir.resolve("ca.pem").toString()))
                    .send(request, HttpResponse.BodyHandlers.discarding()).statusCode());
        } finally {
            server.stop(0);
        }
    }

    private static HttpClient client(SSLContext context) {
        HttpClient.Builder builder = HttpClient.newBuilder();
        if (context != null) builder.sslContext(context);
        return builder.build();
    }

    @Test
    void withNoBundleTheJvmDefaultIsLeftAlone() {
        assertNull(Trust.context(null));
        assertNull(Trust.context(""));
    }

    /** A CA named ca-name and one certificate it signed, as name.p12. */
    private static void issue(Path dir, String name, String usage) throws Exception {
        Files.writeString(dir.resolve("ca.cnf"), "[req]\ndistinguished_name=dn\nprompt=no\nx509_extensions=v3\n[dn]\n"
                + "CN=Test CA " + name + "\n[v3]\nbasicConstraints=critical,CA:TRUE\nkeyUsage=critical,keyCertSign,cRLSign\n"
                + "subjectKeyIdentifier=hash\n");
        Files.writeString(dir.resolve(name + ".ext"), "subjectAltName=DNS:localhost\nextendedKeyUsage=" + usage
                + "\nbasicConstraints=CA:FALSE\nauthorityKeyIdentifier=keyid\n");
        run(dir, "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", name + "-ca.key", "-out",
                name + "-ca.pem", "-days", "30", "-config", "ca.cnf");
        run(dir, "openssl", "req", "-newkey", "rsa:2048", "-nodes", "-keyout", name + ".key", "-out", name + ".csr",
                "-subj", "/CN=" + name);
        run(dir, "openssl", "x509", "-req", "-in", name + ".csr", "-CA", name + "-ca.pem", "-CAkey", name + "-ca.key",
                "-CAcreateserial", "-out", name + ".pem", "-days", "30", "-extfile", name + ".ext");
        run(dir, "openssl", "pkcs12", "-export", "-inkey", name + ".key", "-in", name + ".pem", "-out", name + ".p12",
                "-passout", "pass:changeit");
    }

    private static KeyStore pkcs12(Path file) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        try (InputStream in = Files.newInputStream(file)) {
            store.load(in, PASS);
        }
        return store;
    }

    private static KeyStore trusting(Path pem) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        try (InputStream in = Files.newInputStream(pem)) {
            store.setCertificateEntry("ca", CertificateFactory.getInstance("X.509").generateCertificate(in));
        }
        return store;
    }

    /** A server with name's certificate that requires a client certificate signed by clients' CA. */
    private static HttpsServer mutualTls(Path dir, String name) throws Exception {
        KeyManagerFactory keys = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        keys.init(pkcs12(dir.resolve(name + ".p12")), PASS);
        TrustManagerFactory clients = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        clients.init(trusting(dir.resolve("client-ca.pem")));
        SSLContext serving = SSLContext.getInstance("TLS");
        serving.init(keys.getKeyManagers(), clients.getTrustManagers(), null);
        HttpsServer server = HttpsServer.create(new InetSocketAddress("localhost", 0), 0);
        server.setHttpsConfigurator(new HttpsConfigurator(serving) {
            @Override public void configure(HttpsParameters parameters) {
                SSLParameters wanted = serving.getDefaultSSLParameters();
                wanted.setNeedClientAuth(true);
                parameters.setSSLParameters(wanted);
            }
        });
        server.createContext("/", exchange -> {
            exchange.sendResponseHeaders(204, -1);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void withABundleTheJvmKeyStoreAndTrustStoreStillApply(@TempDir Path dir) throws Exception {
        issue(dir, "client", "clientAuth");
        issue(dir, "configured", "serverAuth");
        issue(dir, "bundled", "serverAuth");
        try (java.io.OutputStream out = Files.newOutputStream(dir.resolve("trust.p12"))) {
            trusting(dir.resolve("configured-ca.pem")).store(out, PASS);
        }
        Map<String, String> properties = Map.of(
                "javax.net.ssl.keyStore", dir.resolve("client.p12").toString(),
                "javax.net.ssl.keyStorePassword", "changeit",
                "javax.net.ssl.keyStoreType", "PKCS12",
                "javax.net.ssl.trustStore", dir.resolve("trust.p12").toString(),
                "javax.net.ssl.trustStorePassword", "changeit",
                "javax.net.ssl.trustStoreType", "PKCS12");
        Map<String, String> saved = new HashMap<>();
        properties.forEach((name, value) -> saved.put(name, System.setProperty(name, value)));
        try {
            SSLContext context = Trust.context(dir.resolve("bundled-ca.pem").toString());
            for (String name : new String[] {"configured", "bundled"}) {
                HttpsServer server = mutualTls(dir, name);
                try {
                    HttpRequest request = HttpRequest.newBuilder(
                            URI.create("https://localhost:" + server.getAddress().getPort() + "/")).build();
                    assertEquals(204, client(context).send(request, HttpResponse.BodyHandlers.discarding())
                            .statusCode(), name);
                } finally {
                    server.stop(0);
                }
            }
        } finally {
            saved.forEach((name, value) -> {
                if (value == null) System.clearProperty(name);
                else System.setProperty(name, value);
            });
        }
    }
}

