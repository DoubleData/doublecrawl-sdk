package com.doublecrawl;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiTimeoutException;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.ProxySelector;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SNIMatcher;
import javax.net.ssl.SNIServerName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLPeerUnverifiedException;
import javax.net.ssl.SSLServerSocket;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.StandardConstants;
import okhttp3.Dns;
import okhttp3.HttpUrl;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.SocketPolicy;
import okhttp3.tls.HandshakeCertificates;
import okhttp3.tls.HeldCertificate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** One exchange with the service, by hostname or to a router node, over real sockets. */
class WireTest {
    private static final String KEY = "ddr_wire_test";
    private static final HeldCertificate ROOT =
            new HeldCertificate.Builder().certificateAuthority(0).build();

    /** Resolves every name to 127.0.0.1. */
    private static final Dns LOCAL =
            host -> List.of(InetAddress.getByAddress(host, new byte[] {127, 0, 0, 1}));

    private final List<AutoCloseable> closing = new ArrayList<>();

    @AfterEach
    void close() throws Exception {
        for (AutoCloseable c : closing) {
            c.close();
        }
    }

    /** A client of the SDK's kind that trusts {@link #ROOT}. */
    private static OkHttpClient trusting() {
        HandshakeCertificates trust =
                new HandshakeCertificates.Builder()
                        .addTrustedCertificate(ROOT.certificate())
                        .build();
        return new OkHttpClient.Builder()
                .sslSocketFactory(trust.sslSocketFactory(), trust.trustManager())
                .readTimeout(Duration.ZERO)
                .followRedirects(false)
                .retryOnConnectionFailure(false)
                .build();
    }

    private static HandshakeCertificates serving(String san) {
        HeldCertificate cert =
                new HeldCertificate.Builder().addSubjectAlternativeName(san).signedBy(ROOT).build();
        return new HandshakeCertificates.Builder().heldCertificate(cert).build();
    }

    /** A TLS server that records the SNI and the request head of each connection. */
    private final class TlsServer {
        final List<String> sni = Collections.synchronizedList(new ArrayList<>());
        final List<String> heads = Collections.synchronizedList(new ArrayList<>());
        final SSLServerSocket socket;

        TlsServer(String san) throws IOException {
            socket =
                    (SSLServerSocket)
                            serving(san)
                                    .sslContext()
                                    .getServerSocketFactory()
                                    .createServerSocket(0, 50, InetAddress.getLoopbackAddress());
            SSLParameters params = socket.getSSLParameters();
            params.setSNIMatchers(
                    List.of(
                            new SNIMatcher(StandardConstants.SNI_HOST_NAME) {
                                @Override
                                public boolean matches(SNIServerName name) {
                                    sni.add(((SNIHostName) name).getAsciiName());
                                    return true;
                                }
                            }));
            socket.setSSLParameters(params);
            closing.add(socket);
            Thread loop = new Thread(this::serve, "tls-server");
            loop.setDaemon(true);
            loop.start();
        }

        int port() {
            return socket.getLocalPort();
        }

        private void serve() {
            while (!socket.isClosed()) {
                try (SSLSocket s = (SSLSocket) socket.accept()) {
                    BufferedReader in =
                            new BufferedReader(
                                    new InputStreamReader(
                                            s.getInputStream(), StandardCharsets.ISO_8859_1));
                    StringBuilder head = new StringBuilder();
                    for (String line = in.readLine();
                            line != null && !line.isEmpty();
                            line = in.readLine()) {
                        head.append(line).append('\n');
                    }
                    heads.add(head.toString());
                    OutputStream out = s.getOutputStream();
                    out.write(
                            ("HTTP/1.1 200 OK\r\nX-DD-Answered-By: target\r\n"
                                            + "Content-Length: 2\r\nConnection: close\r\n\r\nok")
                                    .getBytes(StandardCharsets.ISO_8859_1));
                    out.flush();
                } catch (IOException e) {
                    // a client that gave up on the handshake; serve the next
                }
            }
        }
    }

    private Wire wire(OkHttpClient http, String base) {
        return new Wire(http, HttpUrl.get(base));
    }

    private static Request get(String url) {
        return new Request.Builder().url(url).build();
    }

    private static Response exchange(Wire wire, String ip, String url, long limitMs)
            throws Route.Failure {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        return wire.exchange(ip, get(url), deadline, Duration.ofSeconds(30), limitMs);
    }

    @Test
    void testTlsToANodeChecksTheBaseHost() throws Exception {
        TlsServer server = new TlsServer("api.test");
        String base = "https://api.test:" + server.port() + "/";
        Response response = exchange(wire(trusting(), base), "127.0.0.1", base + "request", 5_000);
        assertEquals("ok", response.body().string());
        assertEquals(List.of("api.test"), server.sni);
        assertTrue(
                server.heads.get(0).contains("Host: api.test:" + server.port() + "\n"),
                server.heads.get(0));
    }

    @Test
    void testTlsCertificateForAnotherNameFailsAsConnect() throws Exception {
        TlsServer server = new TlsServer("other.test");
        String base = "https://api.test:" + server.port() + "/";
        Route.Failure f =
                assertThrows(
                        Route.Failure.class,
                        () -> exchange(wire(trusting(), base), "127.0.0.1", base, 5_000));
        assertEquals(Route.Kind.CONNECT, f.kind);
        assertTrue(
                f.error().getCause() instanceof SSLPeerUnverifiedException, f.error().toString());
        assertFalse(Retries.retryable(f.error(), "GET"), "a rejected certificate is not retried");
    }

    @Test
    void testTlsWithAnIpBaseChecksTheBaseIp() throws Exception {
        TlsServer server = new TlsServer("192.0.2.1");
        String base = "https://192.0.2.1:" + server.port() + "/";
        Response response = exchange(wire(trusting(), base), "127.0.0.1", base, 5_000);
        assertEquals("ok", response.body().string());
        assertEquals(List.of(), server.sni, "no SNI for an IP address");
    }

    @Test
    void testTlsWithAnIpBaseRejectsACertificateForTheNodeIp() throws Exception {
        TlsServer server = new TlsServer("127.0.0.1");
        String base = "https://192.0.2.1:" + server.port() + "/";
        Route.Failure f =
                assertThrows(
                        Route.Failure.class,
                        () -> exchange(wire(trusting(), base), "127.0.0.1", base, 5_000));
        assertEquals(Route.Kind.CONNECT, f.kind);
        assertTrue(
                f.error().getCause() instanceof SSLPeerUnverifiedException, f.error().toString());
    }

    /** Accepts connections and never says a word; returns what each connection's read saw. */
    private List<CompletableFuture<Integer>> silent(ServerSocket socket) {
        List<CompletableFuture<Integer>> reads = Collections.synchronizedList(new ArrayList<>());
        Thread loop =
                new Thread(
                        () -> {
                            while (!socket.isClosed()) {
                                try {
                                    Socket s = socket.accept();
                                    closing.add(s);
                                    CompletableFuture<Integer> read = new CompletableFuture<>();
                                    reads.add(read);
                                    InputStream in = s.getInputStream();
                                    // The ClientHello, then whatever comes next: -1 once closed.
                                    byte[] buffer = new byte[65536];
                                    int n = 0;
                                    while (n >= 0) {
                                        n = in.read(buffer);
                                        if (n < 0) {
                                            read.complete(n);
                                        }
                                    }
                                } catch (IOException e) {
                                    // closed
                                }
                            }
                        });
        loop.setDaemon(true);
        loop.start();
        return reads;
    }

    @Test
    void testConnectLimitEndsAHungHandshakeToANode() throws Exception {
        ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        closing.add(socket);
        List<CompletableFuture<Integer>> reads = silent(socket);
        String base = "https://api.test:" + socket.getLocalPort() + "/";
        long start = System.nanoTime();
        Route.Failure f =
                assertThrows(
                        Route.Failure.class,
                        () -> exchange(wire(trusting(), base), "127.0.0.1", base, 300));
        long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        assertEquals(Route.Kind.CONNECT, f.kind);
        assertTrue(ms >= 250 && ms < 3_000, "cut at the limit, took " + ms);
        assertTrue(
                f.error().getMessage().contains("not connected within 300 ms"),
                f.error().getMessage());
        assertEquals(
                -1,
                reads.get(0).get(2, TimeUnit.SECONDS),
                "the handshake was stopped, not left running");
    }

    @Test
    void testConnectLimitByHostnameIsAConnectionError() throws Exception {
        ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        closing.add(socket);
        silent(socket);
        String base = "https://localhost:" + socket.getLocalPort() + "/";
        Route.Failure f =
                assertThrows(
                        Route.Failure.class,
                        () -> exchange(wire(trusting(), base), null, base, 300));
        assertEquals(ApiConnectionException.class, f.error().getClass());
    }

    @Test
    void testHostnamePathConnectsWithinFiveSeconds() throws Exception {
        ServerSocket socket = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
        closing.add(socket);
        silent(socket);
        try (DoubleCrawl client =
                DoubleCrawl.builder()
                        .apiKey(KEY)
                        .baseUrl("https://localhost:" + socket.getLocalPort())
                        .maxRetries(0)
                        .build()) {
            long start = System.nanoTime();
            ApiConnectionException e =
                    assertThrows(
                            ApiConnectionException.class,
                            () -> client.fetch("https://example.com/"));
            long ms = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
            assertFalse(e instanceof ApiTimeoutException, e.toString());
            assertTrue(ms >= 4_500 && ms < 8_000, "5 s connect limit, took " + ms);
        }
    }

    @Test
    void testConnectLimitOnAnUnroutableNode() {
        String base = "https://api.test:443/";
        long start = System.nanoTime();
        Route.Failure f =
                assertThrows(
                        Route.Failure.class,
                        () -> exchange(wire(trusting(), base), "10.255.255.1", base, 300));
        assertEquals(Route.Kind.CONNECT, f.kind);
        assertTrue(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start) < 3_000);
    }

    private MockWebServer server() throws IOException {
        MockWebServer server = new MockWebServer();
        server.start(InetAddress.getLoopbackAddress(), 0);
        closing.add(server);
        return server;
    }

    @Test
    void testResetAfterTheRequestWasWritten() throws Exception {
        MockWebServer server = server();
        server.enqueue(new MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AFTER_REQUEST));
        String base = "http://api.test:" + server.getPort() + "/";
        Route.Failure f =
                assertThrows(
                        Route.Failure.class,
                        () -> exchange(wire(trusting(), base), "127.0.0.1", base, 5_000));
        assertEquals(Route.Kind.RESET, f.kind);
    }

    private static MockResponse delivered() {
        return new MockResponse()
                .addHeader("X-DD-Answered-By", "target")
                .addHeader("X-DD-Target-Outcome", "delivered")
                .setBody("ok");
    }

    @Test
    void testPoolsPerNodeAndClient() throws Exception {
        MockWebServer server = server();
        for (int i = 0; i < 4; i++) {
            server.enqueue(delivered());
        }
        String base = "http://api.test:" + server.getPort();
        OkHttpClient shared = new OkHttpClient.Builder().dns(LOCAL).build();
        try (DoubleCrawl routed =
                        DoubleCrawl.builder()
                                .apiKey(KEY)
                                .baseUrl(base)
                                .nodes(List.of("127.0.0.1"))
                                .httpClient(shared)
                                .build();
                DoubleCrawl other =
                        DoubleCrawl.builder()
                                .apiKey(KEY)
                                .baseUrl(base)
                                .nodes(List.of("127.0.0.1"))
                                .httpClient(shared)
                                .build();
                DoubleCrawl plain =
                        DoubleCrawl.builder()
                                .apiKey(KEY)
                                .baseUrl(base)
                                .nodes(List.of())
                                .httpClient(shared)
                                .build()) {
            routed.fetch("https://example.com/");
            routed.fetch("https://example.com/");
            other.fetch("https://example.com/");
            plain.fetch("https://example.com/");
        } finally {
            shared.dispatcher().executorService().shutdown();
            shared.connectionPool().evictAll();
        }
        List<Integer> sequence = new ArrayList<>();
        for (int i = 0; i < 4; i++) {
            RecordedRequest r = server.takeRequest(1, TimeUnit.SECONDS);
            assertEquals("api.test:" + server.getPort(), r.getHeader("Host"));
            sequence.add(r.getSequenceNumber());
        }
        assertEquals(List.of(0, 1, 0, 0), sequence, "reused within a client, never across");
    }

    @Test
    void testIpBaseKeepsOnePoolPerNode() throws Exception {
        // Two node addresses that both reach this host: 127.0.0.1 and 0.0.0.0.
        MockWebServer server = new MockWebServer();
        server.start(InetAddress.getByName("0.0.0.0"), 0);
        closing.add(server);
        for (int i = 0; i < 3; i++) {
            server.enqueue(delivered());
        }
        String base = "http://192.0.2.1:" + server.getPort() + "/";
        Wire wire = wire(new OkHttpClient(), base);
        exchange(wire, "127.0.0.1", base, 5_000).close();
        exchange(wire, "0.0.0.0", base, 5_000).close();
        exchange(wire, "127.0.0.1", base, 5_000).close();
        List<Integer> sequence = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            sequence.add(server.takeRequest(1, TimeUnit.SECONDS).getSequenceNumber());
        }
        assertEquals(List.of(0, 0, 1), sequence, "a send to one node never rides another's");
    }

    @Test
    void testNodesOverHttpSendToTheNodeWithTheBaseHost() throws Exception {
        MockWebServer server = server();
        server.enqueue(delivered());
        try (DoubleCrawl client =
                DoubleCrawl.builder()
                        .apiKey(KEY)
                        .baseUrl("http://api.test:" + server.getPort())
                        .nodes(List.of("127.0.0.1"))
                        .build()) {
            assertEquals("ok", client.fetch("https://example.com/").text());
        }
        RecordedRequest r = server.takeRequest();
        assertEquals("/request", r.getPath());
        assertEquals("api.test:" + server.getPort(), r.getHeader("Host"));
    }

    @Test
    void testNodesRequest() throws Exception {
        HandshakeCertificates certs = serving("api.test");
        MockWebServer server = server();
        server.useHttps(certs.sslSocketFactory(), false);
        server.setProtocols(List.of(Protocol.HTTP_1_1));
        server.setDispatcher(
                new Dispatcher() {
                    @Override
                    public MockResponse dispatch(RecordedRequest request) {
                        if ("/nodes".equals(request.getPath())) {
                            return new MockResponse()
                                    .setBody("{\"nodes\":[{\"ip\":\"127.0.0.1\"}]}");
                        }
                        return delivered();
                    }
                });
        OkHttpClient http = trusting().newBuilder().dns(LOCAL).build();
        try (DoubleCrawl client =
                DoubleCrawl.builder()
                        .apiKey(KEY)
                        .baseUrl("https://api.test:" + server.getPort())
                        .httpClient(http)
                        .build()) {
            assertTrue(client.routes());
            client.fetch("https://example.com/");
            synchronized (client.route) {
                client.route.nodes.lastRefresh = Route.now() - NodeSet.STEADY_REFRESH_MS;
            }
            client.fetch("https://example.com/");
            RecordedRequest nodes = null;
            for (int i = 0; i < 3 && nodes == null; i++) {
                RecordedRequest r = server.takeRequest(5, TimeUnit.SECONDS);
                if (r != null && "/nodes".equals(r.getPath())) {
                    nodes = r;
                }
            }
            assertNotNull(nodes, "no GET /nodes");
            assertEquals("GET", nodes.getMethod());
            assertEquals("Bearer " + KEY, nodes.getHeader("Authorization"));
            assertEquals("api.test:" + server.getPort(), nodes.getHeader("Host"));
        }
    }

    @Test
    void testS17WhenRoutingApplies() {
        assertTrue(routes("https://api.doublecrawl.com", null, null));
        assertFalse(routes("https://api.doublecrawl.com", List.of(), null));
        assertFalse(routes("http://api.doublecrawl.com", null, null));
        assertTrue(routes("http://api.doublecrawl.com", List.of("192.0.2.1"), null));
        assertFalse(routes("https://192.0.2.1", null, null));
        assertFalse(routes("https://[::1]", null, null));
        assertFalse(routes("https://localhost", null, null));
        OkHttpClient proxied =
                new OkHttpClient.Builder()
                        .proxy(
                                new Proxy(
                                        Proxy.Type.HTTP,
                                        InetSocketAddress.createUnresolved("proxy.test", 8080)))
                        .build();
        assertFalse(routes("https://api.doublecrawl.com", null, proxied));
        assertFalse(routes("https://api.doublecrawl.com", List.of("192.0.2.1"), proxied));
        OkHttpClient selected =
                new OkHttpClient.Builder()
                        .proxySelector(
                                new ProxySelector() {
                                    @Override
                                    public List<Proxy> select(URI uri) {
                                        return List.of(
                                                new Proxy(
                                                        Proxy.Type.SOCKS,
                                                        InetSocketAddress.createUnresolved(
                                                                "proxy.test", 1080)));
                                    }

                                    @Override
                                    public void connectFailed(
                                            URI uri, SocketAddress sa, IOException ioe) {}
                                })
                        .build();
        assertFalse(routes("https://api.doublecrawl.com", null, selected));
    }

    private static boolean routes(String base, List<String> nodes, OkHttpClient http) {
        DoubleCrawl.Builder b = DoubleCrawl.builder().apiKey(KEY).baseUrl(base).nodes(nodes);
        if (http != null) {
            b.httpClient(http);
        }
        try (DoubleCrawl client = b.build()) {
            return client.routes();
        }
    }

    @Test
    void testNodesMustBeIpv4() {
        for (List<String> nodes :
                List.of(
                        List.of("::1"),
                        List.of("10.0.0.256"),
                        List.of("api.doublecrawl.com"),
                        List.of(" 10.0.0.1"),
                        Collections.<String>singletonList(null))) {
            assertThrows(
                    com.doublecrawl.errors.ConfigurationException.class,
                    () -> DoubleCrawl.builder().nodes(nodes).build(),
                    String.valueOf(nodes));
        }
    }
}
