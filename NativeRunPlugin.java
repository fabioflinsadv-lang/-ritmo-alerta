package br.com.fabio.ritmoalerta.nativo;

import android.Manifest;
import android.app.ActivityManager;
import android.app.ApplicationExitInfo;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.location.LocationManager;
import android.os.Build;
import android.os.SystemClock;
import android.provider.Settings;

import com.getcapacitor.JSObject;
import com.getcapacitor.PermissionState;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;
import com.getcapacitor.annotation.Permission;
import com.getcapacitor.annotation.PermissionCallback;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Ponte entre a interface (JavaScript) e o motor nativo da corrida (RunService + RunEngine).
 * A interface so mostra o estado e envia comandos; quem mede e alerta e o codigo nativo.
 */
@CapacitorPlugin(
    name = "NativeRun",
    permissions = {
        @Permission(
            alias = "location",
            strings = { Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION }
        ),
        @Permission(
            alias = "notifications",
            strings = { "android.permission.POST_NOTIFICATIONS" }
        )
    }
)
public class NativeRunPlugin extends Plugin {

    private boolean notificationsEnabled() {
        try {
            NotificationManager nm = (NotificationManager) getContext().getSystemService(Context.NOTIFICATION_SERVICE);
            return nm == null || nm.areNotificationsEnabled();
        } catch (Throwable t) {
            return true;
        }
    }

    @PluginMethod
    public void ping(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("ok", true);
        ret.put("sdk", Build.VERSION.SDK_INT);
        ret.put("active", RunService.active);
        ret.put("notifOk", notificationsEnabled());
        ret.put("locationOk", getPermissionState("location") == PermissionState.GRANTED);
        call.resolve(ret);
    }


    /* ---------------------------------------------------------------- tela de bloqueio */

    private volatile boolean lockShown = false;

    /** Enquanto ha treino, a tela do app aparece por cima da tela de bloqueio (acende a tela e ja mostra o treino). */
    private void lockScreen(final boolean on) {
        if (on == lockShown) return;
        lockShown = on;
        try {
            final android.app.Activity a = getActivity();
            if (a == null) return;
            a.runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (Build.VERSION.SDK_INT >= 27) {
                            a.setShowWhenLocked(on);
                        } else if (on) {
                            a.getWindow().addFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
                        } else {
                            a.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
                        }
                        RunLog.log(a, "TELA_BLOQUEIO " + (on ? "ligada" : "desligada"));
                    } catch (Throwable t) {
                        // sem a tela por cima do bloqueio o treino segue normal
                    }
                }
            });
        } catch (Throwable t) {
            // ignora
        }
    }

    /* ---------------------------------------------------------------- iniciar */

    @PluginMethod
    public void start(PluginCall call) {
        if (call.getString("config") == null) {
            call.reject("Sem configuração do treino.");
            return;
        }
        if (getPermissionState("location") != PermissionState.GRANTED) {
            requestPermissionForAlias("location", call, "locationCallback");
            return;
        }
        askNotificationsOrGo(call);
    }

    @PermissionCallback
    private void locationCallback(PluginCall call) {
        if (getPermissionState("location") != PermissionState.GRANTED) {
            call.reject("Permissão de localização negada.", "NOT_AUTHORIZED");
            return;
        }
        askNotificationsOrGo(call);
    }

    private void askNotificationsOrGo(PluginCall call) {
        if (Build.VERSION.SDK_INT >= 33 && getPermissionState("notifications") != PermissionState.GRANTED) {
            requestPermissionForAlias("notifications", call, "notificationsCallback");
            return;
        }
        launch(call);
    }

    @PermissionCallback
    private void notificationsCallback(PluginCall call) {
        // sem a permissao o treino funciona do mesmo jeito; so o aviso na barra nao aparece
        launch(call);
    }

    private void launch(final PluginCall call) {
        final Context ctx = getContext();
        if (RunService.active && RunService.engine != null) {
            // ja ha uma corrida em andamento: nao reinicia, so reconecta a interface
            JSObject again = new JSObject();
            again.put("ok", true);
            again.put("already", true);
            again.put("notifOk", notificationsEnabled());
            lockScreen(true);
            call.resolve(again);
            return;
        }
        try {
            RunService.engine = null;
            Intent i = new Intent(ctx, RunService.class);
            i.setAction(RunService.ACTION_START);
            i.putExtra("config", call.getString("config"));
            if (Build.VERSION.SDK_INT >= 26) {
                ctx.startForegroundService(i);
            } else {
                ctx.startService(i);
            }
        } catch (Throwable t) {
            call.reject("Não consegui iniciar o serviço: " + t);
            return;
        }
        // espera o motor ficar pronto (normalmente < 200 ms)
        new Thread(new Runnable() {
            @Override
            public void run() {
                long t0 = SystemClock.elapsedRealtime();
                while (RunService.engine == null && SystemClock.elapsedRealtime() - t0 < 4000) {
                    try {
                        Thread.sleep(40);
                    } catch (InterruptedException e) {
                        break;
                    }
                }
                if (RunService.engine == null) {
                    call.reject("O serviço de treino não iniciou.");
                } else {
                    JSObject ret = new JSObject();
                    ret.put("ok", true);
                    ret.put("notifOk", notificationsEnabled());
                    lockScreen(true);
                    call.resolve(ret);
                }
            }
        }).start();
    }

    /* ---------------------------------------------------------------- estado e comandos */

    /** O GPS do celular (chave de Localizacao) esta ligado? Sem isso o treino nao comeca. */
    private boolean gpsEnabled() {
        try {
            LocationManager lm = (LocationManager) getContext().getSystemService(Context.LOCATION_SERVICE);
            return lm != null && lm.isProviderEnabled(LocationManager.GPS_PROVIDER);
        } catch (Throwable t) {
            return true; // na duvida, nao acusa
        }
    }

    @PluginMethod
    public void getState(PluginCall call) {
        RunEngine e = RunService.engine;
        JSObject ret = new JSObject();
        if (e == null) {
            ret.put("json", "{\"absent\":true,\"running\":false}");
        } else {
            ret.put("json", e.stateJson(SystemClock.elapsedRealtime()));
            if (call.getBoolean("withConfig", false)) {
                ret.put("config", RunService.configJson);
            }
        }
        lockScreen(RunService.active && e != null);
        ret.put("gpsOn", gpsEnabled());
        ret.put("active", RunService.active);
        call.resolve(ret);
    }

    @PluginMethod
    public void pause(PluginCall call) {
        RunEngine e = RunService.engine;
        if (e != null) e.pause(SystemClock.elapsedRealtime());
        call.resolve();
    }

    @PluginMethod
    public void resume(PluginCall call) {
        RunEngine e = RunService.engine;
        if (e != null) e.resume(SystemClock.elapsedRealtime());
        call.resolve();
    }

    @PluginMethod
    public void skip(PluginCall call) {
        RunEngine e = RunService.engine;
        if (e != null) e.skipBlock(SystemClock.elapsedRealtime());
        call.resolve();
    }

    @PluginMethod
    public void setVoice(PluginCall call) {
        RunEngine e = RunService.engine;
        if (e != null) e.setVoice(call.getBoolean("on", true));
        call.resolve();
    }

    /** Encerra a corrida e devolve o resultado completo (JSON). O motor segue na memoria ate o "ack". */
    @PluginMethod
    public void stop(PluginCall call) {
        RunEngine e = RunService.engine;
        JSObject ret = new JSObject();
        if (e == null) {
            ret.put("json", (String) null);
            call.resolve(ret);
            return;
        }
        lockScreen(false);
        e.stop(SystemClock.elapsedRealtime());
        RunService.writeSnapshotFile(getContext(), e, true); // seguranca ate a interface confirmar o salvamento (ack)
        ret.put("json", e.finalJson());
        ret.put("name", RunService.workoutName);
        if (RunService.active) {
            try {
                Intent i = new Intent(getContext(), RunService.class);
                i.setAction(RunService.ACTION_STOP);
                getContext().startService(i);
            } catch (Throwable t) {
                // o servico ja estava parando
            }
        }
        call.resolve(ret);
    }

    /** Resultado completo de uma corrida que terminou sozinha (bloco final concluido) e ainda nao foi salva. */
    @PluginMethod
    public void getFinal(PluginCall call) {
        RunEngine e = RunService.engine;
        JSObject ret = new JSObject();
        if (e != null && (e.isDone() || e.isStopped())) {
            ret.put("json", e.finalJson());
            ret.put("name", RunService.workoutName);
        } else {
            ret.put("json", (String) null);
        }
        call.resolve(ret);
    }

    /** A interface ja salvou a sessao: limpa o motor, o arquivo de seguranca e a notificacao. */
    @PluginMethod
    public void ack(PluginCall call) {
        lockScreen(false);
        RunService.engine = null;
        RunService.configJson = null;
        try {
            new File(getContext().getFilesDir(), RunService.SNAPSHOT_FILE).delete();
        } catch (Throwable t) {
            // ignora
        }
        try {
            NotificationManager nm = (NotificationManager) getContext().getSystemService(Context.NOTIFICATION_SERVICE);
            if (nm != null) nm.cancel(4711);
        } catch (Throwable t) {
            // ignora
        }
        call.resolve();
    }

    /** Copia de seguranca em arquivo de uma corrida interrompida (processo encerrado antes de salvar). */
    @PluginMethod
    public void getRecovered(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("json", (String) null);
        try {
            File f = new File(getContext().getFilesDir(), RunService.SNAPSHOT_FILE);
            if (f.exists() && RunService.engine == null) {
                FileInputStream in = new FileInputStream(f);
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[8192];
                int n;
                while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                in.close();
                ret.put("json", out.toString("UTF-8"));
            }
        } catch (Throwable t) {
            // sem copia
        }
        call.resolve(ret);
    }

    /* ---------------------------------------------------------------- teste e ajustes */

    /** Teste dos alertas: apague a tela; os sons, a voz e a vibracao tocam por ~30 s. */
    @PluginMethod
    public void testAlerts(PluginCall call) {
        if (RunService.active) {
            call.reject("Há um treino em andamento.");
            return;
        }
        try {
            Intent i = new Intent(getContext(), RunService.class);
            i.setAction(RunService.ACTION_TEST);
            if (Build.VERSION.SDK_INT >= 26) {
                getContext().startForegroundService(i);
            } else {
                getContext().startService(i);
            }
            call.resolve();
        } catch (Throwable t) {
            call.reject("Não consegui iniciar o teste: " + t);
        }
    }

    @PluginMethod
    public void openNotificationSettings(PluginCall call) {
        try {
            Intent i = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            i.putExtra(Settings.EXTRA_APP_PACKAGE, getContext().getPackageName());
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            getContext().startActivity(i);
            call.resolve();
        } catch (Throwable t) {
            call.reject("Não consegui abrir os ajustes: " + t);
        }
    }

    /* ---------------------------------------------------------------- diagnostico */

    private static String reasonName(int r) {
        switch (r) {
            case ApplicationExitInfo.REASON_ANR: return "ANR (app travou)";
            case ApplicationExitInfo.REASON_CRASH: return "CRASH (erro no app)";
            case ApplicationExitInfo.REASON_CRASH_NATIVE: return "CRASH_NATIVO";
            case ApplicationExitInfo.REASON_DEPENDENCY_DIED: return "DEPENDENCIA_MORREU";
            case ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE: return "USO_EXCESSIVO_DE_RECURSOS";
            case ApplicationExitInfo.REASON_EXIT_SELF: return "APP_SE_ENCERROU";
            case ApplicationExitInfo.REASON_INITIALIZATION_FAILURE: return "FALHA_AO_INICIAR";
            case ApplicationExitInfo.REASON_LOW_MEMORY: return "POUCA_MEMORIA (Android matou o app)";
            case ApplicationExitInfo.REASON_OTHER: return "OUTRO (ex.: economia de bateria / fabricante)";
            case ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE: return "APP_ATUALIZADO_OU_ALTERADO";
            case ApplicationExitInfo.REASON_PERMISSION_CHANGE: return "PERMISSAO_ALTERADA";
            case ApplicationExitInfo.REASON_SIGNALED: return "SINAL (processo morto)";
            case ApplicationExitInfo.REASON_USER_REQUESTED: return "USUARIO_PEDIU (forcar parada / limpar)";
            case ApplicationExitInfo.REASON_UNKNOWN: return "DESCONHECIDO";
            default: return "CODIGO_" + r;
        }
    }

    /** Eventos do servico + motivos pelos quais o Android encerrou o app (Android 11+). */
    @PluginMethod
    public void getDiagnostics(PluginCall call) {
        Context ctx = getContext();
        StringBuilder sb = new StringBuilder();
        sb.append("== Eventos do serviço de treino ==\n").append(RunLog.read(ctx));
        sb.append("\n== Encerramentos do app registrados pelo Android ==\n");
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                ActivityManager am = (ActivityManager) ctx.getSystemService(Context.ACTIVITY_SERVICE);
                List<ApplicationExitInfo> list = am.getHistoricalProcessExitReasons(null, 0, 15);
                SimpleDateFormat f = new SimpleDateFormat("dd/MM HH:mm:ss", Locale.US);
                if (list == null || list.isEmpty()) sb.append("(nenhum registro)\n");
                else for (ApplicationExitInfo r : list) {
                    sb.append(f.format(new Date(r.getTimestamp()))).append("  ").append(reasonName(r.getReason()))
                        .append("  importancia=").append(r.getImportance())
                        .append("  ").append(r.getDescription() == null ? "" : r.getDescription()).append("\n");
                }
            } catch (Throwable t) {
                sb.append("(indisponível: ").append(t).append(")\n");
            }
        } else {
            sb.append("(indisponível antes do Android 11)\n");
        }
        JSObject ret = new JSObject();
        ret.put("text", sb.toString());
        call.resolve(ret);
    }
}
