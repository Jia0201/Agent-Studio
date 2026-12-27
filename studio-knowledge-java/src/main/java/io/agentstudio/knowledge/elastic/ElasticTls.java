package io.agentstudio.knowledge.elastic;

import static io.agentstudio.knowledge.elastic.ElasticClientFactory.invalid;
import static io.agentstudio.knowledge.elastic.ElasticClientFactory.value;
import static java.nio.file.LinkOption.NOFOLLOW_LINKS;

import org.apache.http.nio.conn.ssl.SSLIOSessionStrategy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509TrustManager;

/** Private trust is scoped to this ES client. All modes retain the default hostname verifier. */
final class ElasticTls {
    private static final int MAX_BYTES = 1024 * 1024;
    private static final String BEGIN = "-----BEGIN CERTIFICATE-----";
    private static final String END = "-----END CERTIFICATE-----";

    private ElasticTls() {}

    static SSLIOSessionStrategy strategy(Map<String, String> config, boolean production, boolean https) {
        String ca = value(config, "CA_FILE");
        String leaf = value(config, "CERT_FILE");
        if (leaf != null && (production || ca != null || !https)) throw invalid("CERT_FILE");
        if (ca == null && leaf == null) return SSLIOSessionStrategy.getDefaultStrategy();
        if (!https) throw invalid("CA_FILE");
        String setting = leaf == null ? "CA_FILE" : "CERT_FILE";
        try {
            var path = Path.of(leaf == null ? ca : leaf);
            var attr = Files.readAttributes(path, PosixFileAttributes.class, NOFOLLOW_LINKS);
            String mode = PosixFilePermissions.toString(attr.permissions());
            if (!attr.isRegularFile() || !(mode.equals("rw-------") || mode.equals("r--------"))
                    || !attr.owner().getName().equals(System.getProperty("user.name"))
                    || attr.size() > MAX_BYTES) throw invalid(setting);
            byte[] bytes;
            try (var input = Files.newInputStream(path, NOFOLLOW_LINKS)) {
                bytes = input.readNBytes(MAX_BYTES + 1);
            }
            if (bytes.length > MAX_BYTES) throw invalid(setting);
            TrustManager[] trust = leaf == null ? authorities(bytes) : new TrustManager[] {pinned(bytes)};
            var context = SSLContext.getInstance("TLS");
            context.init(null, trust, null);
            return new SSLIOSessionStrategy(context);
        } catch (IOException | RuntimeException | GeneralSecurityException ignored) {
            throw invalid(setting);
        }
    }

    private static TrustManager[] authorities(byte[] bytes) throws GeneralSecurityException, IOException {
        var cas = CertificateFactory.getInstance("X.509")
                .generateCertificates(new ByteArrayInputStream(bytes));
        if (cas.isEmpty()) throw invalid("CA_FILE");
        var store = KeyStore.getInstance(KeyStore.getDefaultType());
        store.load(null, null);
        int i = 0;
        for (var ca : cas) {
            if (!(ca instanceof X509Certificate x509) || x509.getBasicConstraints() < 0)
                throw invalid("CA_FILE");
            x509.checkValidity();
            store.setCertificateEntry("es-" + i++, ca);
        }
        var factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory.getTrustManagers();
    }

    static X509TrustManager pinned(byte[] bytes) throws CertificateException {
        String pem = new String(bytes, StandardCharsets.US_ASCII).strip();
        if (!pem.startsWith(BEGIN) || !pem.endsWith(END)) throw invalid("CERT_FILE");
        byte[] expected = Base64.getDecoder().decode(
                pem.substring(BEGIN.length(), pem.length() - END.length()).replaceAll("\\s+", ""));
        var certificate = (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(expected));
        if (!Arrays.equals(expected, certificate.getEncoded()) || certificate.getBasicConstraints() >= 0)
            throw invalid("CERT_FILE");
        certificate.checkValidity();
        var usages = certificate.getExtendedKeyUsage();
        if (usages != null && !usages.contains("1.3.6.1.5.5.7.3.1") && !usages.contains("2.5.29.37.0"))
            throw invalid("CERT_FILE");
        return new X509TrustManager() {
            @Override public X509Certificate[] getAcceptedIssuers() {
                return new X509Certificate[0];
            }

            @Override public void checkClientTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                throw new CertificateException("Elasticsearch client authentication not supported");
            }

            @Override public void checkServerTrusted(X509Certificate[] chain, String authType)
                    throws CertificateException {
                if (chain == null || chain.length == 0 || chain[0] == null
                        || !Arrays.equals(expected, chain[0].getEncoded()))
                    throw new CertificateException("Unexpected Elasticsearch server certificate");
                chain[0].checkValidity();
            }
        };
    }
}
