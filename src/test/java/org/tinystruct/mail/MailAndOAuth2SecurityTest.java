package org.tinystruct.mail;

import org.junit.jupiter.api.Test;
import org.tinystruct.ApplicationException;
import org.tinystruct.http.Method;
import org.tinystruct.net.URLRequest;
import org.tinystruct.net.handlers.HTTPHandler;
import org.tinystruct.system.Settings;
import org.tinystruct.system.security.oauth2.OAuth2Client;

import java.net.URI;
import java.net.URL;
import java.net.http.HttpRequest;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.concurrent.Flow;

import static org.junit.jupiter.api.Assertions.*;

class MailAndOAuth2SecurityTest {

    @Test
    void simpleMailRejectsCrlfHeaderInjection() {
        SimpleMail mail = new SimpleMail("smtp.example.com", 587, "user@example.com", "pw");

        assertThrows(IllegalArgumentException.class,
                () -> mail.setSubject("Hello\r\nBcc: attacker@evil.example"));
        assertThrows(IllegalArgumentException.class,
                () -> mail.setSubject("Hello\nX-Injected: 1"));
        assertThrows(IllegalArgumentException.class,
                () -> mail.setFrom("Alice\r\nBcc: attacker@evil.example"));
        assertThrows(ApplicationException.class,
                () -> mail.setTo("bob@example.com\r\nBcc: attacker@evil.example"));
        assertThrows(ApplicationException.class,
                () -> mail.addCopyTo("cc@example.com\nX-Test: 1"));
        assertThrows(ApplicationException.class,
                () -> mail.addBehindCopyTo("bcc@example.com\rX-Test: 1"));

        assertDoesNotThrow(() -> mail.setSubject("Quarterly Report"));
        assertDoesNotThrow(() -> mail.setFrom("Alice Smith"));
        assertDoesNotThrow(() -> mail.setTo("bob@example.com"));
    }

    @Test
    void smtpAndPop3PropertiesEnableServerIdentityCheckWithoutMutatingSystemProperties() {
        String sentinelKey = "mail.smtp.ssl.checkserveridentity";
        String beforeSysProp = System.getProperty(sentinelKey);
        Settings cfg = new Settings();
        String prevStartTls = cfg.getProperties().getProperty("mail.smtp.starttls.enable");
        try {
            System.clearProperty(sentinelKey);
            cfg.set("mail.smtp.starttls.enable", "true");

            Properties smtpProps = SMTPConnection.buildSessionProperties(cfg, "noreply@example.com");
            assertEquals("true", smtpProps.getProperty("mail.smtp.ssl.checkserveridentity"));
            assertEquals("true", smtpProps.getProperty("mail.smtps.ssl.checkserveridentity"));
            assertEquals("true", smtpProps.getProperty("mail.smtp.starttls.required"));
            assertNull(System.getProperty(sentinelKey),
                    "SMTPConnection must not mutate JVM-wide System.getProperties()");

            Properties pop3Props = POP3Connection.buildSessionProperties(cfg);
            assertEquals("true", pop3Props.getProperty("mail.pop3.ssl.checkserveridentity"));
            assertEquals("true", pop3Props.getProperty("mail.pop3s.ssl.checkserveridentity"));
        } finally {
            if (beforeSysProp == null) {
                System.clearProperty(sentinelKey);
            } else {
                System.setProperty(sentinelKey, beforeSysProp);
            }
            if (prevStartTls == null) {
                cfg.remove("mail.smtp.starttls.enable");
            } else {
                cfg.set("mail.smtp.starttls.enable", prevStartTls);
            }
        }
    }

    @Test
    void oauth2AndHttpHandlerSendFormParametersInPostBodyNotUrlQuery() throws Exception {
        URL tokenUrl = URI.create("https://idp.example.com/oauth/token").toURL();

        // Invoke package-private buildHttpRequest on HTTPHandler via reflection
        java.lang.reflect.Method buildReq = HTTPHandler.class.getDeclaredMethod("buildHttpRequest", URLRequest.class);
        buildReq.setAccessible(true);
        HTTPHandler handler = new HTTPHandler();

        URLRequest tokenReq = new URLRequest(tokenUrl);
        tokenReq.setMethod(Method.POST.name());
        tokenReq.setHeader("Content-Type", "application/x-www-form-urlencoded");
        tokenReq.setParameter("grant_type", OAuth2Client.GRANT_TYPE.client_credentials.name());
        tokenReq.setParameter("client_secret", "super-secret-value");

        HttpRequest jdkPost = (HttpRequest) buildReq.invoke(handler, tokenReq);
        assertEquals("POST", jdkPost.method());
        assertNull(jdkPost.uri().getRawQuery(),
                "POST application/x-www-form-urlencoded must NOT leak credentials in URL query string");

        // Verify parameters are present in the POST request body
        String bodyText = readBodyPublisher(jdkPost.bodyPublisher().orElseThrow());
        assertTrue(bodyText.contains("grant_type=client_credentials"), bodyText);
        assertTrue(bodyText.contains("client_secret=super-secret-value"), bodyText);

        // Verify lowercase 'content-type' header is also matched case-insensitively
        URLRequest lowerHeaderReq = new URLRequest(tokenUrl);
        lowerHeaderReq.setMethod(Method.POST.name());
        lowerHeaderReq.setHeader("content-type", "application/x-www-form-urlencoded; charset=UTF-8");
        lowerHeaderReq.setParameter("client_secret", "lower-header-secret");
        lowerHeaderReq.setParameter("key with space", "val");
        HttpRequest jdkLowerPost = (HttpRequest) buildReq.invoke(handler, lowerHeaderReq);
        assertNull(jdkLowerPost.uri().getRawQuery(),
                "Lowercase content-type header must still keep form parameters out of the URL");
        String lowerBody = readBodyPublisher(jdkLowerPost.bodyPublisher().orElseThrow());
        assertTrue(lowerBody.contains("client_secret=lower-header-secret"), lowerBody);
        assertTrue(lowerBody.contains("key+with+space=val"), lowerBody);

        // Verify GET requests still append query parameters to the URI
        URLRequest getReq = new URLRequest(URI.create("https://api.example.com/items").toURL());
        getReq.setMethod(Method.GET.name());
        getReq.setParameter("page", "2");
        HttpRequest jdkGet = (HttpRequest) buildReq.invoke(handler, getReq);
        assertEquals("GET", jdkGet.method());
        assertEquals("page=2", jdkGet.uri().getRawQuery());
    }

    private static String readBodyPublisher(HttpRequest.BodyPublisher publisher) {
        List<byte[]> chunks = new ArrayList<>();
        publisher.subscribe(new Flow.Subscriber<ByteBuffer>() {
            @Override
            public void onSubscribe(Flow.Subscription subscription) {
                subscription.request(Long.MAX_VALUE);
            }
            @Override
            public void onNext(ByteBuffer item) {
                byte[] b = new byte[item.remaining()];
                item.get(b);
                chunks.add(b);
            }
            @Override
            public void onError(Throwable throwable) {
                throw new RuntimeException(throwable);
            }
            @Override
            public void onComplete() { }
        });
        int total = chunks.stream().mapToInt(a -> a.length).sum();
        ByteBuffer merged = ByteBuffer.allocate(total);
        chunks.forEach(merged::put);
        return new String(merged.array(), StandardCharsets.UTF_8);
    }
}
