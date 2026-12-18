package br.com.fabio.ritmoalerta.nativo;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.tts.TextToSpeech;

import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Som, voz e vibracao do motor nativo. Roda dentro do servico em primeiro plano,
 * por isso continua funcionando com a tela apagada.
 */
public class Sounds implements RunEngine.Sink {

    private final Context ctx;
    private final ExecutorService ex = Executors.newSingleThreadExecutor();
    private final Handler main = new Handler(Looper.getMainLooper());
    private final AudioManager am;
    private TextToSpeech tts;
    private volatile boolean ttsReady = false;
    private String pending = null;
    private AudioFocusRequest focusReq = null;
    private final Runnable abandonRun = new Runnable() {
        @Override
        public void run() {
            abandonFocus();
        }
    };
    private final AudioManager.OnAudioFocusChangeListener focusListener = new AudioManager.OnAudioFocusChangeListener() {
        @Override
        public void onAudioFocusChange(int change) {
            // sem acao: so pedimos "abaixar" a musica por instantes
        }
    };
    public volatile double vol = 0.35;

    public Sounds(Context context) {
        this.ctx = context.getApplicationContext();
        this.am = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
        try {
            tts = new TextToSpeech(ctx, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    if (status == TextToSpeech.SUCCESS) {
                        try {
                            tts.setLanguage(new Locale("pt", "BR"));
                            AudioAttributes attrs = new AudioAttributes.Builder()
                                .setUsage(AudioAttributes.USAGE_MEDIA)
                                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                .build();
                            tts.setAudioAttributes(attrs);
                        } catch (Exception e) {
                            // segue com o padrao
                        }
                        ttsReady = true;
                        String p = pending;
                        pending = null;
                        if (p != null) speakNow(p);
                    }
                }
            });
        } catch (Exception e) {
            tts = null;
        }
    }

    public boolean isTtsReady() {
        return ttsReady;
    }

    /* ---------------- foco de audio: abaixa a musica por instantes ---------------- */

    private void requestFocus() {
        try {
            main.removeCallbacks(abandonRun);
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusReq == null) {
                    AudioAttributes attrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build();
                    focusReq = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                        .setAudioAttributes(attrs)
                        .setOnAudioFocusChangeListener(focusListener)
                        .build();
                }
                am.requestAudioFocus(focusReq);
            } else {
                am.requestAudioFocus(focusListener, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            }
        } catch (Exception e) {
            // ignora
        }
    }

    private void abandonLater(long ms) {
        try {
            main.removeCallbacks(abandonRun);
            main.postDelayed(abandonRun, ms);
        } catch (Exception e) {
            // ignora
        }
    }

    private void abandonFocus() {
        try {
            if (am == null) return;
            if (Build.VERSION.SDK_INT >= 26) {
                if (focusReq != null) am.abandonAudioFocusRequest(focusReq);
            } else {
                am.abandonAudioFocus(focusListener);
            }
        } catch (Exception e) {
            // ignora
        }
    }

    /* ---------------- sons ---------------- */

    @Override
    public void tone(final int kind) {
        ex.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    requestFocus();
                    if (kind == RunEngine.TONE_FAST) {
                        tone(1000, 110, "square");
                        sleep(70);
                        tone(1000, 110, "square");
                    } else if (kind == RunEngine.TONE_SLOW) {
                        tone(240, 420, "sine");
                    } else if (kind == RunEngine.TONE_OK) {
                        tone(700, 140, "sine");
                    } else if (kind == RunEngine.TONE_TRANSITION) {
                        tone(600, 90, "triangle");
                        sleep(40);
                        tone(800, 90, "triangle");
                        sleep(40);
                        tone(1000, 120, "triangle");
                    }
                    abandonLater(400);
                } catch (Throwable t) {
                    // alerta perdido nao derruba o treino
                }
            }
        });
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            // segue
        }
    }

    private void tone(int freq, int ms, String type) {
        final int sr = 22050;
        final int n = sr * ms / 1000;
        if (n <= 0) return;
        short[] buf = new short[n];
        int ramp = sr / 100;
        for (int i = 0; i < n; i++) {
            double ph = 2.0 * Math.PI * freq * ((double) i / sr);
            double s;
            if ("square".equals(type)) {
                s = Math.signum(Math.sin(ph)) * 0.6;
            } else if ("triangle".equals(type)) {
                s = (2.0 / Math.PI) * Math.asin(Math.sin(ph));
            } else {
                s = Math.sin(ph);
            }
            double env = 1.0;
            if (i < ramp) env = (double) i / ramp;
            int rest = n - i;
            if (rest < ramp) env = Math.min(env, (double) rest / ramp);
            buf[i] = (short) (s * env * vol * 32767.0);
        }
        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
            .build();
        AudioFormat fmt = new AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sr)
            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
            .build();
        AudioTrack track = new AudioTrack(attrs, fmt, n * 2, AudioTrack.MODE_STATIC, AudioManager.AUDIO_SESSION_ID_GENERATE);
        track.write(buf, 0, n);
        track.play();
        sleep(ms + 60);
        track.release();
    }

    /* ---------------- voz ---------------- */

    @Override
    public void speak(final String text) {
        if (text == null || text.length() == 0) return;
        main.post(new Runnable() {
            @Override
            public void run() {
                if (ttsReady) {
                    speakNow(text);
                } else {
                    pending = text;
                }
            }
        });
    }

    private void speakNow(String text) {
        try {
            if (tts != null) {
                requestFocus();
                tts.speak(text, TextToSpeech.QUEUE_ADD, null, "ritmo-" + System.currentTimeMillis());
                abandonLater(7000);
            }
        } catch (Exception e) {
            // ignora
        }
    }

    /* ---------------- vibracao ---------------- */

    /** Padrao em ms: [liga, desliga, liga, ...]. Usa o tipo "alarme", que o Android nao corta com a tela apagada. */
    @Override
    public void vibrate(long[] pattern) {
        try {
            Vibrator v = (Vibrator) ctx.getSystemService(Context.VIBRATOR_SERVICE);
            if (v == null || pattern == null) return;
            long[] pat = new long[pattern.length + 1];
            pat[0] = 0;
            for (int i = 0; i < pattern.length; i++) pat[i + 1] = pattern[i];
            if (Build.VERSION.SDK_INT >= 26) {
                VibrationEffect eff = VibrationEffect.createWaveform(pat, -1);
                AudioAttributes aa = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build();
                v.vibrate(eff, aa);
            } else {
                v.vibrate(pat, -1);
            }
        } catch (Throwable t) {
            // ignora
        }
    }

    public void shutdown() {
        try {
            main.removeCallbacks(abandonRun);
            abandonFocus();
            if (tts != null) {
                tts.stop();
                tts.shutdown();
                tts = null;
            }
            ex.shutdown();
        } catch (Exception e) {
            // ignora
        }
    }
}
