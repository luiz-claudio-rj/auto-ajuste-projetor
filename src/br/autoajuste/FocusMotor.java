package br.autoajuste;

/**
 * Controle seguro do motor de foco.
 *
 * - Movimentos serializados (um por vez).
 * - No máximo MAX_PER_MOVE passos por comando.
 * - Nunca se afasta mais que MAX_FROM_ORIGIN passos da origem (posição salva no início do ajuste),
 *   independentemente do que o celular pedir.
 * - Detecta fim de curso: se o contador não andar, informa "limit".
 */
public final class FocusMotor {
    public static final int MAX_PER_MOVE = 200;
    public static final int MAX_FROM_ORIGIN = 450;

    private static final int CMD_MINUS = 7, CMD_PLUS = 8, CMD_STOP = 0;

    private Integer origin;

    public static final class Result {
        public final int pos, requested, moved;
        public final boolean limit, clamped;

        Result(int pos, int requested, int moved, boolean limit, boolean clamped) {
            this.pos = pos; this.requested = requested; this.moved = moved; this.limit = limit; this.clamped = clamped;
        }

        public String json(Integer origin) {
            return "{\"pos\":" + pos + ",\"requested\":" + requested + ",\"moved\":" + moved
                    + ",\"limit\":" + limit + ",\"clamped\":" + clamped
                    + ",\"origin\":" + (origin == null ? "null" : origin) + "}";
        }
    }

    public synchronized int position() throws Exception { return Ksd.motorStep(); }

    public synchronized Integer origin() { return origin; }

    /** Salva a posição atual como origem (ponto de retorno do "desfazer"). */
    public synchronized int setOrigin() throws Exception {
        origin = Ksd.motorStep();
        return origin;
    }

    /** Move delta passos (negativo = código 7, positivo = código 8), respeitando os limites. */
    public synchronized Result move(int delta) throws Exception {
        int start = Ksd.motorStep();
        int req = delta;
        boolean clamped = false;
        if (Math.abs(delta) > MAX_PER_MOVE) { delta = Integer.signum(delta) * MAX_PER_MOVE; clamped = true; }
        if (origin != null) {
            int target = start + delta;
            int lo = origin - MAX_FROM_ORIGIN, hi = origin + MAX_FROM_ORIGIN;
            if (target < lo) { delta = lo - start; clamped = true; }
            if (target > hi) { delta = hi - start; clamped = true; }
        }
        if (delta == 0) return new Result(start, req, 0, false, clamped);

        Ksd.motor(delta > 0 ? CMD_PLUS : CMD_MINUS, Math.abs(delta));
        long t0 = System.currentTimeMillis();
        long timeout = 1500 + Math.abs(delta) * 30L;
        while (System.currentTimeMillis() - t0 < timeout) {
            Thread.sleep(30);
            if (Ksd.motorStatus() == 0) break;
        }
        Ksd.motor(CMD_STOP, 0);
        int end = Ksd.motorStep();
        int moved = end - start;
        boolean limit = Math.abs(moved) < Math.abs(delta) / 2;
        return new Result(end, req, moved, limit, clamped);
    }

    /** Vai até uma posição absoluta, sempre chegando pelo lado de baixo (compensa folga das engrenagens). */
    public synchronized Result goTo(int target, int approach) throws Exception {
        Result r = null;
        int pre = target - Math.abs(approach);
        for (int i = 0; i < 10; i++) {           // primeiro passa do ponto por baixo
            int d = pre - Ksd.motorStep();
            if (d == 0) break;
            r = move(d);
            if (r.moved == 0) break;
        }
        for (int i = 0; i < 10; i++) {           // depois sobe até o alvo
            int d = target - Ksd.motorStep();
            if (d == 0) break;
            r = move(d);
            if (r.moved == 0) break;
        }
        int p = Ksd.motorStep();
        return r != null ? new Result(p, target, r.moved, r.limit, r.clamped) : new Result(p, target, 0, false, false);
    }
}
