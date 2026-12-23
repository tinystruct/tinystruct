package org.tinystruct.system.security;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.tinystruct.ApplicationContext;
import org.tinystruct.system.annotation.Action;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.*;

class KeyPairGeneratorSecurityTest {

    @Test
    void actionIsRestrictedToCliMode() throws NoSuchMethodException {
        Method method = KeyPairGenerator.class.getMethod("getKeyPair");
        Action action = method.getAnnotation(Action.class);
        assertNotNull(action);
        assertEquals(Action.Mode.CLI, action.mode(),
                "generateKeyPair must only be callable in CLI mode, never over HTTP");
    }

    @Test
    void rejectsPathTraversalAndAbsoluteKeyPaths(@TempDir Path tempDir) {
        KeyPairGenerator gen = new KeyPairGenerator();

        for (String unsafePath : new String[]{
                "../../escaped.key",
                "../outside.key",
                ".",
                "..",
                tempDir.resolve("abs.key").toAbsolutePath().toString()
        }) {
            ApplicationContext pubCtx = new ApplicationContext();
            pubCtx.setAttribute("--public-key", unsafePath);
            gen.setContext(pubCtx);
            assertThrows(IOException.class, () -> gen.generateKeyPairIn(tempDir),
                    "Unsafe --public-key should be rejected: " + unsafePath);

            ApplicationContext priCtx = new ApplicationContext();
            priCtx.setAttribute("--private-key", unsafePath);
            gen.setContext(priCtx);
            assertThrows(IOException.class, () -> gen.generateKeyPairIn(tempDir),
                    "Unsafe --private-key should be rejected: " + unsafePath);
        }
    }

    @Test
    void generatesValidParseablePemRsaKeysInConfinedDir(@TempDir Path tempDir) throws Exception {
        KeyPairGenerator gen = new KeyPairGenerator();
        ApplicationContext ctx = new ApplicationContext();
        ctx.setAttribute("--public-key", "keys/test.pub");
        ctx.setAttribute("--private-key", "keys/test.pri");
        gen.setContext(ctx);

        gen.generateKeyPairIn(tempDir);

        Path pubFile = tempDir.resolve("keys/test.pub");
        Path priFile = tempDir.resolve("keys/test.pri");
        assertTrue(Files.exists(pubFile));
        assertTrue(Files.exists(priFile));

        String pubPem = Files.readString(pubFile, StandardCharsets.UTF_8);
        String priPem = Files.readString(priFile, StandardCharsets.UTF_8);
        assertTrue(pubPem.contains("-----BEGIN PUBLIC KEY-----"));
        assertTrue(priPem.contains("-----BEGIN PRIVATE KEY-----"));

        byte[] pubDer = Base64.getMimeDecoder().decode(
                pubPem.replace("-----BEGIN PUBLIC KEY-----", "")
                      .replace("-----END PUBLIC KEY-----", "").trim());
        byte[] priDer = Base64.getMimeDecoder().decode(
                priPem.replace("-----BEGIN PRIVATE KEY-----", "")
                      .replace("-----END PRIVATE KEY-----", "").trim());

        KeyFactory kf = KeyFactory.getInstance("RSA");
        PublicKey publicKey = kf.generatePublic(new X509EncodedKeySpec(pubDer));
        PrivateKey privateKey = kf.generatePrivate(new PKCS8EncodedKeySpec(priDer));
        assertNotNull(publicKey);
        assertNotNull(privateKey);
    }
}
