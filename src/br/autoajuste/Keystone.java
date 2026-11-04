package br.autoajuste;

import java.util.Locale;

/**
 * Keystone de 4 cantos do firmware KSD.
 *
 * Os cantos ficam em persist.sys.keystone.{lt,lb,rb,rt} no painel 1920x1080 com Y PARA CIMA (0..1077; y_baixo = 1077 - y_cima)
 * (lb ~ (0,0), rt ~ (1917,1077) sem correção). Aqui a API expõe Y PARA BAIXO (como uma imagem),
 * na ordem TL, TR, BR, BL: [tlx,tly, trx,try, brx,bry, blx,bly].
 */
public final class Keystone {
    public static final int W = 1920, H = 1080;
    public static final int MAX_X = 1917, MAX_Y = 1077; // valores usados pelo próprio firmware no reset

    private int[] saved; // cantos antes do primeiro ajuste desta sessão (y para baixo)

    private static String prop(String k) throws Exception {
        return (String) Class.forName("android.os.SystemProperties")
                .getMethod("get", String.class, String.class).invoke(null, k, "");
    }

    private static int[] xy(String v) {
        String[] p = v.replace("[", "").replace("]", "").split(",");
        return new int[]{Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim())};
    }

    /** Cantos atuais, y para baixo, ordem TL,TR,BR,BL. */
    public synchronized int[] read() throws Exception {
        int[] lt = xy(prop("persist.sys.keystone.lt")), rt = xy(prop("persist.sys.keystone.rt"));
        int[] rb = xy(prop("persist.sys.keystone.rb")), lb = xy(prop("persist.sys.keystone.lb"));
        return new int[]{lt[0], MAX_Y - lt[1], rt[0], MAX_Y - rt[1], rb[0], MAX_Y - rb[1], lb[0], MAX_Y - lb[1]};
    }

    public synchronized int[] saved() { return saved; }

    /** Guarda o estado atual como ponto de retorno (só na primeira vez, a menos que force). */
    public synchronized int[] save(boolean force) throws Exception {
        if (saved == null || force) saved = read();
        return saved;
    }

    /** Valida e aplica. c = [tlx,tly,trx,try,brx,bry,blx,bly] com y para baixo. */
    public synchronized void apply(int[] c) throws Exception {
        String err = validate(c);
        if (err != null) throw new IllegalArgumentException(err);
        if (saved == null) saved = read();
        // firmware: setKeyStone(tlx,tly, blx,bly, brx,bry, trx,try) com y para cima
        Ksd.setKeystone(c[0], MAX_Y - c[1], c[6], MAX_Y - c[7], c[4], MAX_Y - c[5], c[2], MAX_Y - c[3]);
    }

    public synchronized void undo() throws Exception {
        if (saved == null) throw new IllegalStateException("nada para desfazer");
        int[] s = saved;
        Ksd.setKeystone(s[0], MAX_Y - s[1], s[6], MAX_Y - s[7], s[4], MAX_Y - s[5], s[2], MAX_Y - s[3]);
    }

    public static String validate(int[] c) {
        if (c == null || c.length != 8) return "precisa de 8 números";
        for (int i = 0; i < 8; i += 2) {
            if (c[i] < 0 || c[i] > MAX_X || c[i + 1] < 0 || c[i + 1] > MAX_Y) return "canto fora do painel: " + c[i] + "," + c[i + 1];
        }
        // convexidade e orientação consistente (TL→TR→BR→BL no sentido horário com y para baixo)
        double sign = 0, area = 0;
        for (int i = 0; i < 4; i++) {
            int ax = c[2 * i], ay = c[2 * i + 1];
            int bx = c[(2 * i + 2) % 8], by = c[(2 * i + 3) % 8];
            int cx = c[(2 * i + 4) % 8], cy = c[(2 * i + 5) % 8];
            double cross = (double) (bx - ax) * (cy - by) - (double) (by - ay) * (cx - bx);
            if (cross == 0) return "cantos alinhados";
            if (sign == 0) sign = Math.signum(cross);
            else if (Math.signum(cross) != sign) return "quadrilátero não convexo";
            area += (double) ax * by - (double) bx * ay;
        }
        if (sign < 0) return "ordem dos cantos invertida";
        area = Math.abs(area) / 2;
        if (area < 0.35 * W * H) return String.format(Locale.US, "área muito pequena (%.0f%% do painel)", 100 * area / (W * H));
        return null;
    }

    public static String json(int[] c) {
        if (c == null) return "null";
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < c.length; i++) sb.append(i > 0 ? "," : "").append(c[i]);
        return sb.append(']').toString();
    }
}
