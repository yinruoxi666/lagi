package ai.servlet.api;

import ai.decision.DecisionService;
import ai.servlet.BaseServlet;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Decision-model gateway endpoint. Callers send the Bailian decision request
 * body ({@code model}, {@code state}, {@code questions}); provider credentials
 * stay in Lagi.
 */
public class DecisionApiServlet extends BaseServlet {
    private static final long serialVersionUID = 1L;
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;

    private final DecisionService decisionService = new DecisionService();

    @Override
    protected void doPost(HttpServletRequest req, HttpServletResponse resp) throws ServletException, IOException {
        req.setCharacterEncoding("UTF-8");
        resp.setCharacterEncoding("UTF-8");
        resp.setHeader("Content-Type", "application/json;charset=utf-8");
        String body;
        try {
            body = readLimited(req.getInputStream(), MAX_REQUEST_BYTES);
        } catch (RequestBodyTooLarge e) {
            resp.setStatus(HttpServletResponse.SC_REQUEST_ENTITY_TOO_LARGE);
            resp.getWriter().write("{\"error\":\"decision request too large\"}");
            return;
        }
        DecisionService.Result result = decisionService.evaluate(body);
        resp.setStatus(result.getStatus());
        resp.getWriter().write(result.getBody());
    }

    private static String readLimited(InputStream input, int maxBytes) throws IOException, RequestBodyTooLarge {
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        int total = 0;
        int read;
        while ((read = input.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new RequestBodyTooLarge();
            }
            output.write(buffer, 0, read);
        }
        return new String(output.toByteArray(), StandardCharsets.UTF_8);
    }

    private static final class RequestBodyTooLarge extends Exception {
        private static final long serialVersionUID = 1L;
    }
}
