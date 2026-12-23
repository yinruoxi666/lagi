package ai.servlet.api;

import ai.config.ContextLoader;

import javax.servlet.http.HttpServlet;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;

public class ReadinessServlet extends HttpServlet {
    static final String LLM_INITIALIZED = ReadinessServlet.class.getName() + ".llmInitialized";

    @Override
    protected void doGet(HttpServletRequest request, HttpServletResponse response) throws IOException {
        boolean ready = Boolean.TRUE.equals(getServletContext().getAttribute(LLM_INITIALIZED))
                && ContextLoader.isSiteConfigLoaded();
        response.setStatus(ready ? HttpServletResponse.SC_OK : HttpServletResponse.SC_SERVICE_UNAVAILABLE);
        response.setContentType("application/json");
        response.setHeader("Cache-Control", "no-store");
        response.getWriter().write(ready ? "{\"status\":\"UP\"}" : "{\"status\":\"DOWN\"}");
    }
}
