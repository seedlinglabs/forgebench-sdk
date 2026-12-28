package ai.forgebench;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/**
 * Trust a private CA: with FORGEBENCH_CA_BUNDLE set, the SDK's HTTPS calls also trust that PEM file. The JVM's key
 * store ({@code javax.net.ssl.keyStore}) and configured trust store still apply. Without it the JVM's default is used.
 */
final class Trust {
    static final String CA_BUNDLE_ENV = "FORGEBENCH_CA_BUNDLE";

    private Trust() {}

    /** A context that also trusts the bundle, or null to leave the JVM's default alone. */
    static SSLContext context(String bundle) {
        if (bundle == null || bundle.isEmpty()) return null;
        try {
            Set<X509Certificate> jvm = anchors(null);
            Set<X509Certificate> all = new LinkedHashSet<>(jvm);
            all.addAll(bundleRoots(bundle));
            if (all.size() == jvm.size()) return null;
            KeyStore store = KeyStore.getInstance(KeyStore.getDefaultType());
            store.load(null, null);
            int i = 0;
            for (X509Certificate cert : all) store.setCertificateEntry("ca" + i++, cert);
            TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(store);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(jvmKeyManagers(), factory.getTrustManagers(), null);
            return context;
        } catch (GeneralSecurityException | IOException | IllegalArgumentException e) {
            warn("could not extend the trust store: " + e.getMessage());
            return null;
        }
    }

    /**
     * The client certificates the JVM's default context would offer. {@link SSLContext#init} does not read
     * {@code javax.net.ssl.keyStore} itself, so a context of our own must.
     */
    private static KeyManager[] jvmKeyManagers() throws GeneralSecurityException, IOException {
        String path = System.getProperty("javax.net.ssl.keyStore", "");
        if (path.isEmpty()) return null;
        String type = System.getProperty("javax.net.ssl.keyStoreType", KeyStore.getDefaultType());
        String provider = System.getProperty("javax.net.ssl.keyStoreProvider", "");
        KeyStore store = provider.isEmpty() ? KeyStore.getInstance(type) : KeyStore.getInstance(type, provider);
        String secret = System.getProperty("javax.net.ssl.keyStorePassword");
        char[] password = secret == null ? null : secret.toCharArray();
        if (path.equals("NONE")) {
            store.load(null, password); // a hardware or OS key store
        } else {
            try (InputStream in = Files.newInputStream(Path.of(path))) {
                store.load(in, password);
            }
        }
        KeyManagerFactory factory = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(store, password);
        return factory.getKeyManagers();
    }

    private static Set<X509Certificate> anchors(KeyStore store) throws GeneralSecurityException {
        TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        Set<X509Certificate> found = new LinkedHashSet<>();
        for (TrustManager manager : factory.getTrustManagers()) {
            if (manager instanceof X509TrustManager) {
                for (X509Certificate cert : ((X509TrustManager) manager).getAcceptedIssuers()) found.add(cert);
            }
        }
        return found;
    }

    private static List<X509Certificate> bundleRoots(String bundle) {
        try {
            List<X509Certificate> found = read(Path.of(bundle));
            if (found.isEmpty()) warn("could not load " + CA_BUNDLE_ENV + "=" + bundle + ": no certificate in it");
            return found;
        } catch (GeneralSecurityException | IOException | java.nio.file.InvalidPathException e) {
            warn("could not load " + CA_BUNDLE_ENV + "=" + bundle + ": " + e.getMessage());
            return List.of();
        }
    }

    private static List<X509Certificate> read(Path file) throws GeneralSecurityException, IOException {
        List<X509Certificate> found = new ArrayList<>();
        try (InputStream in = Files.newInputStream(file)) {
            for (Certificate cert : CertificateFactory.getInstance("X.509").generateCertificates(in)) {
                found.add((X509Certificate) cert);
            }
        }
        return found;
    }

    private static void warn(String message) {
        System.getLogger(Trust.class.getName()).log(System.Logger.Level.WARNING, "Forgebench: " + message);
    }
}
