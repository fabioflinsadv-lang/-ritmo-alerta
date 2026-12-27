package br.com.fabio.ritmoalerta.nativo;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * Servico em primeiro plano que roda a corrida inteira em codigo nativo:
 * GPS proprio, relogio, ritmo, blocos, parciais, sons, voz e vibracao.
 * Nao depende do WebView, que o Android congela com a tela apagada.
 */
public class RunService extends Service {

    public static final String ACTION_START = "br.com.fabio.ritmoalerta.nativo.START";
    public static final String ACTION_STOP = "br.com.fabio.ritmoalerta.nativo.STOP";
    public static final String ACTION_TEST = "br.com.fabio.ritmoalerta.nativo.TEST";

    static volatile RunEngine engine = null;
    static volatile String configJson = null;
    static volatile String workoutName = "";
    static volatile boolean active = false;

    private static final String CHANNEL = "run_progress";
    private static final int NID = 4711;
    static final String SNAPSHOT_FILE = "run_snapshot.json";

    private HandlerThread ht;
    private Handler h;
    private Sounds sounds;
    private PowerManager.WakeLock wl;
    private LocationManager lm;
    private LocationListener ll;
    private Runnable ticker;
    private boolean doneHandled = false;
    private boolean testMode = false;
    private long lastNotifAt = 0, lastSnapAt = 0;
    private int token = 0;
    private long lastLogAt = 0;

    private void ev(String msg) {
        RunLog.log(this, msg);
    }

    private String batt() {
        try {
            Intent i = registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
            int lv = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1), sc = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100);
            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            return "bat=" + (sc > 0 ? lv * 100 / sc : -1) + "% economia=" + (pm != null && pm.isPowerSaveMode());
        } catch (Throwable t) {
            return "bat=?";
        }
    }

    @Override
    public void onTrimMemory(int level) {
        super.onTrimMemory(level);
        ev("MEMORIA nivel=" + level);
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {
        super.onTaskRemoved(rootIntent);
        ev("APP_REMOVIDO_DOS_RECENTES active=" + active);
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        ht = new HandlerThread("ritmo-run");
        ht.start();
        h = new Handler(ht.getLooper());
        sounds = new Sounds(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = (intent == null) ? null : intent.getAction();
        if (action == null) {
            // reinicio pelo sistema sem pedido nosso: nada a fazer
            stopSelf();
            return START_NOT_STICKY;
        }
        if (ACTION_STOP.equals(action)) {
            shutdown(true);
            return START_NOT_STICKY;
        }
        if (ACTION_TEST.equals(action)) {
            if (active) {
                try { goForeground("RUNN, FOREST! — treino em andamento", "Treino em andamento"); } catch (Throwable t) { }
                return START_NOT_STICKY;
            }
            startTest();
            return START_NOT_STICKY;
        }
        if (ACTION_START.equals(action)) {
            if (active) {
                // ja ha uma corrida em andamento; o Android exige startForeground a cada startForegroundService
                try { goForeground("RUNN, FOREST! — treino em andamento", "Treino em andamento"); } catch (Throwable t) { }
                return START_NOT_STICKY;
            }
            String cfg = intent.getStringExtra("config");
            try {
                startRun(cfg);
            } catch (Throwable t) {
                RunEngine e = engine;
                if (e != null) e.setGpsError("Falha ao iniciar o serviço: " + t);
                shutdown(false);
            }
        }
        return START_NOT_STICKY;
    }

    /* ------------------------------------------------------------ notificacao */

    private void ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL) == null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL, "Treino em andamento", NotificationManager.IMPORTANCE_LOW);
                ch.setLockscreenVisibility(Notification.VISIBILITY_PUBLIC);
                ch.setDescription("Mostra o treino em andamento e mantém o GPS ativo");
                ch.setSound(null, null);
                nm.createNotificationChannel(ch);
            }
        }
    }

    private Notification buildNotif(String title, String text, boolean ongoing) {
        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) {
            b = new Notification.Builder(this, CHANNEL);
        } else {
            b = new Notification.Builder(this);
            b.setPriority(Notification.PRIORITY_LOW);
        }
        b.setContentTitle(title)
            .setContentText(text)
            .setOngoing(ongoing)
            .setOnlyAlertOnce(true)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setWhen(System.currentTimeMillis());
        try {
            b.setSmallIcon(getApplicationInfo().icon);
        } catch (Exception e) {
            // sem icone proprio
        }
        try {
            Intent launch = getPackageManager().getLaunchIntentForPackage(getPackageName());
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT | Intent.FLAG_ACTIVITY_SINGLE_TOP);
                b.setContentIntent(PendingIntent.getActivity(this, 0, launch,
                    PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
            }
        } catch (Exception e) {
            // sem toque para abrir
        }
        if (Build.VERSION.SDK_INT >= 31) {
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        }
        return b.build();
    }

    private void goForeground(String title, String text) {
        ensureChannel();
        Notification n = buildNotif(title, text, true);
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
        } else {
            startForeground(NID, n);
        }
    }

    private void notifyText(String title, String text, boolean ongoing) {
        try {
            NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.notify(NID, buildNotif(title, text, ongoing));
        } catch (Exception e) {
            // ignora
        }
    }

    /* ------------------------------------------------------------ corrida */

    private static List<RunEngine.Block> parseBlocks(JSONObject cfg) throws Exception {
        JSONArray arr = cfg.getJSONArray("blocks");
        List<RunEngine.Block> out = new ArrayList<RunEngine.Block>();
        for (int i = 0; i < arr.length(); i++) {
            JSONObject o = arr.getJSONObject(i);
            RunEngine.Block b = new RunEngine.Block();
            b.label = o.optString("label", "Bloco " + (i + 1));
            b.type = o.optString("type", "time");
            b.value = o.optDouble("value", 0);
            if (o.has("zoneMin") && !o.isNull("zoneMin") && o.has("zoneMax") && !o.isNull("zoneMax")) {
                b.hasZone = true;
                b.zoneName = o.optString("zoneName", "");
                b.zoneMin = o.optDouble("zoneMin", 0);
                b.zoneMax = o.optDouble("zoneMax", 0);
            }
            b.metaSec = o.optDouble("metaSec", 0);
            out.add(b);
        }
        return out;
    }

    private void startRun(String cfgStr) throws Exception {
        JSONObject cfg = new JSONObject(cfgStr);
        List<RunEngine.Block> blocks = parseBlocks(cfg);
        boolean voice = cfg.optBoolean("voice", true);
        double vol = cfg.optDouble("volume", 0.35);
        if (!Double.isNaN(vol) && vol > 0 && vol <= 1) sounds.vol = vol;
        token++;
        try { h.removeCallbacksAndMessages(null); } catch (Throwable t) { }
        long now = SystemClock.elapsedRealtime();
        RunEngine e = new RunEngine(blocks, voice, sounds, now, System.currentTimeMillis());
        workoutName = cfg.optString("name", "");
        configJson = cfgStr;
        doneHandled = false;
        testMode = false;
        deleteSnapshot();
        engine = e;
        active = true;

        ev("START treino=\"" + workoutName + "\" " + batt());
        goForeground("RUNN, FOREST! — treino em andamento", "Aquecendo o GPS…");

        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ritmoalerta:corrida");
            wl.setReferenceCounted(false);
            wl.acquire(6L * 60L * 60L * 1000L);
        }

        lm = (LocationManager) getSystemService(Context.LOCATION_SERVICE);
        ll = new LocationListener() {
            @Override
            public void onLocationChanged(Location loc) {
              try {
                RunEngine eng = engine;
                if (eng == null || loc == null) return;
                long nowMs = SystemClock.elapsedRealtime();
                long t = loc.getElapsedRealtimeNanos() / 1000000L;
                if (Math.abs(nowMs - t) > 60000) t = nowMs; // relogio do fix incoerente: usa a hora do recebimento
                double acc = loc.hasAccuracy() ? loc.getAccuracy() : Double.NaN;
                double spd = loc.hasSpeed() ? loc.getSpeed() : Double.NaN;
                eng.onFix(t, loc.getLatitude(), loc.getLongitude(), acc, spd, nowMs);
              } catch (Throwable ex) {
                ev("ERRO_NO_FIX " + ex);
              }
            }

            @Override
            public void onProviderEnabled(String provider) {
                RunEngine eng = engine;
                if (eng != null) eng.setGpsError(null);
                ev("GPS_LIGADO");
            }

            @Override
            public void onProviderDisabled(String provider) {
                RunEngine eng = engine;
                if (eng != null) eng.setGpsError("GPS desligado — ligue a localização do celular.");
                ev("GPS_DESLIGADO " + batt());
            }

            @Override
            public void onStatusChanged(String provider, int status, Bundle extras) {
                // obsoleto; sem acao
            }
        };
        try {
            if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
                e.setGpsError("Permissão de localização negada.");
            } else if (!lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                e.setGpsError("GPS desligado — ligue a localização do celular.");
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, ll, ht.getLooper());
            } else {
                lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, ll, ht.getLooper());
            }
        } catch (SecurityException se) {
            e.setGpsError("Permissão de localização negada.");
        }

        lastNotifAt = SystemClock.elapsedRealtime();
        lastSnapAt = lastNotifAt;
        lastLogAt = lastNotifAt;
        ticker = new Runnable() {
            @Override
            public void run() {
                try {
                    RunEngine eng = engine;
                    if (eng != null && active) {
                        long nowMs = SystemClock.elapsedRealtime();
                        eng.tick(nowMs);
                        afterTick(eng, nowMs);
                    }
                } catch (Throwable t) {
                    // um erro num segundo nao pode parar o relogio
                }
                if (active && !doneHandled) h.postDelayed(this, 1000);
            }
        };
        h.postDelayed(ticker, 1000);
    }

    private void afterTick(RunEngine eng, long nowMs) {
        if (eng.isDone() && !doneHandled) {
            handleDone(eng, nowMs);
            return;
        }
        if (nowMs - lastLogAt >= 60000) {
            lastLogAt = nowMs;
            ev("T=" + eng.getTotalTimeSec() + "s dist=" + Math.round(eng.getTotalDistance()) + "m fixes=" + eng.getFixCount()
                + " idadeUltimoFix=" + eng.lastFixAgeMs(nowMs) + "ms " + batt());
        }
        if (nowMs - lastNotifAt >= 5000) {
            lastNotifAt = nowMs;
            notifyText("RUNN, FOREST! — treino em andamento", eng.summary(nowMs), true);
        }
        if (!eng.isStopped() && nowMs - lastSnapAt >= 60000) {
            lastSnapAt = nowMs;
            writeSnapshot(eng, false);
        }
    }

    private void handleDone(RunEngine eng, long nowMs) {
        doneHandled = true;
        ev("CONCLUIDO T=" + eng.getTotalTimeSec() + "s " + batt());
        final int tk = token;
        writeSnapshot(eng, true);
        stopLocation();
        notifyText("Treino concluído", "Toque para abrir o app e salvar a sessão", false);
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                stopForeground(Service.STOP_FOREGROUND_DETACH);
            } else {
                stopForeground(false);
            }
        } catch (Throwable t) {
            // ignora
        }
        // deixa a voz "Treino concluido" terminar antes de encerrar o servico
        h.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (tk != token) return; // ja começou outra corrida
                active = false;
                releaseWake();
                stopSelf();
            }
        }, 8000);
    }

    /* ------------------------------------------------------------ teste dos alertas */

    private void startTest() {
        testMode = true;
        goForeground("RUNN, FOREST! — teste de alertas", "Apague a tela agora. Os alertas começam em instantes.");
        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (pm != null) {
            wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ritmoalerta:teste");
            wl.setReferenceCounted(false);
            wl.acquire(90L * 1000L);
        }
        sounds.vol = 0.35;
        h.postDelayed(new Runnable() { public void run() { sounds.tone(RunEngine.TONE_FAST); sounds.vibrate(new long[] { 100, 60, 100 }); } }, 8000);
        h.postDelayed(new Runnable() { public void run() { sounds.tone(RunEngine.TONE_SLOW); sounds.vibrate(new long[] { 300 }); } }, 12000);
        h.postDelayed(new Runnable() { public void run() { sounds.tone(RunEngine.TONE_OK); } }, 16000);
        h.postDelayed(new Runnable() { public void run() { sounds.tone(RunEngine.TONE_TRANSITION); sounds.vibrate(new long[] { 80, 60, 80 }); } }, 20000);
        h.postDelayed(new Runnable() { public void run() { sounds.speak("Teste de voz. Quilômetro 1. Ritmo 5 minutos e 30 segundos."); sounds.vibrate(new long[] { 60, 40, 60 }); } }, 25000);
        h.postDelayed(new Runnable() { public void run() { shutdown(true); } }, 34000);
    }

    /* ------------------------------------------------------------ encerramento */

    private void stopLocation() {
        try {
            if (lm != null && ll != null) lm.removeUpdates(ll);
        } catch (Throwable t) {
            // ignora
        }
    }

    private void releaseWake() {
        try {
            if (wl != null && wl.isHeld()) wl.release();
        } catch (Throwable t) {
            // ignora
        }
    }

    private void shutdown(boolean removeNotification) {
        // o resultado final ja foi gravado por quem pediu a parada (plugin.stop) ou por handleDone
        ev("PARADA_PEDIDA " + batt());
        active = false;
        stopLocation();
        try {
            if (h != null) h.removeCallbacksAndMessages(null);
        } catch (Throwable t) {
            // ignora
        }
        releaseWake();
        try {
            stopForeground(removeNotification);
        } catch (Throwable t) {
            // ignora
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        ev("SERVICO_DESTRUIDO ativoAntes=" + active + " " + batt());
        active = false;
        stopLocation();
        releaseWake();
        try {
            if (sounds != null) sounds.shutdown();
        } catch (Throwable t) {
            // ignora
        }
        try {
            if (ht != null) ht.quitSafely();
        } catch (Throwable t) {
            // ignora
        }
        super.onDestroy();
    }

    /* ------------------------------------------------------------ copia de seguranca em arquivo */

    private File snapFile() {
        return new File(getFilesDir(), SNAPSHOT_FILE);
    }

    private void deleteSnapshot() {
        try {
            snapFile().delete();
        } catch (Throwable t) {
            // ignora
        }
    }

    private void writeSnapshot(RunEngine eng, boolean finalCopy) {
        writeSnapshotFile(this, eng, finalCopy);
    }

    /** Copia de seguranca em arquivo (melhor-esforco): permite resgatar a corrida se o app fechar antes de salvar. */
    static void writeSnapshotFile(Context ctx, RunEngine eng, boolean finalCopy) {
        try {
            String body = "{\"name\":\"" + RunEngine.esc(workoutName) + "\",\"final\":" + finalCopy
                + ",\"savedAt\":" + System.currentTimeMillis() + ",\"data\":" + eng.finalJson() + "}";
            File tmp = new File(ctx.getFilesDir(), SNAPSHOT_FILE + ".tmp");
            FileOutputStream fos = new FileOutputStream(tmp);
            fos.write(body.getBytes("UTF-8"));
            fos.flush();
            fos.close();
            File dst = new File(ctx.getFilesDir(), SNAPSHOT_FILE);
            if (!tmp.renameTo(dst)) {
                dst.delete();
                tmp.renameTo(dst);
            }
        } catch (Throwable t) {
            // copia de seguranca e melhor-esforco
        }
    }
}
