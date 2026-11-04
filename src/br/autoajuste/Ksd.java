package br.autoajuste;

import android.os.IBinder;
import android.os.Parcel;

/**
 * Ponte com o serviço do fabricante (KsdFramework) via Binder.
 *
 * Mapeado por engenharia reversa do KsdFramework.apk (firmware KSD.FJ350, 2024-07-18):
 *   KsdSystemService (descriptor com.ksd.framework.IKsdSystemService)
 *     2 -> IMotorCtrl     (1 SetMotorCtrl(status, steps), 2 GetMotorStatus, 3 getCurStep,
 *                          4 StepperReset [NÃO USAR], 5 SetMotorPhaseCtrl)
 *     3 -> IProjectorCtrl (15 reset do keystone, 35 setKeyStone(tlx,tly,blx,bly,brx,bry,trx,try) em 1080p)
 */
public final class Ksd {
    private static final String SVC = "KsdSystemService";
    private static final String D_SYS = "com.ksd.framework.IKsdSystemService";
    private static final String D_MOTOR = "com.ksd.framework.IMotorCtrl";
    private static final String D_PROJ = "com.ksd.framework.IProjectorCtrl";

    private Ksd() {}

    private static IBinder service() throws Exception {
        Object b = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, SVC);
        if (b == null) throw new IllegalStateException("KsdSystemService não encontrado");
        return (IBinder) b;
    }

    private static IBinder sub(int code) throws Exception {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(D_SYS);
            service().transact(code, d, r, 0);
            r.readException();
            IBinder b = r.readStrongBinder();
            if (b == null) throw new IllegalStateException("sub-serviço " + code + " nulo");
            return b;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    private static int callInt(IBinder b, String desc, int code, int... args) throws Exception {
        Parcel d = Parcel.obtain(), r = Parcel.obtain();
        try {
            d.writeInterfaceToken(desc);
            for (int a : args) d.writeInt(a);
            if (!b.transact(code, d, r, 0)) throw new IllegalStateException("transact " + code + " recusado");
            r.readException();
            return r.dataAvail() >= 4 ? r.readInt() : 0;
        } finally {
            d.recycle();
            r.recycle();
        }
    }

    // ---- Motor de foco (somente leitura nesta etapa) ----
    public static int motorStatus() throws Exception { return callInt(sub(2), D_MOTOR, 2); }
    public static int motorStep() throws Exception { return callInt(sub(2), D_MOTOR, 3); }

    /** status: 7/8 = passo para um lado/outro (como as teclas FOCUS+/-), 0 = parar. */
    public static void motor(int status, int steps) throws Exception { callInt(sub(2), D_MOTOR, 1, status, steps); }

    // ---- Keystone ----
    public static void setKeystone(int tlx, int tly, int blx, int bly, int brx, int bry, int trx, int tryy) throws Exception {
        callInt(sub(3), D_PROJ, 35, tlx, tly, blx, bly, brx, bry, trx, tryy);
    }
}
