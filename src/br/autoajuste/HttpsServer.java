package br.autoajuste;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLServerSocket;

/** Servidor HTTPS minimalista (HTTP/1.1, Connection: close). Só para a rede local. */
public final class HttpsServer {
    private static final String TAG = "AutoAjuste/Http";
    private static final int MAX_CONNECTIONS = 32, MAX_PER_ADDRESS = 16;   // navegador abre até ~6; navegador e app instalado somam 12
    private static final int MAX_PRE_AUTH = 12, MAX_PRE_AUTH_PER_ADDRESS = 8;   // ainda sem código: acima dos ~6 que um navegador abre de uma vez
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
    private final Map<String, Integer> open = new HashMap<>(), preAuth = new HashMap<>();
    private int openTotal, preAuthTotal;
    private final ScheduledThreadPoolExecutor watchdog = new ScheduledThreadPoolExecutor(1, r -> {
        Thread t = new Thread(r, "https-prazo");
        t.setDaemon(true);
        return t;
    });
    // cached: cada conexão keep-alive ocupa uma thread enquanto estiver aberta (o navegador abre até ~6)
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile SSLServerSocket server;
    private volatile boolean running;

    public HttpsServer(int port, Handler handler, BodyLimit bodyLimit) {
        this.port = port;
        this.handler = handler;
        this.bodyLimit = bodyLimit;
        watchdog.setRemoveOnCancelPolicy(true);    // sem isso, cada conexão encerrada fica na fila até o prazo vencer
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
                    String from = addressKey(s.getInetAddress());
                    if (!reserve(from)) {
                        s.close();
                        continue;
                    }
                    try {
                        pool.execute(() -> serve(s, from));
                    } catch (Throwable e) {      // sem thread disponível: devolve a vaga, senão ela ficaria presa
                        release(from, true);
                        closeQuietly(s);
                        Log.w(TAG, "sem thread: " + e);
                    }
                } catch (Throwable e) {          // inclui falta de memória: o servidor continua aceitando conexões
                    if (running) {
                        Log.w(TAG, "accept: " + e);
                        try { Thread.sleep(100); } catch (InterruptedException stop) { return; }
                    }
                }
            }
        }, "https-accept");
        t.setDaemon(true);
        t.start();
        Log.i(TAG, "ouvindo em :" + port);
    }

    /** No IPv6, um aparelho controla o bloco /64 inteiro: conta tudo como um endereço só. */
    private static String addressKey(InetAddress a) {
        byte[] b = a.getAddress();
        return Arrays.toString(a instanceof Inet6Address ? Arrays.copyOf(b, 8) : b);
    }

    private static void add(Map<String, Integer> counts, String key, int delta) {
        int v = counts.getOrDefault(key, 0) + delta;
        if (v <= 0) counts.remove(key); else counts.put(key, v);
    }

    private synchronized boolean reserve(String from) {
        if (openTotal >= MAX_CONNECTIONS || open.getOrDefault(from, 0) >= MAX_PER_ADDRESS) return false;
        if (preAuthTotal >= MAX_PRE_AUTH || preAuth.getOrDefault(from, 0) >= MAX_PRE_AUTH_PER_ADDRESS) return false;
        add(open, from, 1);
        add(preAuth, from, 1);
        openTotal++;
        preAuthTotal++;
        return true;
    }

    /** Apresentou o código: deixa as vagas de quem ainda não se identificou. */
    private synchronized void promote(String from) {
        add(preAuth, from, -1);
        preAuthTotal--;
    }

    private synchronized void release(String from, boolean stillPreAuth) {
        add(open, from, -1);
        openTotal--;
        if (stillPreAuth) promote(from);
    }

    private static void closeQuietly(Socket s) {
        try { s.close(); } catch (Exception ignored) {}
    }

    public void stop() {
        running = false;
        try { if (server != null) server.close(); } catch (Exception ignored) {}
        watchdog.shutdownNow();
        pool.shutdownNow();
    }

    /** Atende várias requisições na mesma conexão TLS (keep-alive) para evitar handshakes repetidos. */
    private void serve(Socket s, String from) {
        boolean preAuthSlot = true;
        // prazo fixo desde a abertura: vale para o handshake e para quem envia aos poucos, que timeout de leitura não pega.
        // O fechamento roda no pool porque fechar um socket TLS pode demorar, e o vigia é um só.
        ScheduledFuture<?> deadline = null;
        try (Socket sock = s) {
            deadline = watchdog.schedule(() -> pool.execute(() -> closeQuietly(s)), PRE_AUTH_TIMEOUT_MS, TimeUnit.MILLISECONDS);
            sock.setSoTimeout(PRE_AUTH_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(sock.getInputStream());
            OutputStream out = sock.getOutputStream();
            for (int n = 0; n < 10000 && running; n++) {
                Request req = read(in);
                if (req == null) return;
                boolean authorized = bodyLimit.maxBody(req) > 0;
                if (authorized && preAuthSlot) {
                    deadline.cancel(false);
                    promote(from);
                    preAuthSlot = false;
                    sock.setSoTimeout(IDLE_TIMEOUT_MS);
                }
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
        } finally {
            if (deadline != null) deadline.cancel(false);
            release(from, preAuthSlot);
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
