package io.github.shariquefaizi.shadowfork.mcp;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Listening on 127.0.0.1 does not keep web pages out: with DNS rebinding a browser can be made to send a request
 * from any site to this server. Such a request still names that site in Host and Origin, so both are checked.
 */
@Component
public class LocalOriginFilter extends OncePerRequestFilter {

    private static final Pattern HOST = Pattern.compile("(\\[[^\\]]*\\]|[^:\\[\\]]*)(:\\d*)?");

    private final Set<String> allowed;

    public LocalOriginFilter(
            @Value("${shadowfork.http.allowed-hosts:localhost,127.0.0.1,[::1]}") List<String> allowedHosts) {
        this.allowed = allowedHosts.stream().map(LocalOriginFilter::lower).collect(Collectors.toUnmodifiableSet());
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String origin = request.getHeader("Origin");
        if (!isAllowedHost(request.getHeader("Host")) || origin != null && !isAllowedOrigin(origin)) {
            response.sendError(HttpServletResponse.SC_FORBIDDEN, "Host or Origin is not allowed");
            return;
        }
        chain.doFilter(request, response);
    }

    private boolean isAllowedHost(String header) {
        if (header == null) {
            return false;
        }
        var matcher = HOST.matcher(header);
        return matcher.matches() && allowed.contains(lower(matcher.group(1)));
    }

    private boolean isAllowedOrigin(String origin) {
        try {
            String host = URI.create(origin).getHost();
            return host != null && allowed.contains(lower(host));
        } catch (IllegalArgumentException malformed) {
            return false;
        }
    }

    private static String lower(String text) {
        return text.strip().toLowerCase(Locale.ROOT);
    }
}
