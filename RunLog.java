package br.com.fabio.ritmoalerta.nativo;

import android.content.Context;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Registro de eventos do servico de treino, em arquivo: sobrevive a o app ser encerrado pelo sistema. */
final class RunLog {
    private static final String FILE = "run_events.log";
    private static final int MAX = 60000, KEEP = 25000;

    private RunLog() {
    }

    static synchronized void log(Context ctx, String msg) {
        try {
            File f = new File(ctx.getFilesDir(), FILE);
            if (f.length() > MAX) {
                byte[] all = readAll(f);
                int from = Math.max(0, all.length - KEEP);
                FileOutputStream o = new FileOutputStream(f, false);
                o.write(all, from, all.length - from);
                o.close();
            }
            String line = new SimpleDateFormat("dd/MM HH:mm:ss", Locale.US).format(new Date()) + "  " + msg + "\n";
            FileOutputStream out = new FileOutputStream(f, true);
            out.write(line.getBytes("UTF-8"));
            out.close();
        } catch (Throwable t) {
            // o registro e melhor-esforco
        }
    }

    static synchronized String read(Context ctx) {
        try {
            File f = new File(ctx.getFilesDir(), FILE);
            if (!f.exists()) return "(sem eventos registrados)\n";
            return new String(readAll(f), "UTF-8");
        } catch (Throwable t) {
            return "(não consegui ler o registro: " + t + ")\n";
        }
    }

    private static byte[] readAll(File f) throws Exception {
        FileInputStream in = new FileInputStream(f);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }
}
