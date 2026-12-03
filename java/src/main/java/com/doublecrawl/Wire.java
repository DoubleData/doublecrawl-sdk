package com.doublecrawl;

import com.doublecrawl.errors.ApiConnectionException;
import com.doublecrawl.errors.ApiTimeoutException;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.net.SocketFactory;
import okhttp3.Call;
import okhttp3.HttpUrl;
import okhttp3.Interceptor;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * One HTTP exchange with the fetch API, by hostname or to one router node, with the connect (TLS
 * handshake included) bounded by its own limit.
 */
final class Wire {
    private static final int CONNECTING = 0;
    private static final int CONNECTED = 1;
    private static final int CUT = 2;

    /** Cuts connects that run past their limit, for every client. */
    private static final ScheduledThreadPoolExecutor TIMERS =
            new ScheduledThreadPoolExecutor(
                    1,
                    task -> {
                        Thread thread = new Thread(task, "doublecrawl-connect-limit");
                        thread.setDaemon(true);
                        return thread;
                    });

    static {
        TIMERS.setRemoveOnCancelPolicy(true);
    }

    /** The connect of one exchange, carried as a request tag: in progress, made, or cut. */
    private static final class ConnectLimit {
        final long ms;
        final AtomicInteger state = new AtomicInteger(CONNECTING);

        ConnectLimit(long ms) {
            this.ms = ms;
        }
    }

    private final HttpUrl base;
    private final OkHttpClient byHostname;
    private final Map<String, OkHttpClient> byNode = new ConcurrentHashMap<>();

    /**
     * @param http the client the SDK configured; its pool, dispatcher and interceptors are shared
     * @param base the fetch API base URL
     */
    Wire(OkHttpClient http, HttpUrl base) {
        this.base = base;
        OkHttpClient.Builder b =
                http.newBuilder().connectTimeout(Duration.ofMillis(NodeSet.CONNECT_TIMEOUT_MS));
        // The limit starts after the caller's own interceptors, so their time is not counted, and
        // ends at the first network interceptor, which OkHttp runs once connected.
        b.interceptors().add(Wire::arm);
        b.networkInterceptors().add(0, Wire::connected);
        byHostname = b.build();
    }

    /**
     * @return whether the client sends requests for the base URL through a proxy
     */
    boolean proxied() {
        Proxy proxy = byHostname.proxy();
        if (proxy != null) {
            return proxy.type() != Proxy.Type.DIRECT;
        }
        try {
            List<Proxy> proxies = byHostname.proxySelector().select(base.uri());
            return proxies != null && proxies.stream().anyMatch(p -> p.type() != Proxy.Type.DIRECT);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * Sends {@code request} and reads the whole answer, which is then held in memory.
     *
     * @param ip the router node to connect to; null for the base URL's hostname
     * @param deadline when the exchange ends, in {@link System#nanoTime()}
     * @param timeout the timeout that set {@code deadline}, for the error message
     * @param connectLimitMs the longest the connect may take, TLS handshake included
     * @throws Route.Failure when the exchange fails, with how
     */
    Response exchange(
            String ip, Request request, long deadline, Duration timeout, long connectLimitMs)
            throws Route.Failure {
        ConnectLimit limit = new ConnectLimit(connectLimitMs);
        Call call = client(ip).newCall(request.newBuilder().tag(ConnectLimit.class, limit).build());
        call.timeout().timeout(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        try (Response response = call.execute()) {
            ResponseBody body = response.body();
            return response.newBuilder()
                    .body(ResponseBody.create(body.bytes(), body.contentType()))
                    .build();
        } catch (IOException e) {
            IOException seen = e;
            if (limit.state.get() == CUT) {
                seen = new SocketTimeoutException("not connected within " + connectLimitMs + " ms");
                seen.initCause(e);
            }
            ApiConnectionException error =
                    Answers.transportError(seen, "the service", deadline, timeout);
            if (Thread.currentThread().isInterrupted()) {
                throw error;
            }
            Route.Kind kind;
            if (error instanceof ApiTimeoutException) {
                kind = Route.Kind.TIMEOUT;
            } else if (limit.state.get() != CONNECTED) {
                kind = Route.Kind.CONNECT;
            } else {
                kind = e instanceof SocketTimeoutException ? Route.Kind.TIMEOUT : Route.Kind.RESET;
            }
            throw new Route.Failure(kind, error);
        }
    }

    private OkHttpClient client(String ip) {
        return ip == null ? byHostname : byNode.computeIfAbsent(ip, this::forNode);
    }

    /**
     * A client whose connections all go to {@code ip}, while the URL, and with it {@code Host}, SNI
     * and the certificate check, stay the base host's. Its own {@code Dns} instance makes its pool
     * key ({@code Address}) unique, so its connections serve this node only.
     */
    private OkHttpClient forNode(String ip) {
        byte[] bytes = new byte[4];
        String[] octets = ip.split("\\.");
        for (int i = 0; i < 4; i++) {
            bytes[i] = (byte) Integer.parseInt(octets[i]);
        }
        OkHttpClient.Builder b =
                byHostname.newBuilder().dns(name -> List.of(InetAddress.getByAddress(name, bytes)));
        String host = base.host();
        if (host.indexOf(':') >= 0 || NodeSet.isIpv4(host)) {
            // OkHttp connects to an IP-literal host without asking the DNS; the DNS above still
            // keys the pool, since Address equality ignores the socket factory.
            b.socketFactory(new ToNode(bytes));
        }
        return b.build();
    }

    /** Sockets that connect to the node whatever address they are given, on its port. */
    private static final class ToNode extends SocketFactory {
        private final InetAddress node;

        ToNode(byte[] ip) {
            try {
                node = InetAddress.getByAddress(ip);
            } catch (UnknownHostException e) {
                throw new IllegalArgumentException(e);
            }
        }

        @Override
        public Socket createSocket() {
            return new Socket() {
                @Override
                public void connect(SocketAddress to, int timeout) throws IOException {
                    super.connect(
                            new InetSocketAddress(node, ((InetSocketAddress) to).getPort()),
                            timeout);
                }
            };
        }

        @Override
        public Socket createSocket(String host, int port) throws IOException {
            return connected(port);
        }

        @Override
        public Socket createSocket(String host, int port, InetAddress local, int localPort)
                throws IOException {
            return connected(port);
        }

        @Override
        public Socket createSocket(InetAddress host, int port) throws IOException {
            return connected(port);
        }

        @Override
        public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort)
                throws IOException {
            return connected(port);
        }

        private Socket connected(int port) throws IOException {
            Socket socket = createSocket();
            socket.connect(new InetSocketAddress(node, port));
            return socket;
        }
    }

    /** Cuts the call when it is not connected within its limit; that also stops the connect. */
    private static Response arm(Interceptor.Chain chain) throws IOException {
        ConnectLimit limit = chain.request().tag(ConnectLimit.class);
        if (limit == null) {
            return chain.proceed(chain.request());
        }
        Call call = chain.call();
        ScheduledFuture<?> timer =
                TIMERS.schedule(
                        () -> {
                            if (limit.state.compareAndSet(CONNECTING, CUT)) {
                                call.cancel();
                            }
                        },
                        limit.ms,
                        TimeUnit.MILLISECONDS);
        try {
            return chain.proceed(chain.request());
        } finally {
            timer.cancel(false);
        }
    }

    /** Runs first once a connection is made, TLS included, before the request is written. */
    private static Response connected(Interceptor.Chain chain) throws IOException {
        ConnectLimit limit = chain.request().tag(ConnectLimit.class);
        if (limit != null
                && !limit.state.compareAndSet(CONNECTING, CONNECTED)
                && limit.state.get() == CUT) {
            throw new IOException("Canceled");
        }
        return chain.proceed(chain.request());
    }
}
