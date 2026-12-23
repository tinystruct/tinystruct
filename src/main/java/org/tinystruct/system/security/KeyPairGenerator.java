package org.tinystruct.system.security;

import org.tinystruct.AbstractApplication;
import org.tinystruct.system.annotation.Action;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.KeyPair;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.logging.Level;
import java.util.logging.Logger;

public class KeyPairGenerator extends AbstractApplication {
    private static final Logger logger = Logger.getLogger(KeyPairGenerator.class.getName());

    @Override
    public void init() {
        this.setTemplateRequired(false);
    }

    @Action(value = "generateKeyPair", mode = Action.Mode.CLI)
    public void getKeyPair() {
        try {
            generateKeyPairIn(Paths.get("src", "main", "resources"));
        } catch (Exception e) {
            logger.log(Level.SEVERE, e.getMessage(), e);
        }
    }

    void generateKeyPairIn(Path baseDirectory) throws Exception {
        String publicKeyFile = "ca.pub";
        String privateKeyFile = "ca.pri";
        if (getContext() != null && getContext().getAttribute("--public-key") != null) {
            publicKeyFile = getContext().getAttribute("--public-key").toString();
        }
        if (getContext() != null && getContext().getAttribute("--private-key") != null) {
            privateKeyFile = getContext().getAttribute("--private-key").toString();
        }

        Path base = baseDirectory.toAbsolutePath().normalize();
        Path pubPath = resolveConfinedPath(base, publicKeyFile);
        Path priPath = resolveConfinedPath(base, privateKeyFile);

        java.security.KeyPairGenerator keyPairGenerator = java.security.KeyPairGenerator.getInstance("RSA");
        // Always use OS-seeded SecureRandom; never seed solely from a user-supplied password.
        keyPairGenerator.initialize(2048, new SecureRandom());
        KeyPair keyPair = keyPairGenerator.generateKeyPair();

        Base64.Encoder mimeEncoder = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.UTF_8));
        String pubPem = "-----BEGIN PUBLIC KEY-----\n"
                + mimeEncoder.encodeToString(keyPair.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----\n";
        String priPem = "-----BEGIN PRIVATE KEY-----\n"
                + mimeEncoder.encodeToString(keyPair.getPrivate().getEncoded())
                + "\n-----END PRIVATE KEY-----\n";

        Files.createDirectories(pubPath.getParent());
        Files.createDirectories(priPath.getParent());
        Files.writeString(pubPath, pubPem, StandardCharsets.UTF_8);
        Files.writeString(priPath, priPem, StandardCharsets.UTF_8);
        if (FileSystems.getDefault().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(priPath, PosixFilePermissions.fromString("rw-------"));
        }
    }

    static Path resolveConfinedPath(Path baseDir, String relativeFile) throws IOException {
        if (relativeFile == null || relativeFile.trim().isEmpty()) {
            throw new IOException("Key file path cannot be empty");
        }
        String cleaned = relativeFile.trim();
        if (cleaned.indexOf('\0') >= 0) {
            throw new IOException("Invalid character in key file path");
        }
        Path candidatePath = Paths.get(cleaned);
        if (candidatePath.isAbsolute()) {
            throw new IOException("Key file path must be relative to resources directory: " + relativeFile);
        }
        Path resolved = baseDir.resolve(candidatePath).normalize();
        if (!resolved.startsWith(baseDir) || resolved.equals(baseDir)) {
            throw new IOException("Key file path escapes base directory: " + relativeFile);
        }
        return resolved;
    }
}
