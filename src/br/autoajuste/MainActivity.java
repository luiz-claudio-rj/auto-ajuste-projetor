package br.autoajuste;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.os.Bundle;
import android.util.Log;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;

import com.google.zxing.BarcodeFormat;
import com.google.zxing.EncodeHintType;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {
    private static final String TAG = "AutoAjuste";
    private static final int PORT = 8443;
    private static final String ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789";

    enum Mode { QR, CHECKER, WHITE, BLACK, DOTS }

    /** Grade de pontos do keystone (y para baixo, espaço 1920x1080) — a página usa as mesmas posições. */
    static final int[] DOT_X = {192, 576, 960, 1344, 1728};
    static final int[] DOT_Y = {130, 540, 950};
    static final int DOT_R = 26;

    private HttpsServer server;
    private PatternView view;
    private String token, url, baseUrl;
    private String[] caFingerprint;
    private volatile Mode mode = Mode.QR;
    private volatile int afPct = -1;
    private volatile String status = "Iniciando…";
    private volatile String phoneInfo = "";
    private volatile double sharpness = -1;
    private volatile long lastPhoneMs = 0;
    private volatile String ksdInfo = "";
    private volatile String afText = "";
    private volatile boolean afRequested = false;
    private volatile int motorPos = -1;
    private final FocusMotor motor = new FocusMotor();
    private final Keystone keystone = new Keystone();

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        view = new PatternView();
        setContentView(view);
        hideSystemUi();

        token = loadToken();
        String ip = localIp();
        baseUrl = "https://" + (ip != null ? ip : "?") + ":" + PORT;
        url = baseUrl + "/?t=" + token;
        caFingerprint = fingerprint();
        view.setQr(qr(url, 560));
        Log.i(TAG, "URL: " + url); // visível só via adb logcat

        probeKsd();
        startServer();
    }

    private void hideSystemUi() {
        view.setSystemUiVisibility(View.SYSTEM_UI_FLAG_FULLSCREEN | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    /** Teste de permissão: só LEITURA do status/posição do motor. */
    private void probeKsd() {
        new Thread(() -> {
            try {
                ksdInfo = "Motor: status " + Ksd.motorStatus() + ", posição " + Ksd.motorStep() + " ✓";
            } catch (Throwable t) {
                ksdInfo = "Motor: sem acesso (" + t.getClass().getSimpleName() + ": " + t.getMessage() + ")";
                Log.w(TAG, "probeKsd", t);
            }
            refresh();
        }).start();
    }

    private void startServer() {
        server = new HttpsServer(PORT, this::handle, this::maxBody);
        try (InputStream p12 = getAssets().open("tls.p12")) {
            server.start(p12, "autoajuste".toCharArray());
            status = "Escaneie o QR Code com a câmera do iPhone";
        } catch (Exception e) {
            status = "Falha ao iniciar servidor: " + e;
            Log.e(TAG, "server", e);
        }
        refresh();
    }

    // ------------------------------------------------------------------ API

    private HttpsServer.Response handle(HttpsServer.Request req) throws Exception {
        // arquivos públicos: necessários para instalar o app, antes de haver um código
        switch (req.path) {
            case "/manifest.webmanifest":
                return HttpsServer.Response.of(200, "application/manifest+json", asset("manifest.webmanifest"));
            case "/icon.png":
                return HttpsServer.Response.of(200, "image/png", asset("icon.png"));
            case "/ca.crt":
                return HttpsServer.Response.of(200, "application/x-x509-ca-cert", asset("ca.crt"));
            default:
                break;
        }
        if (!token.equals(req.param("t"))) {
            // sem código válido, a raiz mostra só o campo para digitar o código da tela do projetor
            if ("/".equals(req.path)) return HttpsServer.Response.of(200, "text/html; charset=utf-8", asset("code.html"));
            return HttpsServer.Response.text(403, "token inválido");
        }
        lastPhoneMs = System.currentTimeMillis();

        switch (req.path) {
            case "/":
                String html = new String(asset("index.html"), java.nio.charset.StandardCharsets.UTF_8)
                        .replace("/*KEYSTONE_JS*/", new String(asset("keystone.js"), java.nio.charset.StandardCharsets.UTF_8));
                return HttpsServer.Response.of(200, "text/html; charset=utf-8", html.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            case "/api/hello": {
                phoneInfo = clip(req.headers.get("user-agent"), 90);
                String body = req.bodyText();
                status = "Celular conectado " + (body.contains("\"secure\":true") ? "(contexto seguro ✓)" : "(contexto NÃO seguro)");
                setMode(Mode.CHECKER);
                return HttpsServer.Response.json("{\"ok\":true,\"mode\":\"" + mode + "\"}");
            }
            case "/api/diag": {
                Log.i(TAG, "diag: " + clip(req.bodyText(), 900));
                return HttpsServer.Response.json("{\"ok\":true}");
            }
            case "/api/frame": {            // foto da última falha do keystone: sobrescreve, nunca acumula
                try (java.io.FileOutputStream f = new java.io.FileOutputStream(new java.io.File(getCacheDir(), "ultimo-quadro.jpg"))) {
                    f.write(req.body);
                }
                return HttpsServer.Response.json("{\"ok\":true}");
            }
            case "/api/log": {
                status = "Celular: " + clip(req.bodyText(), 120);
                refresh();
                return HttpsServer.Response.json("{\"ok\":true}");
            }
            case "/api/metric": {
                String b = req.bodyText();
                sharpness = jsonNumber(b, "sharp");
                refresh();
                return HttpsServer.Response.json("{\"ok\":true,\"mode\":\"" + mode + "\"}");
            }
            case "/api/mode": {
                String m = req.param("m");
                if (m != null) setMode(Mode.valueOf(m.toUpperCase(Locale.ROOT)));
                return HttpsServer.Response.json("{\"ok\":true,\"mode\":\"" + mode + "\"}");
            }
            case "/api/state": {
                boolean req1 = afRequested;      // pedido de AF pelo controle (consumido uma vez)
                afRequested = false;
                return HttpsServer.Response.json("{\"mode\":\"" + mode + "\",\"afRequest\":" + req1
                        + ",\"ksd\":\"" + esc(ksdInfo) + "\"}");
            }

            // ---- motor de foco (limites aplicados em FocusMotor) ----
            case "/api/motor": {
                int p = motor.position();
                motorPos = p;
                refresh();
                Integer o = motor.origin();
                return HttpsServer.Response.json("{\"pos\":" + p + ",\"origin\":" + (o == null ? "null" : o) + "}");
            }
            case "/api/motor/origin": {
                int p = motor.setOrigin();
                motorPos = p;
                refresh();
                return HttpsServer.Response.json("{\"pos\":" + p + ",\"origin\":" + p + "}");
            }
            case "/api/motor/move": {
                if (!"POST".equals(req.method)) return HttpsServer.Response.text(405, "use POST");
                if (motor.origin() == null) motor.setOrigin();
                FocusMotor.Result r = motor.move(Integer.parseInt(req.param("d")));
                motorPos = r.pos;
                refresh();
                return HttpsServer.Response.json(r.json(motor.origin()));
            }
            case "/api/motor/goto": {
                if (!"POST".equals(req.method)) return HttpsServer.Response.text(405, "use POST");
                if (motor.origin() == null) motor.setOrigin();
                String a = req.param("a");
                FocusMotor.Result r = motor.goTo(Integer.parseInt(req.param("p")), a == null ? 40 : Integer.parseInt(a));
                motorPos = r.pos;
                refresh();
                return HttpsServer.Response.json(r.json(motor.origin()));
            }
            // ---- keystone (validação em Keystone.validate) ----
            case "/api/keystone": {
                return HttpsServer.Response.json("{\"corners\":" + Keystone.json(keystone.read())
                        + ",\"saved\":" + Keystone.json(keystone.saved())
                        + ",\"dots\":{\"x\":[192,576,960,1344,1728],\"y\":[130,540,950]}}");
            }
            case "/api/keystone/save": {
                return HttpsServer.Response.json("{\"saved\":" + Keystone.json(keystone.save(false)) + "}");
            }
            case "/api/keystone/set": {
                if (!"POST".equals(req.method)) return HttpsServer.Response.text(405, "use POST");
                String[] parts = req.param("c").split(",");
                int[] c = new int[parts.length];
                for (int i = 0; i < parts.length; i++) c[i] = Math.round(Float.parseFloat(parts[i]));
                String err = Keystone.validate(c);
                if (err != null) return HttpsServer.Response.text(400, err);
                keystone.apply(c);
                return HttpsServer.Response.json("{\"corners\":" + Keystone.json(keystone.read()) + "}");
            }
            case "/api/keystone/undo": {
                if (!"POST".equals(req.method)) return HttpsServer.Response.text(405, "use POST");
                keystone.undo();
                return HttpsServer.Response.json("{\"corners\":" + Keystone.json(keystone.read()) + "}");
            }
            case "/api/af": {
                String body = req.bodyText();
                afText = clip(jsonString(body, "text"), 140);
                afPct = (int) jsonNumber(body, "pct");
                refresh();
                return HttpsServer.Response.json("{\"ok\":true}");
            }
            default:
                return HttpsServer.Response.text(404, "não encontrado");
        }
    }

    private void setMode(Mode m) {
        mode = m;
        refresh();
    }

    private void refresh() {
        if (view != null) view.postInvalidate();
    }

    // ------------------------------------------------------------------ util

    private byte[] asset(String name) throws Exception {
        try (InputStream in = getAssets().open(name)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    private static double jsonNumber(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return -1;
        i = json.indexOf(':', i) + 1;
        int j = i;
        while (j < json.length() && "0123456789.-eE+ ".indexOf(json.charAt(j)) >= 0) j++;
        try { return Double.parseDouble(json.substring(i, j).trim()); } catch (Exception e) { return -1; }
    }

    private static String jsonString(String json, String key) {
        int i = json.indexOf("\"" + key + "\"");
        if (i < 0) return "";
        i = json.indexOf('"', json.indexOf(':', i) + 1);
        if (i < 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int j = i + 1; j < json.length(); j++) {
            char ch = json.charAt(j);
            if (ch == '\\' && j + 1 < json.length()) { sb.append(json.charAt(++j)); continue; }
            if (ch == '"') break;
            sb.append(ch);
        }
        return sb.toString();
    }

    private static String clip(String s, int n) { return s == null ? "" : (s.length() > n ? s.substring(0, n) + "…" : s); }

    private static String esc(String s) { return s.replace("\\", "\\\\").replace("\"", "\\\""); }

    /** SHA-256 do certificado em duas linhas. Vem da tela do projetor, que quem intercepta o Wi-Fi não consegue alterar. */
    private String[] fingerprint() {
        try (InputStream in = getAssets().open("ca.crt")) {
            java.security.cert.Certificate c = java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(in);
            byte[] d = java.security.MessageDigest.getInstance("SHA-256").digest(c.getEncoded());
            StringBuilder a = new StringBuilder(), b = new StringBuilder();
            for (int i = 0; i < d.length; i++) (i < 16 ? a : b).append(String.format(Locale.US, i % 16 == 0 ? "%02X" : " %02X", d[i]));
            return new String[]{a.toString(), b.toString()};
        } catch (Exception e) {
            Log.w(TAG, "fingerprint", e);
            return null;
        }
    }

    /** Sem o código, nenhum corpo é aceito. A foto de falha é o único envio maior. */
    private int maxBody(HttpsServer.Request req) {
        if (!token.equals(req.param("t"))) return 0;
        return "/api/frame".equals(req.path) ? 2 * 1024 * 1024 : 64 * 1024;
    }

    /** O código é sorteado uma vez e mantido: assim o app instalado no celular não pede outro a cada abertura. */
    private String loadToken() {
        android.content.SharedPreferences prefs = getSharedPreferences("auto_ajuste", MODE_PRIVATE);
        String t = prefs.getString("token", null);
        if (t == null) {
            t = randomToken(8);
            prefs.edit().putString("token", t).apply();
        }
        return t;
    }

    private static String randomToken(int n) {
        SecureRandom r = new SecureRandom();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n; i++) sb.append(ALPHABET.charAt(r.nextInt(ALPHABET.length())));
        return sb.toString();
    }

    private static String localIp() {
        try {
            for (NetworkInterface ni : Collections.list(NetworkInterface.getNetworkInterfaces())) {
                if (!ni.isUp() || ni.isLoopback()) continue;
                for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
                }
            }
        } catch (Exception e) {
            Log.w(TAG, "localIp", e);
        }
        return null;
    }

    private static Bitmap qr(String text, int size) {
        try {
            Map<EncodeHintType, Object> hints = new EnumMap<>(EncodeHintType.class);
            hints.put(EncodeHintType.ERROR_CORRECTION, ErrorCorrectionLevel.M);
            hints.put(EncodeHintType.MARGIN, 2);
            BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size, hints);
            int[] px = new int[size * size];
            for (int y = 0; y < size; y++)
                for (int x = 0; x < size; x++)
                    px[y * size + x] = m.get(x, y) ? Color.BLACK : Color.WHITE;
            return Bitmap.createBitmap(px, size, size, Bitmap.Config.RGB_565);
        } catch (Exception e) {
            Log.e(TAG, "qr", e);
            return null;
        }
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        // OK do controle: com celular conectado, pede ao celular para iniciar o foco automático;
        // sem celular, alterna QR <-> padrão.
        if (keyCode == KeyEvent.KEYCODE_DPAD_CENTER || keyCode == KeyEvent.KEYCODE_ENTER) {
            boolean phoneActive = lastPhoneMs > 0 && System.currentTimeMillis() - lastPhoneMs < 4000;
            if (phoneActive) {
                afRequested = true;
                afText = "OK recebido: iniciando foco automático…";
                refresh();
            } else {
                setMode(mode == Mode.QR ? Mode.CHECKER : Mode.QR);
            }
            return true;
        }
        return super.onKeyDown(keyCode, event);
    }

    @Override
    protected void onDestroy() {
        if (server != null) server.stop();
        super.onDestroy();
    }

    // ------------------------------------------------------------------ desenho

    private final class PatternView extends View {
        private final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        private Bitmap qrBmp;

        PatternView() { super(MainActivity.this); }

        void setQr(Bitmap b) { qrBmp = b; postInvalidate(); }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            switch (mode) {
                case WHITE: c.drawColor(Color.WHITE); break;
                case BLACK: c.drawColor(Color.BLACK); break;
                case DOTS: drawDots(c); break;
                case CHECKER: drawChecker(c, w, h); break;
                default: drawQr(c, w, h);
            }
            if (mode == Mode.QR || mode == Mode.CHECKER) drawFooter(c, w, h);
            if (afPct >= 0 && (mode == Mode.CHECKER || mode == Mode.DOTS)) drawProgress(c, w, h);
        }

        private void drawDots(Canvas c) {
            c.drawColor(Color.BLACK);
            p.setColor(Color.WHITE);
            p.setStyle(Paint.Style.FILL);
            float sx = getWidth() / 1920f, sy = getHeight() / 1080f;
            for (int y : DOT_Y) for (int x : DOT_X) c.drawCircle(x * sx, y * sy, DOT_R * sx, p);
        }

        private void drawQr(Canvas c, int w, int h) {
            c.drawColor(Color.rgb(16, 24, 32));
            int s = Math.min(560, h - 260);
            int qx = (int) (w * 0.08), qy = (h - s) / 2 - 30;
            if (qrBmp != null) {
                p.setFilterBitmap(false);
                c.drawBitmap(Bitmap.createScaledBitmap(qrBmp, s, s, false), qx, qy, p);
            }
            float tx = qx + s + 80;
            p.setColor(Color.WHITE);
            p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            p.setTextSize(64);
            c.drawText("Auto Ajuste", tx, qy + 80, p);
            p.setTypeface(Typeface.DEFAULT);
            p.setTextSize(34);
            p.setColor(Color.rgb(190, 210, 230));
            String[] lines = {
                    "1. Aponte a câmera do celular para o QR Code",
                    "2. Toque no link que aparecer",
                    "3. No aviso \"conexão não é privada\", toque em",
                    "    Mostrar Detalhes → visitar este site",
                    "4. Permita a câmera, mire no alvo e aperte OK no controle",
            };
            for (int i = 0; i < lines.length; i++) c.drawText(lines[i], tx, qy + 170 + i * 56, p);
            p.setTextSize(30);
            p.setColor(Color.rgb(120, 140, 160));
            c.drawText("Sem QR Code: abra " + baseUrl + " e digite", tx, qy + 480, p);
            p.setTypeface(Typeface.create(Typeface.MONOSPACE, Typeface.BOLD));
            p.setTextSize(68);
            p.setLetterSpacing(0.1f);
            p.setColor(Color.WHITE);
            c.drawText(token.substring(0, 4) + " " + token.substring(4), tx, qy + 560, p);
            p.setLetterSpacing(0f);
            p.setTypeface(Typeface.DEFAULT);
            if (caFingerprint != null) {
                p.setTextSize(24);
                p.setColor(Color.rgb(190, 210, 230));
                c.drawText("Só instale o certificado se o SHA-256 no celular for igual a este:", tx, qy + 612, p);
                p.setTypeface(Typeface.MONOSPACE);
                c.drawText(caFingerprint[0], tx, qy + 646, p);
                c.drawText(caFingerprint[1], tx, qy + 678, p);
                p.setTypeface(Typeface.DEFAULT);
            }
        }

        /**
         * Padrão de foco: quadriculado fino no fundo e, no centro (onde o celular mede),
         * uma estrela de Siemens com cunhas preenchidas (todas as frequências, do grosso ao
         * finíssimo — funciona tanto longe quanto perto do foco) ladeada por texto em vários tamanhos.
         */
        private void drawChecker(Canvas c, int w, int h) {
            float k = h / 1080f;
            c.drawColor(Color.WHITE);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.BLACK);
            int sq = Math.max(6, Math.round(12 * k));
            for (int y = 0; y < h; y += sq)
                for (int x = 0; x < w; x += sq)
                    if (((x / sq) + (y / sq)) % 2 == 0) c.drawRect(x, y, x + sq, y + sq, p);

            // painel branco central
            float cx = w / 2f, cy = h / 2f, pw = 1180 * k, ph = 640 * k;
            p.setColor(Color.WHITE);
            c.drawRect(cx - pw / 2, cy - ph / 2, cx + pw / 2, cy + ph / 2, p);

            // estrela de Siemens: 72 cunhas (36 pretas)
            float r = 290 * k;
            p.setColor(Color.BLACK);
            android.graphics.RectF oval = new android.graphics.RectF(cx - r, cy - r, cx + r, cy + r);
            for (int i = 0; i < 72; i += 2) c.drawArc(oval, i * 5f, 5f, true, p);

            // texto dos dois lados, de 14 a 40 px
            p.setTypeface(Typeface.DEFAULT);
            p.setAntiAlias(true);
            int[] sizes = {40, 30, 22, 17, 14};
            String[] lines = {"Aa Bb Cc 0123", "Foco nítido", "Legenda de filme", "ABCDEFGHIJKLMNOP", "abcdefghijklmnopqrstuvwxyz 0123456789"};
            for (int side = -1; side <= 1; side += 2) {
                float x0 = side < 0 ? cx - pw / 2 + 24 * k : cx + r + 30 * k;
                float yy = cy - ph / 2 + 70 * k;
                for (int i = 0; i < sizes.length; i++) {
                    p.setTextSize(sizes[i] * k);
                    String t = lines[i];
                    float maxW = (side < 0 ? (cx - r - 30 * k) - x0 : (cx + pw / 2 - 24 * k) - x0);
                    while (p.measureText(t) > maxW && t.length() > 4) t = t.substring(0, t.length() - 1);
                    c.drawText(t, x0, yy, p);
                    yy += (sizes[i] + 30) * k;
                }
                // linhas finas de 1 e 2 px
                for (int j = 0; j < 6; j++) {
                    p.setStrokeWidth(j < 3 ? 1 : 2);
                    float ly = cy + ph / 2 - 120 * k + j * 16 * k;
                    float xe = side < 0 ? cx - r - 30 * k : cx + pw / 2 - 24 * k;
                    c.drawLine(x0, ly, xe, ly, p);
                }
            }
        }

        /**
         * Faixa de progresso na parte de baixo: fora da região onde o foco mede e abaixo da última linha de pontos.
         * Nos pontos aparece só a barra em cinza escuro: uma barra fina nunca passa por ponto redondo.
         */
        private void drawProgress(Canvas c, int w, int h) {
            if (System.currentTimeMillis() - lastPhoneMs > 8000) return;   // celular sumiu: não deixa a faixa presa
            boolean dots = mode == Mode.DOTS;
            float k = h / 1080f, margin = 40 * k;
            int fg = dots ? Color.rgb(70, 70, 70) : Color.WHITE;
            p.setStyle(Paint.Style.FILL);
            if (!dots) {
                p.setColor(Color.BLACK);
                c.drawRect(0, h - 96 * k, w, h, p);
                p.setColor(Color.rgb(70, 70, 70));
                c.drawRect(margin, h - 26 * k, w - margin, h - 16 * k, p);
            }
            p.setColor(fg);
            c.drawRect(margin, h - 26 * k, margin + (w - 2 * margin) * Math.min(100, afPct) / 100f, h - 16 * k, p);
            postInvalidateDelayed(1000);
            if (dots) return;                  // letras na tela de pontos viram falsos pontos para a câmera
            p.setTypeface(Typeface.create(Typeface.DEFAULT, Typeface.BOLD));
            p.setTextSize(34 * k);
            c.drawText(afText, margin, h - 44 * k, p);
            p.setTextAlign(Paint.Align.RIGHT);
            c.drawText(afPct + "%", w - margin, h - 44 * k, p);
            p.setTextAlign(Paint.Align.LEFT);
            p.setTypeface(Typeface.DEFAULT);
        }

        private void drawFooter(Canvas c, int w, int h) {
            p.setColor(Color.argb(200, 0, 0, 0));
            c.drawRect(0, h - 70, w, h, p);
            p.setColor(Color.WHITE);
            p.setTextSize(26);
            p.setTypeface(Typeface.DEFAULT);
            String sharp = sharpness >= 0 ? String.format(Locale.US, "   •   Nitidez: %.1f", sharpness) : "";
            String alive = lastPhoneMs > 0 && System.currentTimeMillis() - lastPhoneMs < 3000 ? "   •   📱 ativo" : "";
            String pos = motorPos >= 0 ? "   •   Lente: " + motorPos : "";
            c.drawText((afText.isEmpty() ? status : afText) + sharp + pos + alive, 30, h - 40, p);
            p.setTextSize(20);
            p.setColor(Color.rgb(170, 190, 210));
            c.drawText(ksdInfo + (phoneInfo.isEmpty() ? "" : "   •   " + phoneInfo), 30, h - 12, p);
        }
    }
}
