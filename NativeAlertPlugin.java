package br.com.fabio.ritmoalerta.nativo;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioTrack;
import android.os.Build;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.speech.tts.TextToSpeech;

import com.getcapacitor.JSArray;
import com.getcapacitor.JSObject;
import com.getcapacitor.Plugin;
import com.getcapacitor.PluginCall;
import com.getcapacitor.PluginMethod;
import com.getcapacitor.annotation.CapacitorPlugin;

import org.json.JSONObject;

import java.util.Locale;

/**
 * Alertas nativos (som, voz e vibração) que continuam funcionando com a tela apagada,
 * porque nao dependem do audio do WebView.
 */
@CapacitorPlugin(name = "NativeAlert")
public class NativeAlertPlugin extends Plugin {

    private TextToSpeech tts;
    private boolean ttsReady = false;
    private String pendingSpeech = null;

    @Override
    public void load() {
        try {
            tts = new TextToSpeech(getContext(), new TextToSpeech.OnInitListener() {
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
                            // segue com as configuracoes padrao
                        }
                        ttsReady = true;
                        if (pendingSpeech != null) {
                            speakNow(pendingSpeech);
                            pendingSpeech = null;
                        }
                    }
                }
            });
        } catch (Exception e) {
            tts = null;
        }
    }

    @PluginMethod
    public void ping(PluginCall call) {
        JSObject ret = new JSObject();
        ret.put("ok", true);
        ret.put("tts", ttsReady);
        call.resolve(ret);
    }

    /** Toca uma sequencia de tons: seq = [{freq, ms, type, at}], vol = 0..1 */
    @PluginMethod
    public void play(final PluginCall call) {
        final JSArray seq = call.getArray("seq");
        final Double volObj = call.getDouble("vol", 0.35);
        final double vol = (volObj == null) ? 0.35 : volObj.doubleValue();
        if (seq == null) {
            call.resolve();
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                long t0 = System.currentTimeMillis();
                try {
                    for (int i = 0; i < seq.length(); i++) {
                        JSONObject o = seq.getJSONObject(i);
                        int freq = o.optInt("freq", 800);
                        int ms = o.optInt("ms", 120);
                        int at = o.optInt("at", 0);
                        String type = o.optString("type", "sine");
                        long wait = at - (System.currentTimeMillis() - t0);
                        if (wait > 0) Thread.sleep(wait);
                        tone(freq, ms, type, vol);
                    }
                } catch (Exception e) {
                    // ignora: alerta perdido nao deve derrubar o treino
                }
            }
        }).start();
        call.resolve();
    }

    private void tone(final int freq, final int ms, String type, double vol) {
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
        try {
            Thread.sleep(ms + 60);
        } catch (InterruptedException ie) {
            // segue
        }
        track.release();
    }

    @PluginMethod
    public void speak(PluginCall call) {
        String text = call.getString("text", "");
        if (text != null && text.length() > 0) {
            if (ttsReady) {
                speakNow(text);
            } else {
                pendingSpeech = text;
            }
        }
        call.resolve();
    }

    private void speakNow(String text) {
        try {
            if (tts != null) {
                tts.speak(text, TextToSpeech.QUEUE_ADD, null, "ritmo-" + System.currentTimeMillis());
            }
        } catch (Exception e) {
            // ignora
        }
    }

    /** Vibra com um padrao em ms: [liga, desliga, liga, ...] */
    @PluginMethod
    public void vibrate(PluginCall call) {
        try {
            JSArray p = call.getArray("pattern");
            Vibrator v = (Vibrator) getContext().getSystemService(Context.VIBRATOR_SERVICE);
            if (p != null && v != null) {
                long[] pat = new long[p.length() + 1];
                pat[0] = 0;
                for (int i = 0; i < p.length(); i++) {
                    pat[i + 1] = p.getLong(i);
                }
                if (Build.VERSION.SDK_INT >= 26) {
                    v.vibrate(VibrationEffect.createWaveform(pat, -1));
                } else {
                    v.vibrate(pat, -1);
                }
            }
        } catch (Exception e) {
            // ignora
        }
        call.resolve();
    }

    @Override
    protected void handleOnDestroy() {
        try {
            if (tts != null) {
                tts.stop();
                tts.shutdown();
            }
        } catch (Exception e) {
            // ignora
        }
    }
}
