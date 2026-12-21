package vn.edu.uet.cinema.config.ratelimiter;

import java.io.IOException;
import java.time.Duration;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import vn.edu.uet.cinema.config.ratelimiter.RateLimiter.Policy;

import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;
import org.springframework.web.filter.OncePerRequestFilter;

public class RateLimitFilter extends OncePerRequestFilter {

    private static final Policy LOGIN_IP_POLICY = 
        new Policy("login-ip", 10, Duration.ofMinutes(1));
    private static final Policy RESEND_VERIFICATION_IP_POLICY =
        new Policy("resend-verification-ip", 5, Duration.ofMinutes(1));
    private static final Policy DEFAULT_IP_POLICY = 
        new Policy("api-ip", 120, Duration.ofMinutes(1));
    private static final Policy DEFAULT_ACCOUNT_POLICY =
        new Policy("api-account", 90, Duration.ofMinutes(1));
    private static final Policy SEAT_HOLD_IP_POLICY =
        new Policy("hold-ip", 20, Duration.ofMinutes(1));

    private final RateLimiter rateLimiter;

    public RateLimitFilter(RateLimiter rateLimiter) {
        this.rateLimiter = rateLimiter;
    }

    @Override
    protected void doFilterInternal(
        HttpServletRequest request,
        HttpServletResponse response,
        FilterChain filterChain
    ) throws ServletException, IOException {

        String path = requestPath(request);
        String method = request.getMethod();
        String ip = request.getRemoteAddr();

        if (!path.startsWith("/api/")) {
            filterChain.doFilter(request, response);
            return;
        }

        // Rate limit flag
        boolean allowed;
        
        // =============== Login / resend-verification requests rate limit
        if (method.equals("POST") && path.equals("/api/auth/login")) {
            allowed = rateLimiter.allow(LOGIN_IP_POLICY, ip);
        } else if (method.equals("POST") && path.equals("/api/auth/resend-verification")) {
            allowed = rateLimiter.allow(RESEND_VERIFICATION_IP_POLICY, ip);
        } else {
            allowed = rateLimiter.allow(DEFAULT_IP_POLICY, ip);
        }

        if (!allowed) {
            reject(response);
            return;
        }

        // =============== Seat hold requests rate limit
        if (method.equals("POST") && path.equals("/api/bookings")) {
            allowed = rateLimiter.allow(SEAT_HOLD_IP_POLICY, ip);
        } 

        if (!allowed) {
            reject(response);
            return;
        }

        // =============== Apply an additional limit to authenticated requests
        Authentication authentication = SecurityContextHolder.getContext().getAuthentication();

        // If authentication is an instanceof JwtAuthenticationToken, rename it to jwtAuthentication and run the body.
        // authentication.isAuthenticated() can also be true for anonymous authentication (when a request arrives without a JWT token) 
        //      so check specifically for JwtAuthenticationToken which is created by JwtAuthenticationProvider on successful token validation.
        if (authentication instanceof JwtAuthenticationToken jwtAuthentication) {
            allowed = rateLimiter.allow(DEFAULT_ACCOUNT_POLICY, jwtAuthentication.getName());

            if (!allowed) {
                reject(response);
                return;
            }
        }

        filterChain.doFilter(request, response);
    }

    /**
     * Resolves the application-relative path from {@code getRequestURI()} rather than {@code getServletPath()}.
     * In {@code MockMvc}, {@code getServletPath()} defaults to {@code ""} instead of the route path, which previously
     * made {@code !path.startsWith("/api/")} skip rate limiting on all MockMvc requests; stripping {@code contextPath}
     * preserves the same {@code /api/...} matching under non-root deployments.
     */
    private static String requestPath(HttpServletRequest request) {
        // Full path from the request URL (without scheme/host/query string), e.g. "/cinema/api/auth/login" or "/api/auth/login".
        String uri = request.getRequestURI();
        // Base path prefix (where the app is mounted, e.g. "/cinema"), or "" when deployed at the root "/".
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            // Strip the prefix so "/cinema/api/auth/login" becomes "/api/auth/login" and matches our "/api/..." policies.
            return uri.substring(contextPath.length());
        }
        return uri;
    }

    private void reject(HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
        response.setHeader("Retry-After", "60");
        response.setContentType(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
        response.getWriter().write(
            """
            {"type":"about:blank","title":"Too Many Requests","status":429}
            """
        );
    }
}
