package campfire;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpFilter;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import java.io.IOException;

/**
 * Serves Campfire before the Grails dispatcher. A cache hit never builds a Grails web request.
 * Set campfire.filter.enabled=false to send the same routes through CampfireController instead.
 */
public final class CampfireFilter extends HttpFilter {
    private final CampfireEngine engine;

    public CampfireFilter(CampfireEngine engine) {
        this.engine = engine;
    }

    @Override
    protected void doFilter(HttpServletRequest request, HttpServletResponse response, FilterChain chain) throws IOException, ServletException {
        if (!engine.handle(request, response)) {
            chain.doFilter(request, response);
        }
    }
}
