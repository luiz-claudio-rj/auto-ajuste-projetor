package br.autoajuste;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Servidor HTTPS minimalista (HTTP/1.1, Connection: close). Só para a rede local. */
public final class HttpsServer {
    private static final String TAG = "AutoAjuste/Http";
    private static final int MAX_CONNECTIONS = 32, MAX_PER_ADDRESS = 16;   // navegador abre até ~6; navegador e app instalado somam 12
    private static final int PRE_AUTH_TIMEOUT_MS = 8000, IDLE_TIMEOUT_MS = 30000;
    private static final int MAX_HEADERS = 64, MAX_HEADER_BYTES = 32 * 1024;
    private static final long REQUEST_DEADLINE_MS = 20000;

    public static final class Request {
        public String method, path, query;
        public final Map<String, String> headers = new HashMap<>();
        public byte[] body = new byte[0];

        public String param(String name) {
            if (query == null) return null;
            for (String kv : query.split("&")) {
                int i = kv.indexOf('=');
                if (i > 0 && kv.substring(0, i).equals(name)) return kv.substring(i + 1);
            }
            return null;
        }

        public String bodyText() { return new String(body, StandardCharsets.UTF_8); }
    }

    public static final class Response {
        public int status = 200;
        public String type = "text/plain; charset=utf-8";
        public byte[] body = new byte[0];

        public static Response of(int status, String type, byte[] body) {
            Response r = new Response();
            r.status = status; r.type = type; r.body = body;
            return r;
        }

        public static Response text(int status, String s) {
            return of(status, "text/plain; charset=utf-8", s.getBytes(StandardCharsets.UTF_8));
        }

        public static Response json(String s) {
            return of(200, "application/json; charset=utf-8", s.getBytes(StandardCharsets.UTF_8));
        }
    }

    public interface Handler { Response handle(Request req) throws Exception; }

    /** Tamanho máximo do corpo, decidido antes de reservar memória. Zero significa sem código válido. */
    public interface BodyLimit { int maxBody(Request req); }

    private final int port;
    private final Handler handler;
    private final BodyLimit bodyLimit;
    private final Map<InetAddress, Integer> open = new HashMap<>();
    private int openTotal;
    // cached: cada conexão keep-alive ocupa uma thread enquanto estiver aberta (o navegador abre até ~6)
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile SSLServerSocket server;
    private volatile boolean running;

    public HttpsServer(int port, Handler handler, BodyLimit bodyLimit) {
        this.port = port;
        this.handler = handler;
        this.bodyLimit = bodyLimit;
    }

    public void start(InputStream p12, char[] password) throws Exception {
        KeyStore ks = KeyStore.getInstance("PKCS12");
        ks.load(p12, password);
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(ks, password);
        SSLContext ctx = SSLContext.getInstance("TLS");
        ctx.init(kmf.getKeyManagers(), null, null);

        server = (SSLServerSocket) ctx.getServerSocketFactory().createServerSocket();
        server.setReuseAddress(true);
        server.bind(new InetSocketAddress(port));
        server.setEnabledProtocols(new String[]{"TLSv1.2"});
        running = true;

        Thread t = new Thread(() -> {
            while (running) {
                try {
                    Socket s = server.accept();
                    InetAddress from = s.getInetAddress();
                    if (!reserve(from)) {
                        s.close();
                        continue;
                    }
                    try {
                        pool.execute(() -> {
                            try { serve(s); } finally { release(from); }
                        });
                    } catch (RuntimeException e) {
                        release(from);
                        s.close();
                    }
                } catch (Exception e) {
                    if (running) Log.w(TAG, "accept: " + e);
                }
            }
        }, "https-accept");
        t.setDaemon(true);
        t.start();
        Log.i(TAG, "ouvindo em :" + port);
    }

    private synchronized boolean reserve(InetAddress from) {
        int mine = open.getOrDefault(from, 0);
        if (openTotal >= MAX_CONNECTIONS || mine >= MAX_PER_ADDRESS) return false;
        open.put(from, mine + 1);
        openTotal++;
        return true;
    }

    private synchronized void release(InetAddress from) {
        int mine = open.getOrDefault(from, 1) - 1;
        if (mine <= 0) open.remove(from); else open.put(from, mine);
        openTotal--;
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        pool.shutdownNow();
    }

    /** Atende várias requisições na mesma conexão TLS (keep-alive) para evitar handshakes repetidos. */
    private void serve(Socket s) {
        try (Socket sock = s) {
            sock.setSoTimeout(PRE_AUTH_TIMEOUT_MS);        // sem código, a conexão não fica ocupando vaga
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            for (int n = 0; n < 10000 && running; n++) {
                Request req = read(in);
                if (req == null) return;
                boolean authorized = bodyLimit.maxBody(req) > 0;
                if (authorized) sock.setSoTimeout(IDLE_TIMEOUT_MS);
                Response resp;
                try {
                    resp = handler.handle(req);
                    if (resp == null) resp = Response.text(404, "não encontrado");
                } catch (Exception e) {
                    Log.w(TAG, "handler: " + e);
                    resp = Response.text(500, "erro: " + e.getMessage());
                }
                boolean close = !authorized || "close".equalsIgnoreCase(req.headers.get("connection"));
                write(out, resp, !close);
                if (close) return;
            }
        } catch (java.net.SocketTimeoutException e) {
            // conexão ociosa: normal
        } catch (Throwable e) {          // inclui falta de memória: derruba só esta conexão
            Log.d(TAG, "conexão: " + e);
        }
    }

    private static void checkDeadline(long deadline) {
        if (System.currentTimeMillis() > deadline) throw new IllegalStateException("requisição lenta demais");
    }

    private static String readLine(InputStream in, long deadline) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) != -1) {
            checkDeadline(deadline);
            if (c == '\n') break;
            if (c != '\r') b.write(c);
            if (b.size() > 16384) throw new IllegalStateException("linha muito longa");
        }
        if (c == -1 && b.size() == 0) return null;
        return b.toString("UTF-8");
    }

    private Request read(InputStream in) throws Exception {
        in.mark(1);                      // espera ociosa do keep-alive não conta para o prazo da requisição
        if (in.read() == -1) return null;
        in.reset();
        long deadline = System.currentTimeMillis() + REQUEST_DEADLINE_MS;
        String line = readLine(in, deadline);
        if (line == null || line.isEmpty()) return null;
        String[] parts = line.split(" ");
        if (parts.length < 2) return null;
        Request r = new Request();
        r.method = parts[0];
        String target = parts[1];
        int q = target.indexOf('?');
        r.path = q >= 0 ? target.substring(0, q) : target;
        r.query = q >= 0 ? target.substring(q + 1) : null;
        String h;
        int count = 0, headerBytes = 0;
        while ((h = readLine(in, deadline)) != null && !h.isEmpty()) {
            headerBytes += h.length();
            if (++count > MAX_HEADERS || headerBytes > MAX_HEADER_BYTES) throw new IllegalStateException("cabeçalhos demais");
            int i = h.indexOf(':');
            if (i > 0) r.headers.put(h.substring(0, i).trim().toLowerCase(Locale.ROOT), h.substring(i + 1).trim());
        }
        String cl = r.headers.get("content-length");
        if (cl != null) {
            int n = Integer.parseInt(cl);
            if (n < 0 || n > bodyLimit.maxBody(r)) throw new IllegalStateException("corpo não permitido");
            byte[] body = new byte[n];
            int off = 0;
            while (off < n) {
                checkDeadline(deadline);
                int k = in.read(body, off, n - off);
                if (k < 0) break;
                off += k;
            }
            r.body = body;
        }
        return r;
    }

    private static void write(OutputStream out, Response r, boolean keepAlive) throws Exception {
        String head = "HTTP/1.1 " + r.status + " " + (r.status == 200 ? "OK" : "ERR") + "\r\n"
                + "Content-Type: " + r.type + "\r\n"
                + "Content-Length: " + r.body.length + "\r\n"
                + "Cache-Control: no-store\r\n"
                + (keepAlive ? "Connection: keep-alive\r\nKeep-Alive: timeout=30\r\n\r\n" : "Connection: close\r\n\r\n");
        out.write(head.getBytes(StandardCharsets.UTF_8));
        out.write(r.body);
        out.flush();
    }
}
