package org.tinystruct.net.handlers;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tinystruct.ApplicationException;
import org.tinystruct.net.URLHandlerFactory;
import org.tinystruct.net.URLRequest;
import org.tinystruct.net.URLResponse;
import org.tinystruct.system.Settings;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.GZIPInputStream;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.*;

class NetSecurityRegressionTest {

    @Test
    void urlHandlerFactoryBlocksFileAndFtpByDefaultUnlessExplicitlyAllowed() throws Exception {
        Settings settings = new Settings();
        String prev = settings.getProperties().getProperty(URLHandlerFactory.ALLOWED_PROTOCOLS_SETTING);
        try {
            settings.remove(URLHandlerFactory.ALLOWED_PROTOCOLS_SETTING);

            assertNotNull(URLHandlerFactory.getHandler(URI.create("https://example.com").toURL()));
            assertNotNull(URLHandlerFactory.getHandler(URI.create("http://example.com").toURL()));

            assertThrows(ApplicationException.class,
                    () -> URLHandlerFactory.getHandler(URI.create("file:///etc/passwd").toURL()),
                    "file:// must be blocked by default");
            assertThrows(ApplicationException.class,
                    () -> URLHandlerFactory.getHandler(URI.create("ftp://example.com/pub").toURL()),
                    "ftp:// must be blocked by default");

            // Explicit opt-in enables file://
            settings.set(URLHandlerFactory.ALLOWED_PROTOCOLS_SETTING, "http,https,file");
            assertNotNull(URLHandlerFactory.getHandler(URI.create("file:///tmp/test").toURL()));
        } finally {
            if (prev == null) {
                settings.remove(URLHandlerFactory.ALLOWED_PROTOCOLS_SETTING);
            } else {
                settings.set(URLHandlerFactory.ALLOWED_PROTOCOLS_SETTING, prev);
            }
        }
    }

    @Test
    void fileHandlerEnforcesBaseDirectoryConfinementAndMaxBytes(@TempDir Path tempDir) throws Exception {
        Path allowedDir = tempDir.resolve("allowed");
        Files.createDirectories(allowedDir);
        Path insideFile = allowedDir.resolve("hello.txt");
        Files.writeString(insideFile, "safe-content", StandardCharsets.UTF_8);

        Path outsideFile = tempDir.resolve("secret.txt");
        Files.writeString(outsideFile, "top-secret", StandardCharsets.UTF_8);

        FileHandler confinedHandler = new FileHandler(allowedDir, 64);

        URLResponse okResp = confinedHandler.handleRequest(new URLRequest(insideFile.toUri().toURL()));
        assertEquals("safe-content", okResp.getBody());

        assertThrows(ApplicationException.class,
                () -> confinedHandler.handleRequest(new URLRequest(outsideFile.toUri().toURL())),
                "FileHandler must reject files outside baseDirectory");

        Path oversizedFile = allowedDir.resolve("large.txt");
        Files.writeString(oversizedFile, "X".repeat(128), StandardCharsets.UTF_8);
        assertThrows(ApplicationException.class,
                () -> confinedHandler.handleRequest(new URLRequest(oversizedFile.toUri().toURL())),
                "FileHandler must reject files larger than maxBytes");
    }

    @Test
    void ssrfGuardBlocksLoopbackPrivateLinkLocalMetadataAndIpv4MappedIpv6() throws Exception {
        // Blocked non-public addresses
        String[] blockedIps = {
                "127.0.0.1",
                "0.0.0.0",
                "10.0.0.1",
                "172.16.5.4",
                "192.168.1.10",
                "169.254.169.254", // Cloud metadata
                "100.64.0.1",      // Carrier-Grade NAT
                "::1",
                "fe80::1",
                "fc00::1",
                "fd12:3456:789a::1"
        };
        for (String ip : blockedIps) {
            InetAddress addr = InetAddress.getByName(ip);
            assertTrue(HTTPHandler.isPrivateOrReservedAddress(addr),
                    "Expected address to be classified as private/reserved: " + ip);
        }

        // Raw 16-byte IPv4-mapped IPv6 (::ffff:169.254.169.254)
        byte[] mappedMetadata = new byte[16];
        mappedMetadata[10] = (byte) 0xFF;
        mappedMetadata[11] = (byte) 0xFF;
        mappedMetadata[12] = (byte) 169;
        mappedMetadata[13] = (byte) 254;
        mappedMetadata[14] = (byte) 169;
        mappedMetadata[15] = (byte) 254;
        assertTrue(HTTPHandler.isPrivateOrReservedAddress(InetAddress.getByAddress(mappedMetadata)));
        // IPv4-compatible IPv6 (::127.0.0.1), NAT64 (64:ff9b::169.254.169.254), and 6to4 (2002:a9fe:a9fe::)
        assertTrue(HTTPHandler.isPrivateOrReservedAddress(InetAddress.getByName("::127.0.0.1")));
        assertTrue(HTTPHandler.isPrivateOrReservedAddress(InetAddress.getByName("64:ff9b::169.254.169.254")));
        assertTrue(HTTPHandler.isPrivateOrReservedAddress(InetAddress.getByName("2002:a9fe:a9fe::1")));
        assertFalse(HTTPHandler.isPrivateOrReservedAddress(InetAddress.getByName("64:ff9b::8.8.8.8")));

        // Public addresses remain allowed
        assertFalse(HTTPHandler.isPrivateOrReservedAddress(InetAddress.getByName("8.8.8.8")));
        assertFalse(HTTPHandler.isPrivateOrReservedAddress(InetAddress.getByName("2001:4860:4860::8888")));

        // URI validator rejects loopback & metadata literal hosts
        assertThrows(ApplicationException.class,
                () -> HTTPHandler.validateUriAgainstSsrf(URI.create("http://127.0.0.1:8080/admin")));
        assertThrows(ApplicationException.class,
                () -> HTTPHandler.validateUriAgainstSsrf(URI.create("http://169.254.169.254/latest/meta-data/")));
        assertThrows(ApplicationException.class,
                () -> HTTPHandler.validateUriAgainstSsrf(URI.create("file:///etc/passwd")));
    }

    @Test
    void boundedReadStopsGzipDecompressionBombBeforeOom() throws Exception {
        // Compress 512 KB of zeros into a tiny ~600-byte gzip payload
        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(compressed)) {
            gzip.write(new byte[512 * 1024]);
        }
        byte[] bombBytes = compressed.toByteArray();
        assertTrue(bombBytes.length < 4096);

        try (GZIPInputStream gis = new GZIPInputStream(new ByteArrayInputStream(bombBytes))) {
            assertThrows(IOException.class, () -> HTTPHandler.readBoundedBytes(gis, 32 * 1024),
                    "Decompressed stream exceeding maxResponseBytes must abort immediately");
        }
    }
}
