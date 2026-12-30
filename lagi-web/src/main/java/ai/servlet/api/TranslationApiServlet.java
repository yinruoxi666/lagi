package ai.servlet.api;

import ai.servlet.BaseServlet;
import ai.translation.TranslationService;

import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;

/**
 * Translation gateway endpoint. Callers send OpenAI-compatible chat payloads
 * with {@code translation_options}; provider credentials stay in Lagi.
 */
public class TranslationApiServlet extends BaseServlet {
    private static final long serialVersionUID = 1L;
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;

    private final TranslationService translationService = new TranslationService();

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
            resp.getWriter().write("{\"error\":\"translation request too large\"}");
            return;
        }
        TranslationService.Result result = translationService.translate(body);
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
