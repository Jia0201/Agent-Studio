package io.agentstudio.knowledge.elastic;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Map;

class ElasticTlsTest {
    private static final String CERT = "STUDIO_KNOWLEDGE_ES_CERT_FILE";
    private static final String CA = "STUDIO_KNOWLEDGE_ES_CA_FILE";

    // Synthetic public certificates for search.invalid. The disposable keys were discarded.
    private static final String LEAF = """
            -----BEGIN CERTIFICATE-----
            MIIBoTCCAUegAwIBAgIUWfNql3BCTur1IPFV+wEWDw+HIWkwCgYIKoZIzj0EAwIw
            GTEXMBUGA1UEAwwOc2VhcmNoLmludmFsaWQwIBcNMjAwMTAxMDAwMDAwWhgPMjA5
            OTAxMDEwMDAwMDBaMBkxFzAVBgNVBAMMDnNlYXJjaC5pbnZhbGlkMFkwEwYHKoZI
            zj0CAQYIKoZIzj0DAQcDQgAEB7FONbKQ8AyUP9IK5HnZ/ghLz1pJ6pM1J2+d+K2y
            iaRIaHZGYNmki9+2ypq7PZzK9JZmgkbgngTfdiyt+8yPuKNrMGkwHQYDVR0OBBYE
            FBJhocz9CVwz7afDRLh4w2Sbs/f4MB8GA1UdIwQYMBaAFBJhocz9CVwz7afDRLh4
            w2Sbs/f4MBkGA1UdEQQSMBCCDnNlYXJjaC5pbnZhbGlkMAwGA1UdEwEB/wQCMAAw
            CgYIKoZIzj0EAwIDSAAwRQIgGCSqvT1MLLp9j1n68IF+OcWOKAFE/nMHqIAjiXW3
            qy8CIQC0EbeWHTIzHUXgT2CiuyNSNaLGdJiwzAfn6CM44rvmRg==
            -----END CERTIFICATE-----
            """;
    private static final String AUTHORITY = """
            -----BEGIN CERTIFICATE-----
            MIIBpDCCAUqgAwIBAgIUCcvJV3hxY19iJGSn941ovu4zm1QwCgYIKoZIzj0EAwIw
            GTEXMBUGA1UEAwwOc2VhcmNoLmludmFsaWQwIBcNMjAwMTAxMDAwMDAwWhgPMjA5
            OTAxMDEwMDAwMDBaMBkxFzAVBgNVBAMMDnNlYXJjaC5pbnZhbGlkMFkwEwYHKoZI
            zj0CAQYIKoZIzj0DAQcDQgAEUr9Eziz4p4e6checA+VNoFJzdsmQ3d4EDqlbh9bJ
            QJnYsgWtz4j19Mcx2vxJk18beFRZ6K9iJZzXqI+jejI//qNuMGwwHQYDVR0OBBYE
            FDCaXhOJ5HG4QDz85Gxs88JRTIYgMB8GA1UdIwQYMBaAFDCaXhOJ5HG4QDz85Gxs
            88JRTIYgMBkGA1UdEQQSMBCCDnNlYXJjaC5pbnZhbGlkMA8GA1UdEwEB/wQFMAMB
            Af8wCgYIKoZIzj0EAwIDSAAwRQIhAPre1oul+4CGy0m+jnWogoK0XaVUK6WaxdiE
            qktlzDJKAiAN8lwHizCbz3/uOWeFwVZURqujfKYBAqvZDK5Sl1K6lA==
            -----END CERTIFICATE-----
            """;

    private static X509Certificate parse(String pem) throws CertificateException {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(pem.getBytes(US_ASCII)));
    }

    @Test
    void exactSingleLeafOnly() throws Exception {
        var manager = ElasticTls.pinned(LEAF.getBytes(US_ASCII));
        var leaf = parse(LEAF);
        var ca = parse(AUTHORITY);
        manager.checkServerTrusted(new X509Certificate[] {leaf}, "EC");
        assertThrows(CertificateException.class,
                () -> manager.checkServerTrusted(new X509Certificate[] {ca, leaf}, "EC"));
        assertThrows(CertificateException.class,
                () -> manager.checkClientTrusted(new X509Certificate[] {leaf}, "EC"));
        assertThrows(IllegalArgumentException.class, () -> ElasticTls.pinned(AUTHORITY.getBytes(US_ASCII)));
        assertThrows(IllegalArgumentException.class,
                () -> ElasticTls.pinned((LEAF + LEAF).getBytes(US_ASCII)));
    }

    @Test
    void leafIsLocalProfileOnlyAndNeverReplacesCaVerification(@TempDir Path directory) throws Exception {
        Path path = Files.writeString(directory.resolve("synthetic"), LEAF);
        var config = Map.of(CERT, path.toString());
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-------"));
        assertNotNull(ElasticTls.strategy(config, false, true));
        assertThrows(IllegalArgumentException.class, () -> ElasticTls.strategy(config, true, true));
        assertThrows(IllegalArgumentException.class, () -> ElasticTls.strategy(config, false, false));
        assertThrows(IllegalArgumentException.class, () -> ElasticTls.strategy(
                Map.of(CERT, path.toString(), CA, path.toString()), false, true));
        assertThrows(IllegalArgumentException.class, () -> ElasticTls.strategy(
                Map.of(CA, path.toString()), false, true));
        var link = Files.createSymbolicLink(directory.resolve("link"), path);
        assertThrows(IllegalArgumentException.class, () -> ElasticTls.strategy(
                Map.of(CERT, link.toString()), false, true));
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("rw-r--r--"));
        var error = assertThrows(IllegalArgumentException.class, () -> ElasticTls.strategy(config, false, true));
        assertFalse(error.getMessage().contains(path.toString()));
        Files.writeString(path, AUTHORITY);
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString("r--------"));
        assertNotNull(ElasticTls.strategy(Map.of(CA, path.toString()), true, true));
    }
}
