package br.com.fabio.ritmoalerta.nativo;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Motor da corrida em Java puro (sem Android): distancia, ritmo, blocos, parciais e alertas.
 * Port fiel da logica que antes rodava no JavaScript (onPosition / tick / advanceBlock),
 * agora independente do WebView, que o Android congela com a tela apagada.
 *
 * Todos os instantes (t, now) estao na MESMA linha do tempo, em ms. O servico usa
 * SystemClock.elapsedRealtime(); o teste usa o relogio da trilha. wallOffset converte para hora real.
 */
public class RunEngine {

    public interface Sink {
        void tone(int kind);        // 1 rapido, 2 lento, 3 ok, 4 transicao
        void vibrate(long[] pattern);
        void speak(String text);
    }

    public static final int TONE_FAST = 1, TONE_SLOW = 2, TONE_OK = 3, TONE_TRANSITION = 4;

    public static class Block {
        public String label = "";
        public String type = "time";      // "time" (s) ou "distance" (m)
        public double value = 0;
        public boolean hasZone = false;
        public String zoneName = "";
        public double zoneMin = 0, zoneMax = 0;   // s/km
        public double metaSec = 0;                // guia de prova: meta de tempo do bloco por distancia (0 = sem guia)
    }

    private static class Pt { long t; double lat, lng; Pt(long t, double lat, double lng){ this.t=t; this.lat=lat; this.lng=lng; } }
    private static class DH { long t; double d; DH(long t, double d){ this.t=t; this.d=d; } }
    private static class LogEntry {
        String label, zoneName, reason, prescribedType; boolean hasZone; double targetMin, targetMax, prescribedValue; int timeSec, distanceM;
    }
    private static class Split { int km, distM, timeSec; Split(int k, int d, int t){ km=k; distM=d; timeSec=t; } }

    private final List<Block> blocks;
    private final Sink sink;
    private volatile boolean voice;
    private final long wallOffset;

    // fase
    private boolean warmup = true;
    private int warmupGood = 0;
    private final long warmupStart;
    private boolean paused = false, done = false, stopped = false, finalized = false;
    private long runStart = 0, pausedAcc = 0, pausedAt = 0;
    private long startedAtWall;

    // contadores
    private int blockIndex = 0, totalTimeSec = 0, blockTimeSec = 0, splitStartSec = 0;
    private double totalDistance = 0, blockDistance = 0;
    private String lastAlertStatus = "target";
    private int lastReminderAt = 0;
    private int lastVoiceCueAt = -100;
    private int nextMarkM = 200;          // proximo marco de 200 m dentro do tiro
    private final List<Double> markTimes = new ArrayList<Double>(Arrays.asList(0.0)); // tempo do bloco em cada marco (0 = inicio)
    private boolean cue60Done = false, cue10Done = false;
    private boolean cue50Done = false;     // aviso de 50 m do fim do tiro
    private final List<Integer> tiroPaces = new ArrayList<Integer>(); // ritmo (s/km) de cada tiro concluido, para a leitura ao fim de cada tiro
    private int cdLast = 99;                // ultimo numero da contagem regressiva falado
    private static final String[] NUM = { "", "Um", "Dois", "Três", "Quatro", "Cinco", "Seis", "Sete", "Oito", "Nove" };


    // GPS
    private double lastAcc = Double.NaN;
    private long lastFixNow = 0;
    private double lastLat = Double.NaN, lastLng = Double.NaN;
    private int fixCount = 0;
    private String gpsError = null;
    private Pt anchor = null;
    private final List<Pt> points = new ArrayList<Pt>();
    private final List<DH> distHist = new ArrayList<DH>();
    private long lastSpeedAt = 0;
    private final List<Pt> pausePts = new ArrayList<Pt>();
    private int autoResumes = 0;

    // registros
    private final List<Split> splits = new ArrayList<Split>();
    private final List<LogEntry> log = new ArrayList<LogEntry>();
    private final List<double[]> trace = new ArrayList<double[]>();
    private final List<Integer> paceLog = new ArrayList<Integer>();
    private final List<String> diag = new ArrayList<String>();

    public RunEngine(List<Block> blocks, boolean voice, Sink sink, long nowMs, long wallNowMs) {
        this.blocks = blocks;
        this.voice = voice;
        this.sink = sink;
        this.wallOffset = wallNowMs - nowMs;
        this.warmupStart = nowMs;
        this.startedAtWall = wallNowMs;
        logDiag("[\"eng\",\"" + VERSION + "\",45,60,3]");   // versao, janela tempo/limiar, janela facil, margem (s/km)
    }

    public void setVoice(boolean v) { voice = v; }

    /* ------------------------------------------------------------------ utilitarios */

    static double haversine(double lat1, double lon1, double lat2, double lon2) {
        double R = 6371000;
        double dLat = (lat2 - lat1) * Math.PI / 180, dLon = (lon2 - lon1) * Math.PI / 180;
        double a = Math.sin(dLat / 2) * Math.sin(dLat / 2)
            + Math.cos(lat1 * Math.PI / 180) * Math.cos(lat2 * Math.PI / 180) * Math.sin(dLon / 2) * Math.sin(dLon / 2);
        return R * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
    }

    private static boolean slowOk(double minPace) { return minPace >= 340; }
    /** Intervalo (s) entre lembretes enquanto fora da faixa: 8 s em tiro/bloco curto; 20 s em bloco longo por tempo. */
    private static int alertRepeatSec(Block b) {
        return (b != null && "time".equals(b.type) && b.value > 300) ? 20 : 8;
    }
    /** Versao do motor (vai na trilha, para o relatorio saber qual motor rodou). */
    public static final String VERSION = "2026-12-29a";
    /** Margem (s/km) alem da faixa antes de alertar. So em bloco longo por tempo (tempo/limiar/facil): faixa de 6 s/km
     *  e estreita demais para GPS e para a natureza humana. Tiros e blocos curtos: sem margem. */
    private static double alertMargin(Block b) {
        return (b != null && "time".equals(b.type) && b.value > 300) ? 3.0 : 0.0;
    }
    /** Janela (s) do ritmo usado nos alertas. Tiro/bloco curto: curta e reativa. Bloco longo por tempo: mais longa, para o
     *  ruido de GPS (arvores, predios) nao gerar alerta falso. Fácil/longao: 60 s; tempo/limiar (faixa < 5:40): 45 s. */
    private static int alertWindowSec(Block b) {
        if (b == null || isShortBlock(b)) return 12;
        if ("time".equals(b.type) && b.value > 300) return (b.hasZone && b.zoneMin < 340) ? 45 : 60;
        return 15;
    }
    private static boolean isShortBlock(Block b) {
        return b != null && (("time".equals(b.type) && b.value <= 180) || ("distance".equals(b.type) && b.value <= 400));
    }
    /** Tiro = bloco por distancia, de qualidade (faixa mais rapida que 5:40/km) e com 400 m ou mais. */
    /** Guia de prova: bloco por distancia com meta de tempo. Avisa a cada 500 m quanto esta a frente/atras do plano. */
    private static boolean isGuide(Block b) {
        return b != null && "distance".equals(b.type) && b.metaSec > 0 && b.value >= 1000;
    }
    private static int markStep(Block b) { return isGuide(b) ? 500 : 200; }
    private static boolean isTiro(Block b) {
        return b != null && "distance".equals(b.type) && b.hasZone && b.zoneMin < 340 && b.value >= 400;
    }
    private int countTiros() { int n = 0; for (Block b : blocks) if (isTiro(b)) n++; return n; }
    private Block currentBlock() { return blockIndex < blocks.size() ? blocks.get(blockIndex) : null; }

    private void logDiag(String entry) { if (diag.size() < 900) diag.add(entry); }

    private void tone(int k) { try { sink.tone(k); } catch (Exception e) { /* alerta perdido nao derruba o treino */ } }
    private void vib(long[] p) { try { sink.vibrate(p); } catch (Exception e) { } }
    private void say(String s) { try { sink.speak(s); } catch (Exception e) { } }

    /* ------------------------------------------------------------------ GPS */

    private void autoResumeCheck(long t, double lat, double lng, double acc, long now) {
        if (!Double.isNaN(acc) && acc > 20) return;
        List<Pt> keep = new ArrayList<Pt>();
        for (Pt q : pausePts) if (t - q.t <= 14000) keep.add(q);
        pausePts.clear(); pausePts.addAll(keep);
        pausePts.add(new Pt(t, lat, lng));
        Pt a = pausePts.get(0);
        if (t - a.t >= 9000 && haversine(a.lat, a.lng, lat, lng) >= 25) {
            autoResumes++;
            resumeInternal(now);
        }
    }

    public synchronized void onFix(long t, double lat, double lng, double acc, double speed, long now) {
        if (done || stopped) return;
        long prevFix = lastFixNow;
        lastFixNow = now;
        lastAcc = acc;
        lastLat = lat; lastLng = lng;
        fixCount++;
        if (paused) { autoResumeCheck(t, lat, lng, acc, now); return; }
        gpsError = null;
        if (prevFix > 0 && now - prevFix > 3000) {
            logDiag("[\"fixgap\"," + (prevFix + wallOffset) + "," + (now - prevFix) + "]");
        }
        // trilha bruta
        long lastTr = trace.isEmpty() ? 0 : (long) trace.get(trace.size() - 1)[0] - wallOffset;
        if (trace.size() < 20000 && (t - lastTr >= 1000)) {
            trace.add(new double[] { t + wallOffset, Math.round(lat * 1e6) / 1e6, Math.round(lng * 1e6) / 1e6,
                Double.isNaN(acc) ? Double.NaN : Math.round(acc * 10) / 10.0,
                Double.isNaN(speed) ? Double.NaN : Math.round(speed * 100) / 100.0,
                Math.max(0, Math.round((now - t) / 1000.0)) });
        }
        // aquecimento: precisao <= 20 m em 3 leituras seguidas
        if (warmup) {
            if (!Double.isNaN(acc) && acc <= 20) warmupGood++; else warmupGood = 0;
            if (warmupGood >= 3) endWarmup(true, now);
            return;
        }
        Pt pt = new Pt(t, lat, lng);
        double a = Double.isNaN(acc) ? 20 : acc;
        if (a > 30) return;
        points.add(pt);
        if (points.size() > 60) points.remove(0);
        Pt anc = anchor;
        if (anc == null) { if (a > 10) return; anchor = pt; return; }
        double dtA = (pt.t - anc.t) / 1000.0;
        // perto de um marco do tiro (200 m, 50 m do fim, fim): nao espera o salto de ~3 s da ancora
        boolean early = false;
        if (dtA >= 1) {
            Block eb = currentBlock();
            if (eb != null && "distance".equals(eb.type)) {
                double thrE = eb.value;
                if (isTiro(eb)) {
                    if (nextMarkM <= eb.value - 150) thrE = Math.min(thrE, nextMarkM);
                    if (!cue50Done) thrE = Math.min(thrE, eb.value - 55);
                }
                double P = haversine(anc.lat, anc.lng, pt.lat, pt.lng);
                if (P / dtA <= 8 && P >= Math.max(2, a * 0.5) && blockDistance + P >= thrE) early = true;
            }
        }
        if (dtA < 3 && !early) return;
        double d = haversine(anc.lat, anc.lng, pt.lat, pt.lng);
        if (dtA <= 0 || d / dtA > 8) { anchor = pt; return; }
        double thr = Math.max(2, a * 0.5);
        if (d < thr) return;
        anchor = pt;
        accumulate(d, pt.t, now);
        // tiro: aviso a cada 200 m (ritmo do trecho + quanto falta)
        Block tb = currentBlock();
        if (isTiro(tb) && !done) {
            double spdT = d / dtA;
            while (blockDistance >= nextMarkM && tb.value - nextMarkM >= 150) {
                double over = blockDistance - nextMarkM;
                double tCross = blockElapsedAt(t, now) - (spdT > 0.5 ? over / spdT : 0);
                int n = markTimes.size();                 // marcos ja registrados (inclui o inicio)
                int back = Math.min(2, n);                // pace das ultimas 400 m (suaviza o arredondamento)
                double tFrom = markTimes.get(n - back);
                double segKm = markStep(tb) / 1000.0;
                double segPace = Math.max(1.0, tCross - tFrom) / (segKm * back); // s/km
                int rem = (int) Math.round(tb.value - nextMarkM);
                double tAdj = Math.max(markTimes.get(n - 1) + 1, tCross);
                double gap = isGuide(tb) ? (tb.metaSec * nextMarkM / tb.value - tAdj) : 0;   // + = a frente do plano
                announceMark(nextMarkM, rem, segPace, now, isGuide(tb), gap);
                markTimes.add(tAdj);
                nextMarkM += markStep(tb);
            }
        }
        // tiro: aviso quando faltam 50 m
        if (isTiro(tb) && !done && !cue50Done && tb.value - blockDistance <= 55 && tb.value - blockDistance > 0) {
            cue50Done = true;
            vib(new long[] { 120, 60, 120, 60, 250 });
            logDiag("[\"m50\"," + (now + wallOffset) + "," + blockIndex + "]");
            if (voice) { say("Cinquenta metros."); lastVoiceCueAt = totalTimeSec - 12; }
        }
        // fim de bloco por distancia: confere na hora (nao espera o proximo tick)
        Block b = currentBlock();
        if (b != null && "distance".equals(b.type) && blockDistance >= b.value && !done) {
            // o ponto de ancora anda em saltos de ~3 s (10-12 m): o excedente e a parte do ultimo salto
            // que ja pertence ao proximo bloco. Devolve-o (distancia e tempo) em vez de contar no tiro.
            double ov = blockDistance - b.value;
            double spd = d / dtA;
            int carryT = spd > 0.5 ? (int) Math.round(ov / spd) : 0;
            carryT = Math.max(0, Math.min(carryT, blockTimeSec - 1));
            advanceBlock("distancia-completa", now, ov, carryT);
        }
    }

    /** Tempo (s, fracionario) desde o inicio do bloco no instante do fix: usa a hora do fix, nao a da entrega. */
    private double blockElapsedAt(long t, long now) {
        double fr = (now - runStart - pausedAcc) / 1000.0 - totalTimeSec;
        if (fr < 0) fr = 0;
        if (fr > 1.5) fr = 1.5;
        double lat = Math.max(0, Math.min(3000, now - t)) / 1000.0;
        return Math.max(0, blockTimeSec + fr - lat);
    }

    /** Soma um trecho percorrido ao treino, ao bloco e aos parciais por km. */
    private void accumulate(double d, long ptT, long now) {
        pushDistHist(ptT, totalDistance + d);
        lastSpeedAt = now;
        totalDistance += d;
        blockDistance += d;
        while (totalDistance >= (splits.size() + 1) * 1000.0) {
            Split sp = new Split(splits.size() + 1, 1000, Math.max(1, totalTimeSec - splitStartSec));
            splits.add(sp);
            splitStartSec = totalTimeSec;
            announceSplit(sp);
        }
    }

    /** Na troca de bloco, o trecho ancora -> ultimo ponto ainda nao contado pertence ao bloco que acaba (nao ao proximo). */
    private void flushPending(long now) {
        if (warmup || anchor == null || points.isEmpty()) return;
        Pt last = points.get(points.size() - 1);
        double dtA = (last.t - anchor.t) / 1000.0;
        if (dtA <= 0) return;
        double d = haversine(anchor.lat, anchor.lng, last.lat, last.lng);
        if (d / dtA > 8 || d < 2) return;
        anchor = last;
        accumulate(d, last.t, now);
    }

    private void endWarmup(boolean gpsOk, long now) {
        if (!warmup) return;
        warmup = false;
        points.clear(); trace.clear(); anchor = null; distHist.clear();
        runStart = now;
        pausedAcc = 0;
        startedAtWall = now + wallOffset;
        vib(new long[] { 150, 80, 150 });
        tone(TONE_OK);
    }

    private void pushDistHist(long t, double dist) {
        distHist.add(new DH(t, dist));
        while (distHist.size() > 2 && t - distHist.get(0).t > 75000) distHist.remove(0);
    }

    private double windowPace(int wsec, long now) {
        if (distHist.size() < 2 || lastSpeedAt == 0 || (now - lastSpeedAt) > 15000) return Double.NaN;
        DH last = distHist.get(distHist.size() - 1), ref = distHist.get(0);
        for (int q = distHist.size() - 1; q >= 0; q--) {
            if (last.t - distHist.get(q).t >= wsec * 1000L) { ref = distHist.get(q); break; }
        }
        double dts = (last.t - ref.t) / 1000.0;
        if (dts < wsec * 0.5) return Double.NaN;
        double v = (last.d - ref.d) / dts;
        return v < 0.8 ? Double.NaN : 1000.0 / v;
    }

    private double currentPace(long now) {
        Block blk = currentBlock();
        if (distHist.size() >= 2 && lastSpeedAt > 0 && (now - lastSpeedAt) < 8000) {
            double W = alertWindowSec(blk) * 1000.0;
            W = Math.min(W, Math.max(8000, blockTimeSec * 1000.0));
            DH last = distHist.get(distHist.size() - 1), ref = distHist.get(0);
            for (int q = distHist.size() - 1; q >= 0; q--) {
                if (last.t - distHist.get(q).t >= W) { ref = distHist.get(q); break; }
            }
            double dts = (last.t - ref.t) / 1000.0;
            if (dts >= Math.min(5.0, W / 2000.0 + 3)) {
                double v = (last.d - ref.d) / dts;
                if (v < 0.8) return Double.NaN;
                return 1000.0 / v;
            }
        }
        if (points.size() < 2) return Double.NaN;
        Pt nw = points.get(points.size() - 1);
        int earliestIdx = -1;
        for (int i = points.size() - 1; i >= 0; i--) {
            if (nw.t - points.get(i).t > 12000) { earliestIdx = Math.min(i + 1, points.size() - 1); break; }
            earliestIdx = i;
        }
        if (earliestIdx < 0) return Double.NaN;
        Pt earliest = points.get(earliestIdx);
        if (earliest == nw) return Double.NaN;
        double dt = (nw.t - earliest.t) / 1000.0, dd = 0;
        for (int j = earliestIdx; j < points.size() - 1; j++) {
            dd += haversine(points.get(j).lat, points.get(j).lng, points.get(j + 1).lat, points.get(j + 1).lng);
        }
        if (dd < 8 || dt < 3) return Double.NaN;
        return dt / (dd / 1000.0);
    }

    /* ------------------------------------------------------------------ relogio */

    public synchronized void tick(long now) {
        if (done || stopped || paused) return;
        if (warmup) {
            if (now - warmupStart > 90000) endWarmup(false, now); // sem sinal bom em 90 s: comeca mesmo assim
            return;
        }
        int target = (int) Math.max(0, (now - runStart - pausedAcc) / 1000);
        while (totalTimeSec < target && !done) {
            boolean last = (totalTimeSec + 1 == target);
            stepSecond(now, last);
        }
    }

    private void stepSecond(long now, boolean last) {
        Block block = currentBlock();
        if (block == null) { done = true; return; }
        totalTimeSec++;
        blockTimeSec++;
        double pace = Double.NaN;
        if (last) {
            pace = currentPace(now);
            double zp = windowPace(30, now);
            double zsrc = !Double.isNaN(zp) ? zp : pace;
            paceLog.add(Double.isNaN(zsrc) ? 0 : (int) Math.round(zsrc));
        } else {
            paceLog.add(0); // segundo reposto apos atraso: sem ritmo
        }
        // contagem regressiva: ultimos 10 s de um bloco por tempo (descanso/aquecimento) que vem antes de um tiro
        boolean counting = false;
        if ("time".equals(block.type) && block.value > 15 && blockIndex + 1 < blocks.size() && isTiro(blocks.get(blockIndex + 1))) {
            int leftCd = (int) Math.round(block.value) - blockTimeSec;
            if (leftCd >= 1 && leftCd <= 10) {
                counting = true;
                if (last && leftCd != cdLast) {
                    cdLast = leftCd;
                    if (leftCd <= 3) vib(new long[] { 70 });
                    if (voice) say(leftCd == 10 ? "Tiro em dez" : NUM[leftCd]);
                    if (leftCd == 10) logDiag("[\"cd\"," + (now + wallOffset) + "," + blockIndex + "]");
                }
            }
        }
        // alerta: dispara ao SAIR da faixa e repete a cada ~8 s enquanto fora
        boolean evalNow = totalTimeSec % 5 == 0 || (blockTimeSec <= 30 && blockTimeSec % 2 == 0);
        if (last && evalNow && !counting && !Double.isNaN(pace) && block.hasZone) {
            double mg = alertMargin(block);
            String status = pace < block.zoneMin - mg ? "fast"
                : ((pace > block.zoneMax + mg && !slowOk(block.zoneMin)) ? "slow" : "target");
            // nos primeiros 10 s a janela de ritmo ainda inclui o bloco anterior (ex.: recuperacao): nao acusa 'lento'
            if ("slow".equals(status) && blockTimeSec <= 10) status = "target";
            boolean changed = !status.equals(lastAlertStatus);
            boolean due = !"target".equals(status) && (totalTimeSec - lastReminderAt) >= alertRepeatSec(block);
            if (changed || due) {
                if ("fast".equals(status)) { tone(TONE_FAST); vib(new long[] { 100, 60, 100 }); }
                else if ("slow".equals(status)) { tone(TONE_SLOW); vib(new long[] { 300 }); }
                else if (changed) tone(TONE_OK);
                logDiag("[\"alert\"," + (now + wallOffset) + ",\"" + status + "\"," + (int) Math.round(pace) + "," + blockIndex + "," + blockTimeSec + "]");
                // em bloco de qualidade, diz o ritmo e o que fazer (so o bip nao informa o tamanho do desvio)
                if (voice && !"target".equals(status) && block.zoneMin < 340 && !cue50Done && totalTimeSec - lastVoiceCueAt >= 20
                    && !("slow".equals(status) && blockTimeSec <= 20)) { // na largada o ritmo ainda esta subindo: nao manda 'mais rapido'
                    int pm = (int) Math.floor(pace / 60), ps = (int) Math.round(pace % 60);
                    if (ps == 60) { pm++; ps = 0; }
                    say(pm + " e " + ps + ". " + ("fast".equals(status) ? "Mais devagar." : "Mais rápido."));
                    lastVoiceCueAt = totalTimeSec;
                }
                if (!"target".equals(status)) lastReminderAt = totalTimeSec;
                lastAlertStatus = status;
            }
        }
        // avisos finais do treino: ultimo minuto e ultimos 10 s (ultimo bloco, por tempo)
        if (last && blockIndex == blocks.size() - 1 && "time".equals(block.type)) {
            int left = (int) Math.round(block.value) - blockTimeSec;
            if (!cue60Done && left <= 60 && left > 30 && block.value > 75) {
                cue60Done = true;
                vib(new long[] { 150, 80, 150 });
                tone(TONE_TRANSITION);
                if (voice) say("Falta um minuto.");
                logDiag("[\"cue\"," + (now + wallOffset) + ",60]");
            }
            if (!cue10Done && left <= 10 && left > 3 && block.value > 20) {
                cue10Done = true;
                vib(new long[] { 100, 60, 100, 60, 100 });
                tone(TONE_TRANSITION);
                if (voice) say("Dez segundos.");
                logDiag("[\"cue\"," + (now + wallOffset) + ",10]");
            }
        }
        boolean fin = ("time".equals(block.type) && blockTimeSec >= block.value)
            || ("distance".equals(block.type) && blockDistance >= block.value);
        if (fin) {
            double ov = "distance".equals(block.type) ? Math.max(0, blockDistance - block.value) : 0;
            advanceBlock("time".equals(block.type) ? "tempo-completo" : "distancia-completa", now, ov, 0);
        }
    }

    /* ------------------------------------------------------------------ blocos */

    private LogEntry entry(Block b, String reason) { return entry(b, reason, 0, 0); }

    private LogEntry entry(Block b, String reason, double carryDist, int carryTime) {
        LogEntry e = new LogEntry();
        e.label = b.label; e.hasZone = b.hasZone; e.zoneName = b.hasZone ? b.zoneName : "";
        e.targetMin = b.zoneMin; e.targetMax = b.zoneMax;
        e.timeSec = Math.max(1, blockTimeSec - carryTime); e.distanceM = (int) Math.round(blockDistance - carryDist);
        e.reason = reason; e.prescribedType = b.type; e.prescribedValue = b.value;
        return e;
    }

    private void advanceBlock(String reason, long now) { advanceBlock(reason, now, 0, 0); }

    private void advanceBlock(String reason, long now, double carryDist, int carryTime) {
        Block block = currentBlock();
        if (block == null) return;
        flushPending(now);
        LogEntry le = entry(block, reason, carryDist, carryTime);
        log.add(le);
        logDiag("[\"block\"," + (now + wallOffset) + "," + blockIndex + ",\"" + reason + "\"," + le.timeSec + "," + le.distanceM + "]");
        blockIndex++;
        blockTimeSec = carryTime;
        blockDistance = carryDist;
        lastAlertStatus = "target";
        int stepN = markStep(currentBlock());
        nextMarkM = ((int) (carryDist / stepN)) * stepN + stepN;
        markTimes.clear(); markTimes.add((double) carryTime);
        if (isGuide(currentBlock())) logDiag("[\"guide\"," + (now + wallOffset) + "," + blockIndex + "," + (int) Math.round(currentBlock().metaSec) + "]");
        cue50Done = false;
        cdLast = 99;
        lastReminderAt = totalTimeSec - 4; // 1o aviso do novo bloco ja pode sair apos ~4 s
        vib(new long[] { 80, 60, 80 });
        tone(TONE_TRANSITION);
        // ao fim de cada tiro, le o ritmo dele e dos anteriores ("Tiro 1, 4 e 27. Tiro 2, 4 e 19.")
        if (isTiro(block) && le.distanceM >= 0.8 * block.value) {
            tiroPaces.add((int) Math.round(le.timeSec * 1000.0 / Math.max(1, le.distanceM)));
            if (voice && countTiros() >= 2) {
                StringBuilder sb = new StringBuilder();
                for (int i = 0; i < tiroPaces.size(); i++) {
                    int p = tiroPaces.get(i);
                    sb.append("Tiro ").append(i + 1).append(", ").append(p / 60).append(" e ").append(p % 60).append(". ");
                }
                say(sb.toString().trim());
            }
        }
        if (voice && isTiro(currentBlock())) say("Vai!");
        if (blockIndex >= blocks.size()) {
            done = true;
            finalizeSplits();
            if (voice) say("Treino concluído.");
        }
    }

    private void announceMark(int markM, int remM, double paceSec, long now, boolean guide, double gapSec) {
        vib(new long[] { 70, 50, 70, 50, 70 });
        int pm = (int) Math.floor(paceSec / 60), ps = (int) Math.round(paceSec % 60);
        if (ps == 60) { pm++; ps = 0; }
        logDiag("[\"mark\"," + (now + wallOffset) + "," + markM + "," + (int) Math.round(paceSec) + "," + blockIndex + "," + (int) Math.round(gapSec) + "]");
        if (!voice) return;
        if (guide) {
            int g = (int) Math.round(Math.abs(gapSec));
            String st = g < 2 ? "No plano." : (g + (g == 1 ? " segundo " : " segundos ") + (gapSec > 0 ? "à frente." : "atrás."));
            say(markM + " metros. " + st + " Faltam " + remM + ".");
        } else {
            say(markM + " metros. " + pm + " e " + ps + ". Faltam " + remM + ".");
        }
        lastVoiceCueAt = totalTimeSec - 12; // evita 'mais devagar/rapido' colado no aviso de marco
    }

    private void announceSplit(Split sp) {
        vib(new long[] { 60, 40, 60 });
        if (!voice) return;
        double p = sp.timeSec / (sp.distM / 1000.0);
        int m = (int) Math.floor(p / 60), sec = (int) Math.round(p % 60);
        if (sec == 60) { m++; sec = 0; }
        say("Quilômetro " + sp.km + ". Ritmo " + m + " minutos e " + sec + " segundos.");
    }

    private void finalizeSplits() {
        if (finalized) return;
        finalized = true;
        double remM = totalDistance - splits.size() * 1000.0;
        int remT = totalTimeSec - splitStartSec;
        if (remM >= 50 && remT > 0) splits.add(new Split(splits.size() + 1, (int) Math.round(remM), remT));
    }

    /* ------------------------------------------------------------------ comandos */

    public synchronized void skipBlock(long now) {
        if (paused || done || stopped || warmup) return;
        advanceBlock("pulado-manualmente", now);
    }

    public synchronized void pause(long now) {
        if (paused || done || stopped) return;
        paused = true;
        logDiag("[\"pause\"," + (now + wallOffset) + "," + totalTimeSec + "]");
        pausedAt = now;
        pausePts.clear();
    }

    public synchronized void resume(long now) { resumeInternal(now); }

    private void resumeInternal(long now) {
        if (!paused) return;
        paused = false;
        logDiag("[\"resume\"," + (now + wallOffset) + "," + totalTimeSec + "]");
        if (!warmup) pausedAcc += (now - pausedAt);
        // o que foi percorrido durante a pausa nao conta
        anchor = null;
        distHist.clear();
    }

    /** Encerra manualmente: fecha o bloco em andamento e a ultima parcial. */
    public synchronized void stop(long now) {
        if (stopped) return;
        if (!done) {
            Block block = currentBlock();
            if (block != null && (blockTimeSec > 0 || blockDistance > 0)
                && (log.isEmpty() || !log.get(log.size() - 1).label.equals(block.label))) {
                log.add(entry(block, "sessao-encerrada-aqui"));
            }
            finalizeSplits();
        }
        stopped = true;
    }

    public synchronized void setGpsError(String msg) { gpsError = msg; }
    public synchronized boolean isDone() { return done; }
    public synchronized boolean isStopped() { return stopped; }
    public synchronized boolean isWarmup() { return warmup; }
    public synchronized int getTotalTimeSec() { return totalTimeSec; }
    public synchronized double getTotalDistance() { return totalDistance; }
    public synchronized int getBlockIndex() { return blockIndex; }
    public synchronized int splitCount() { return splits.size(); }
    public synchronized int logCount() { return log.size(); }
    public synchronized double paceNow(long now) { return currentPace(now); }
    public synchronized int getAutoResumes() { return autoResumes; }
    public synchronized List<Integer> getPaceLog() { return new ArrayList<Integer>(paceLog); }
    public synchronized boolean isPaused() { return paused; }
    public synchronized int getFixCount() { return fixCount; }
    public synchronized long lastFixAgeMs(long now) { return lastFixNow == 0 ? -1 : now - lastFixNow; }

    /** Texto curto para a notificacao. */
    public synchronized String summary(long now) {
        if (warmup) return "Aquecendo o GPS…";
        double p = currentPace(now);
        String ps = Double.isNaN(p) ? "--:--" : clock((int) Math.round(p));
        return (paused ? "Pausado · " : "") + clock(totalTimeSec) + " · "
            + String.format(Locale.US, "%.2f", totalDistance / 1000.0).replace('.', ',') + " km · " + ps + "/km";
    }

    private static String clock(int s) {
        int m = s / 60, r = s % 60;
        if (m >= 60) return (m / 60) + ":" + two(m % 60) + ":" + two(r);
        return two(m) + ":" + two(r);
    }
    private static String two(int v) { return v < 10 ? "0" + v : "" + v; }

    /* ------------------------------------------------------------------ JSON */

    public static String esc(String s) {
        if (s == null) return "";
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '"' || c == '\\') b.append('\\').append(c);
            else if (c == '\n') b.append("\\n");
            else if (c == '\r') b.append("\\r");
            else if (c == '\t') b.append("\\t");
            else if (c < 0x20) b.append(' ');
            else b.append(c);
        }
        return b.toString();
    }
    private static String num(double v, int dec) {
        if (Double.isNaN(v) || Double.isInfinite(v)) return "null";
        if (dec == 0) return String.valueOf(Math.round(v));
        return String.format(Locale.US, "%." + dec + "f", v);
    }

    private void appendSplits(StringBuilder b) {
        b.append('[');
        for (int i = 0; i < splits.size(); i++) {
            Split s = splits.get(i);
            if (i > 0) b.append(',');
            b.append("{\"km\":").append(s.km).append(",\"distM\":").append(s.distM).append(",\"timeSec\":").append(s.timeSec).append('}');
        }
        b.append(']');
    }

    private void appendLog(StringBuilder b) {
        b.append('[');
        for (int i = 0; i < log.size(); i++) {
            LogEntry e = log.get(i);
            if (i > 0) b.append(',');
            b.append("{\"label\":\"").append(esc(e.label)).append("\",\"zoneName\":\"").append(esc(e.zoneName)).append('"')
                .append(",\"targetMin\":").append(e.hasZone ? num(e.targetMin, 0) : "null")
                .append(",\"targetMax\":").append(e.hasZone ? num(e.targetMax, 0) : "null")
                .append(",\"timeSec\":").append(e.timeSec).append(",\"distanceM\":").append(e.distanceM)
                .append(",\"reason\":\"").append(esc(e.reason)).append('"')
                .append(",\"prescribedType\":\"").append(esc(e.prescribedType)).append('"')
                .append(",\"prescribedValue\":").append(num(e.prescribedValue, 0)).append('}');
        }
        b.append(']');
    }

    /** Estado leve, lido pela interface a cada segundo. */
    public synchronized String stateJson(long now) {
        StringBuilder b = new StringBuilder(512);
        double p = (warmup || paused || done) ? Double.NaN : currentPace(now);
        b.append("{\"running\":").append(!stopped && !done)
            .append(",\"warmup\":").append(warmup)
            .append(",\"paused\":").append(paused)
            .append(",\"done\":").append(done)
            .append(",\"stopped\":").append(stopped)
            .append(",\"gpsError\":").append(gpsError == null ? "null" : "\"" + esc(gpsError) + "\"")
            .append(",\"lastAcc\":").append(num(lastAcc, 1))
            .append(",\"fixAgeMs\":").append(lastFixNow == 0 ? "null" : String.valueOf(now - lastFixNow))
            .append(",\"fixCount\":").append(fixCount)
            .append(",\"hasPoints\":").append(!points.isEmpty())
            .append(",\"lastLat\":").append(num(lastLat, 6))
            .append(",\"lastLng\":").append(num(lastLng, 6))
            .append(",\"blockIndex\":").append(blockIndex)
            .append(",\"blockTimeSec\":").append(blockTimeSec)
            .append(",\"blockDistance\":").append(num(blockDistance, 1))
            .append(",\"totalTimeSec\":").append(totalTimeSec)
            .append(",\"totalDistance\":").append(num(totalDistance, 1))
            .append(",\"splitStartSec\":").append(splitStartSec)
            .append(",\"pace\":").append(num(p, 1))
            .append(",\"startedAtMs\":").append(startedAtWall)
            .append(",\"autoResumes\":").append(autoResumes)
            .append(",\"splits\":");
        appendSplits(b);
        b.append(",\"log\":");
        appendLog(b);
        b.append('}');
        return b.toString();
    }

    /** Resultado completo (fim da corrida ou copia de seguranca). */
    public synchronized String finalJson() {
        StringBuilder b = new StringBuilder(8192);
        b.append("{\"startedAtMs\":").append(startedAtWall)
            .append(",\"totalTimeSec\":").append(totalTimeSec)
            .append(",\"totalDistanceM\":").append(Math.round(totalDistance))
            .append(",\"completed\":").append(done)
            .append(",\"stopped\":").append(stopped)
            .append(",\"autoResumes\":").append(autoResumes)
            .append(",\"splits\":");
        appendSplits(b);
        b.append(",\"log\":");
        appendLog(b);
        b.append(",\"paceLog\":[");
        for (int i = 0; i < paceLog.size(); i++) { if (i > 0) b.append(','); b.append(paceLog.get(i)); }
        b.append("],\"diag\":[");
        for (int i = 0; i < diag.size(); i++) { if (i > 0) b.append(','); b.append(diag.get(i)); }
        b.append("],\"points\":[");
        for (int i = 0; i < trace.size(); i++) {
            double[] r = trace.get(i);
            if (i > 0) b.append(',');
            b.append('[').append((long) r[0]).append(',').append(num(r[1], 6)).append(',').append(num(r[2], 6)).append(',')
                .append(num(r[3], 1)).append(',').append(num(r[4], 2)).append(',').append((long) r[5]).append(']');
        }
        b.append("]}");
        return b.toString();
    }
}
