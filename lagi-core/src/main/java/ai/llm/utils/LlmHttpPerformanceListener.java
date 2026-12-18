package ai.llm.utils;

import okhttp3.*;
import okio.BufferedSink;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;

import javax.net.SocketFactory;
import java.io.IOException;
import java.net.*;
import java.util.List;
import java.util.concurrent.TimeUnit;

/** Per outbound call. Only render a summary for a slow first response or a failure. */
final class LlmHttpPerformanceListener extends EventListener {
    private static final Logger LOG = LoggerFactory.getLogger(OpenAiApiUtil.class);
    private static final long SLOW_MS = 3000;
    private final String requestId;
    private final String traceId = MDC.get(CompletionDiagnostics.TRACE_KEY);
    private final String model;
    private final String host;
    private final boolean stream;
    private long start, dnsStart, tcpStart, tcpEnd, tlsStart, writeStart, writeEnd, headersEnd;
    private long dnsMs = -1, tcpMs = -1, tlsMs = -1, secureSetupMs = -1;
    private long writeMs = -1, headersMs = -1, firstEventMs = -1;
    private String remoteIp = "-", reused = "unknown";
    private int port = -1, attempts, status = -1;
    private StringBuilder routes;
    private boolean reported;

    LlmHttpPerformanceListener(String requestId, String model, HttpUrl url, boolean stream) {
        this.requestId = requestId;
        this.model = model;
        this.host = url.host();
        this.stream = stream;
    }

    void start() {
        start = System.nanoTime();
    }

    long elapsedMs() {
        return CompletionDiagnostics.elapsedMs(start);
    }

    private static long ms(long since, long until) {
        return since == 0 || until == 0 ? -1 : TimeUnit.NANOSECONDS.toMillis(until - since);
    }

    @Override public void dnsStart(Call call, String name) {
        dnsStart = System.nanoTime();
    }

    @Override public void dnsEnd(Call call, String name, List<InetAddress> addresses) {
        dnsMs = CompletionDiagnostics.elapsedMs(dnsStart);
    }

    private void connecting(InetSocketAddress address) {
        if (attempts > 0 && attempts <= 3) {
            if (routes == null) routes = new StringBuilder();
            routes.append(remoteIp).append('/').append(tcpMs).append("ms,");
        }
        attempts++;
        remoteIp = address.getAddress() == null ? "-" : address.getAddress().getHostAddress();
        reused = "false";
        port = -1;
        tcpEnd = tlsStart = writeStart = writeEnd = headersEnd = 0;
        tlsMs = tcpMs = secureSetupMs = writeMs = headersMs = -1;
        tcpStart = System.nanoTime();
    }

    @Override public void connectStart(Call call, InetSocketAddress address, Proxy proxy) {
        connecting(address);
    }

    @Override public void secureConnectStart(Call call) {
        tlsStart = System.nanoTime();
        tcpMs = ms(tcpStart, tlsStart);
    }

    @Override public void secureConnectEnd(Call call, Handshake handshake) {
        tlsMs = CompletionDiagnostics.elapsedMs(tlsStart);
    }

    @Override public void connectEnd(Call call, InetSocketAddress address, Proxy proxy, Protocol protocol) {
        if (tlsStart == 0) tcpMs = CompletionDiagnostics.elapsedMs(tcpStart);
    }

    @Override public void connectFailed(Call call, InetSocketAddress address, Proxy proxy, Protocol protocol, IOException e) {
        if (tlsStart == 0) tcpMs = CompletionDiagnostics.elapsedMs(tcpStart);
        else if (tlsMs < 0) tlsMs = CompletionDiagnostics.elapsedMs(tlsStart);
    }

    @Override public void connectionAcquired(Call call, Connection connection) {
        Socket socket = connection.socket();
        port = socket.getLocalPort();
        if (socket.getInetAddress() != null) remoteIp = socket.getInetAddress().getHostAddress();
        if (attempts == 0 && connection.route().proxy().type() == Proxy.Type.DIRECT) reused = "true";
        if (stream && tcpEnd != 0 && connection.handshake() != null) {
            // Includes TLS, verification, protocol negotiation and HTTP/2 setup.
            secureSetupMs = CompletionDiagnostics.elapsedMs(tcpEnd);
        }
    }

    @Override public void requestHeadersStart(Call call) {
        writeStart = System.nanoTime();
        writeEnd = headersEnd = 0;
        status = -1;
        headersMs = writeMs = -1;
    }

    @Override public void requestBodyEnd(Call call, long bytes) {
        writeEnd = System.nanoTime();
        writeMs = ms(writeStart, writeEnd);
    }

    @Override public void responseHeadersEnd(Call call, Response response) {
        headersEnd = System.nanoTime();
        status = response.code();
        headersMs = ms(writeEnd, headersEnd);
    }

    void firstEvent(long elapsed, String completionId) {
        firstEventMs = elapsed;
        if (elapsed >= SLOW_MS) report(null, completionId);
    }

    void headers() {
        if (ms(start, headersEnd) >= SLOW_MS) report(null, null);
    }

    void failure(Throwable error, Response response, Integer mappedCode) {
        if (response != null) status = response.code();
        String reason = error == null ? "http_or_stream_error" : error.getClass().getSimpleName();
        if (mappedCode != null) reason += " mappedCode=" + mappedCode;
        if (error != null && error.getCause() != null) reason += " cause=" + error.getCause().getClass().getSimpleName();
        report(reason, null);
    }

    private void report(String error, String completionId) {
        if (reported) return;
        reported = true;
        try {
            String summary = "[LLM_HTTP_PERF] traceId=" + CompletionDiagnostics.safeId(traceId)
                    + " requestId=" + CompletionDiagnostics.safeId(requestId)
                    + " completionId=" + CompletionDiagnostics.safeId(completionId)
                    + " model=" + model + " stream=" + stream
                    + " host=" + host + " remoteIp=" + remoteIp + " localPort=" + port
                    + " reused=" + reused + " attempts=" + attempts
                    + (routes == null ? "" : " priorTcp=" + routes)
                    + " dnsMs=" + dnsMs + " tcpMs=" + tcpMs + " tlsMs=" + tlsMs
                    + (stream ? " secureSetupMs=" + secureSetupMs : "")
                    + " writeMs=" + writeMs + " headersMs=" + headersMs
                    + " toHeadersMs=" + ms(start, headersEnd) + " firstEventMs=" + firstEventMs
                    + " elapsedMs=" + elapsedMs() + " status=" + status;
            if (error == null) LOG.warn("{}", summary);
            else LOG.error("{} error={}", summary, error);
        } catch (RuntimeException ignored) {
            // Diagnostics must never change the result of a model request.
        }
    }

    // OkHttp 4.12 RealEventSource.connect replaces the EventListener with NONE.
    // Scope socket/DNS measurements to the dispatcher thread only during proceed().
    // Shared factories must not retain per-request state in pooled connections.
    private static final ThreadLocal<LlmHttpPerformanceListener> ACTIVE = new ThreadLocal<>();
    private static final Dns DNS = name -> {
        LlmHttpPerformanceListener p = ACTIVE.get();
        if (p == null) return Dns.SYSTEM.lookup(name);
        p.dnsStart(null, name);
        try {
            return Dns.SYSTEM.lookup(name);
        } finally {
            p.dnsMs = CompletionDiagnostics.elapsedMs(p.dnsStart);
        }
    };

    private static final SocketFactory SOCKETS = new SocketFactory() {
        @Override public Socket createSocket() {
            return new Socket() {
                @Override public void connect(SocketAddress address, int timeout) throws IOException {
                    LlmHttpPerformanceListener p = ACTIVE.get();
                    if (p == null || !(address instanceof InetSocketAddress)) {
                        super.connect(address, timeout);
                        return;
                    }
                    p.connecting((InetSocketAddress) address);
                    try {
                        super.connect(address, timeout);
                    } finally {
                        p.tcpEnd = System.nanoTime();
                        p.tcpMs = ms(p.tcpStart, p.tcpEnd);
                    }
                }
            };
        }
        @Override public Socket createSocket(String host, int port) throws IOException {
            return new Socket(host, port);
        }
        @Override public Socket createSocket(InetAddress address, int port) throws IOException {
            return new Socket(address, port);
        }
        @Override public Socket createSocket(String host, int port, InetAddress local, int bindPort) throws IOException {
            return new Socket(host, port, local, bindPort);
        }
        @Override public Socket createSocket(InetAddress address, int port, InetAddress local, int bindPort) throws IOException {
            return new Socket(address, port, local, bindPort);
        }
    };

    OkHttpClient observeStream(OkHttpClient client) {
        return client.newBuilder().dns(DNS).socketFactory(SOCKETS)
                .addInterceptor(chain -> {
                    ACTIVE.set(this);
                    try {
                        return chain.proceed(chain.request());
                    } finally {
                        ACTIVE.remove();
                    }
                })
                .addNetworkInterceptor(chain -> {
                    connectionAcquired(chain.call(), chain.connection());
                    requestHeadersStart(chain.call());
                    Response response = chain.proceed(chain.request());
                    responseHeadersEnd(chain.call(), response);
                    return response;
                }).build();
    }

    // The original body is the repeatable JSON byte array created by OpenAiApiUtil.
    RequestBody observeBody(RequestBody body) {
        return new RequestBody() {
            @Override public MediaType contentType() { return body.contentType(); }
            @Override public long contentLength() throws IOException { return body.contentLength(); }
            @Override public void writeTo(BufferedSink sink) throws IOException {
                body.writeTo(sink);
                requestBodyEnd(null, 0);
            }
        };
    }
}
