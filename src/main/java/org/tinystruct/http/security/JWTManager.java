package org.tinystruct.http.security;

import io.jsonwebtoken.*;
import io.jsonwebtoken.security.Keys;
import org.tinystruct.data.component.Builder;

import javax.crypto.SecretKey;
import java.security.Key;
import java.security.KeyFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.Base64;
import java.util.Date;
import java.util.Objects;
import java.util.logging.Logger;

public class JWTManager {
    private static final Logger logger = Logger.getLogger(JWTManager.class.getName());
    /** Threshold above which a warning is logged (explicit values are still honored, not clamped). */
    private static final long LARGE_CLOCK_SKEW_WARN_SECONDS = 300L;
    /** Thrown when a token is rejected by an explicit TokenGuard deny pattern. */
    public static class BlockedTokenException extends JwtException {
        public BlockedTokenException(String message) {
            super(message);
        }
    }
    // A default secret key for signing JWTs
    private static final SecretKey SECRET_KEY = Jwts.SIG.HS256.key().build();
    private Key signKey;
    private Key verifyKey;
    private long clockSkew = 0;
    private TokenGuard tokenGuard = new TokenGuard();

    /**
     * Sets a custom TokenGuard for pre-authentication token validation.
     *
     * @param tokenGuard The TokenGuard instance
     * @return this JWTManager instance
     */
    public JWTManager withTokenGuard(TokenGuard tokenGuard) {
        this.tokenGuard = tokenGuard;
        return this;
    }

    /**
     * Returns the active TokenGuard.
     *
     * @return TokenGuard
     */
    public TokenGuard getTokenGuard() {
        return this.tokenGuard;
    }

    /**
     * Sets the secret key using a plain text string.
     * This method allows for a custom secret key to be used instead of the default
     * one.
     *
     * @param secret The secret key as a plain text string
     */
    public void withSecret(String secret) {
        SecretKey key = Keys.hmacShaKeyFor(Base64.getEncoder().encode(secret.getBytes()));
        this.signKey = key;
        this.verifyKey = key;
    }

    /**
     * Sets the secret key using a base64 encoded string.
     * This method allows for a custom secret key to be used instead of the default
     * one.
     *
     * @param base64Secret The secret key as a base64 string
     */
    public void withBase64Secret(String base64Secret) {
        SecretKey key = Keys.hmacShaKeyFor(base64Secret.getBytes());
        this.signKey = key;
        this.verifyKey = key;
    }

    /**
     * Sets the private key for signing tokens from a base64 encoded PKCS8 string.
     *
     * @param base64PrivateKey The private key as a base64 string
     * @throws IllegalArgumentException if the key cannot be parsed
     */
    public void withPrivateKey(String base64PrivateKey) {
        try {
            byte[] encoded = Base64.getDecoder().decode(base64PrivateKey);
            PKCS8EncodedKeySpec keySpec = new PKCS8EncodedKeySpec(encoded);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            this.signKey = kf.generatePrivate(keySpec);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid private key.", e);
        }
    }

    /**
     * Sets the public key for verifying tokens from a base64 encoded X.509 string.
     *
     * @param base64PublicKey The public key as a base64 string
     * @throws IllegalArgumentException if the key cannot be parsed
     */
    public void withPublicKey(String base64PublicKey) {
        try {
            byte[] encoded = Base64.getDecoder().decode(base64PublicKey);
            X509EncodedKeySpec keySpec = new X509EncodedKeySpec(encoded);
            KeyFactory kf = KeyFactory.getInstance("RSA");
            this.verifyKey = kf.generatePublic(keySpec);
        } catch (Exception e) {
            throw new IllegalArgumentException("Invalid public key.", e);
        }
    }

    /**
     * Configures the allowed clock skew between machines when verifying {@code exp}/{@code nbf}.
     * Negative values are rejected; large values log a warning but are honored as configured.
     *
     * @param skew allowed clock skew duration
     * @return this JWTManager instance
     */
    public JWTManager withClockSkew(Duration skew) {
        Objects.requireNonNull(skew, "Clock skew duration cannot be null");
        return withClockSkewSeconds(skew.getSeconds());
    }

    /**
     * Configures the allowed clock skew in seconds. Any non-negative value explicitly configured
     * by the caller is honored.
     *
     * @param seconds allowed clock skew in seconds (must be {@code >= 0})
     * @return this JWTManager instance
     */
    public JWTManager withClockSkewSeconds(long seconds) {
        if (seconds < 0) {
            throw new IllegalArgumentException("Clock skew seconds cannot be negative: " + seconds);
        }
        if (seconds > LARGE_CLOCK_SKEW_WARN_SECONDS) {
            logger.warning("Configured JWT clock skew is large (" + seconds + "s); expired tokens will remain "
                    + "accepted for up to this window.");
        }
        this.clockSkew = seconds;
        return this;
    }

    public long getClockSkewSeconds() {
        return this.clockSkew;
    }

    /**
     * Sets clock skew from the wall-clock offset between {@code zoneId} and the system timezone.
     * <p>
     * Note: standard RFC 7519 JWT {@code exp}/{@code iat} claims are UTC epoch seconds and are
     * unaffected by machine timezones; prefer {@link #withClockSkew(Duration)} (or
     * {@code jwt.clock.skew.seconds}) for normal clock drift, and only use {@code withTimezone}
     * when interoperating with non-UTC token issuers. Uses {@link Math#abs(long)} so timezones
     * ahead of the system timezone do not produce a negative skew (which JJWT rejects).
     *
     * @param zoneId The timezone ID
     */
    public void withTimezone(ZoneId zoneId) {
        Objects.requireNonNull(zoneId, "zoneId cannot be null");
        long offsetDiff = Math.abs(Duration.between(
                java.time.ZonedDateTime.now(zoneId).toLocalDateTime(),
                java.time.ZonedDateTime.now(ZoneId.systemDefault()).toLocalDateTime()).getSeconds());
        withClockSkewSeconds(offsetDiff);
    }

    /**
     * Sets clock skew from the wall-clock offset between {@code timezone} and the system timezone.
     * Prefer {@link #withClockSkew(Duration)} or {@code jwt.clock.skew.seconds} for normal NTP drift.
     *
     * @param timezone The timezone string
     */
    public void withTimezone(String timezone) {
        this.withTimezone(ZoneId.of(timezone));
    }

    /**
     * Builds a JWT with the given subject and claims and returns it as a JWS signed
     * compact String.
     *
     * @param subject  The subject (typically the user identifier)
     * @param builder  A Builder object containing the claims to be included in the
     *                 JWT
     * @param validity The validity period of the token in hours
     * @return The generated JWT as a compact JWS signed String
     */
    public String createToken(final String subject, final Builder builder, final long validity) {
        final Instant now = Instant.now();
        final Date expiryDate = Date.from(now.plus(Duration.ofHours(validity)));

        // Initialize the JWT builder with the subject, issued at, and expiration time
        JwtBuilder jwtBuilder = Jwts.builder().subject(subject).expiration(expiryDate).issuedAt(Date.from(now));

        // Add the claims from the builder to the JWT
        builder.forEach(jwtBuilder::claim);

        // Sign the JWT with the provided secret key, or the default key if none
        // provided
        if (this.signKey != null) {
            if (this.signKey instanceof SecretKey) {
                jwtBuilder.signWith(this.signKey);
            } else if (this.signKey instanceof java.security.PrivateKey) {
                jwtBuilder.signWith(this.signKey);
            }
        } else {
            jwtBuilder.signWith(SECRET_KEY);
        }

        // Build and return the compact JWS string
        return jwtBuilder.compact();
    }

    /**
     * Parses the given JWS signed compact JWT, returning the claims.
     * If this method returns without throwing an exception, the token can be
     * trusted.
     *
     * @param compactToken The JWT to be parsed
     * @return The claims contained in the JWT
     * @throws ExpiredJwtException      If the token is expired
     * @throws UnsupportedJwtException  If the token is unsupported
     * @throws MalformedJwtException    If the token is malformed
     * @throws IllegalArgumentException If the token is invalid
     */
    public Jws<Claims> parseToken(final String compactToken)
            throws ExpiredJwtException,
            UnsupportedJwtException,
            MalformedJwtException,
            IllegalArgumentException {

        // Validate token against TokenGuard prior to expensive cryptographic operations
        if (this.tokenGuard != null && this.tokenGuard.isEnabled()) {
            TokenGuard.ValidationResult result = this.tokenGuard.validate(compactToken, TokenGuard.TokenType.JWT);
            if (!result.isValid()) {
                if (result.getStatus() == TokenGuard.Status.BLOCKED) {
                    // A JwtException subclass so existing callers (which catch JwtException) reject
                    // the token as an authentication failure instead of failing with an unchecked error.
                    throw new BlockedTokenException("Token blocked by policy: " + result.getMessage());
                }
                throw new MalformedJwtException("Token validation failed (" + result.getStatus() + "): " + result.getMessage());
            }
        }

        // Initialize the JWT parser
        JwtParserBuilder parser = Jwts.parser();
        // Disable built-in JWT compression codecs (DEF/GZIP) to mitigate unbounded decompression (CVE-2026-142242)
        parser.zip().clear().and();

        // Set the signing key for the parser
        if (this.verifyKey != null) {
            if (this.verifyKey instanceof SecretKey) {
                parser.verifyWith((SecretKey) this.verifyKey);
            } else if (this.verifyKey instanceof java.security.PublicKey) {
                parser.verifyWith((java.security.PublicKey) this.verifyKey);
            }
        } else {
            parser.verifyWith(SECRET_KEY);
        }

        parser.clockSkewSeconds(this.clockSkew);

        // Parse the JWT and return the claims
        return parser.build().parseSignedClaims(compactToken);
    }
}