package org.tinystruct.net;

import org.tinystruct.ApplicationException;
import org.tinystruct.net.handlers.FileHandler;
import org.tinystruct.net.handlers.FTPHandler;
import org.tinystruct.net.handlers.HTTPHandler;
import org.tinystruct.system.Settings;

import java.net.URL;
import java.util.Collections;
import java.util.HashSet;
import java.util.Locale;
import java.util.Objects;
import java.util.Set;

public class URLHandlerFactory {

    public static final String ALLOWED_PROTOCOLS_SETTING = "net.allowed.protocols";
    private static final Set<String> DEFAULT_ALLOWED_PROTOCOLS = Set.of("http", "https");

    public static URLHandler getHandler(URL url) throws ApplicationException {
        Objects.requireNonNull(url, "URL cannot be null");
        String protocol = url.getProtocol().toLowerCase(Locale.ROOT);
        Set<String> allowed = resolveAllowedProtocols();
        if (!allowed.contains(protocol)) {
            throw new ApplicationException("Disallowed or unsupported URL protocol: " + protocol
                    + " (allowed: " + allowed + "; configure '" + ALLOWED_PROTOCOLS_SETTING + "' to override)");
        }
        switch (protocol) {
            case "http":
            case "https":
                return new HTTPHandler();
            case "ftp":
                return new FTPHandler();
            case "file":
                return new FileHandler();
            default:
                throw new ApplicationException("Unsupported protocol: " + protocol);
        }
    }

    static Set<String> resolveAllowedProtocols() {
        String configured = new Settings().get(ALLOWED_PROTOCOLS_SETTING);
        if (configured == null || configured.trim().isEmpty()) {
            return DEFAULT_ALLOWED_PROTOCOLS;
        }
        Set<String> protocols = new HashSet<>();
        for (String p : configured.split(",")) {
            String trimmed = p.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) {
                protocols.add(trimmed);
            }
        }
        return protocols.isEmpty() ? DEFAULT_ALLOWED_PROTOCOLS : Collections.unmodifiableSet(protocols);
    }
}
