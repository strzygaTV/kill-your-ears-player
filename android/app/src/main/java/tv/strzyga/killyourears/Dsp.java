package tv.strzyga.killyourears;

import androidx.annotation.OptIn;
import androidx.media3.common.C;
import androidx.media3.common.audio.AudioProcessor;
import androidx.media3.common.audio.BaseAudioProcessor;
import androidx.media3.common.util.UnstableApi;
import java.nio.ByteBuffer;
import org.json.JSONArray;
import org.json.JSONObject;

/** Korektor 10-pasmowy + barwa + balans, a przy okazji pomiar poziomów i widma dla wskaźników. */
@OptIn(markerClass = UnstableApi.class)
public class Dsp extends BaseAudioProcessor {
    private static final int[] BANDS = { 31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000 };
    private int ch = 2, sr = 44100;
    private volatile boolean on = true, dirty = true;
    private volatile float pre = 0, bal = 0;
    private volatile float[] gains = new float[10], tone = new float[3];
    private double[][] cf = new double[0][];       // b0 b1 b2 a1 a2
    private double[][] st = new double[0][];       // stan [filtr*kanał][2]
    private float preG = 1, gL = 1, gR = 1;
    private float[] monoBuf = new float[4096];
    private double[] yBuf = new double[8];
    private double lim = 1.0; private long rnd = 0x9E3779B97F4A7C15L;
    private static final double CEIL = 0.977;   // -0.2 dBFS

    // pomiar
    private static final Object M = new Object();
    private static float pkL, pkR; private static double ssL, ssR; private static int n;
    private static final float[] ring = new float[2048]; private static int ri;
    private static int msr = 44100;

    synchronized void setParams(String json) {
        try {
            JSONObject o = new JSONObject(json);
            on = o.optBoolean("on", true); pre = (float) o.optDouble("pre", 0); bal = (float) o.optDouble("bal", 0);
            JSONArray g = o.optJSONArray("g"), t = o.optJSONArray("t");
            float[] ng = new float[10], nt = new float[3];
            for (int i = 0; i < 10 && g != null && i < g.length(); i++) ng[i] = (float) g.optDouble(i, 0);
            for (int i = 0; i < 3 && t != null && i < t.length(); i++) nt[i] = (float) t.optDouble(i, 0);
            gains = ng; tone = nt; dirty = true;
        } catch (Exception e) { }
    }

    private static double[] peak(double f, double q, double db, int sr) {
        double A = Math.pow(10, db / 40), w = 2 * Math.PI * f / sr, al = Math.sin(w) / (2 * q), c = Math.cos(w);
        double a0 = 1 + al / A;
        return new double[]{ (1 + al * A) / a0, -2 * c / a0, (1 - al * A) / a0, -2 * c / a0, (1 - al / A) / a0 };
    }
    private static double[] shelf(boolean low, double f, double db, int sr) {
        double A = Math.pow(10, db / 40), w = 2 * Math.PI * f / sr, c = Math.cos(w), al = Math.sin(w) / 2 * Math.sqrt(2), sq = 2 * Math.sqrt(A) * al;
        double b0, b1, b2, a0, a1, a2;
        if (low) { b0 = A * ((A + 1) - (A - 1) * c + sq); b1 = 2 * A * ((A - 1) - (A + 1) * c); b2 = A * ((A + 1) - (A - 1) * c - sq); a0 = (A + 1) + (A - 1) * c + sq; a1 = -2 * ((A - 1) + (A + 1) * c); a2 = (A + 1) + (A - 1) * c - sq; }
        else { b0 = A * ((A + 1) + (A - 1) * c + sq); b1 = -2 * A * ((A - 1) + (A + 1) * c); b2 = A * ((A + 1) + (A - 1) * c - sq); a0 = (A + 1) - (A - 1) * c + sq; a1 = 2 * ((A - 1) - (A + 1) * c); a2 = (A + 1) - (A - 1) * c - sq; }
        return new double[]{ b0 / a0, b1 / a0, b2 / a0, a1 / a0, a2 / a0 };
    }

    private synchronized void rebuild() {
        java.util.ArrayList<double[]> l = new java.util.ArrayList<>();
        float[] t = tone, g = gains;
        if (Math.abs(t[0]) > .05) l.add(shelf(true, 120, t[0], sr));
        if (Math.abs(t[1]) > .05) l.add(peak(1000, .9, t[1], sr));
        if (Math.abs(t[2]) > .05 && 7000 < sr / 2) l.add(shelf(false, 7000, t[2], sr));
        if (on) for (int i = 0; i < 10; i++) {
            if (Math.abs(g[i]) < .05 || BANDS[i] >= sr / 2 - 500) continue;
            l.add(i == 0 ? shelf(true, BANDS[i], g[i], sr) : i == 9 ? shelf(false, BANDS[i], g[i], sr) : peak(BANDS[i], 1.41, g[i], sr));
        }
        double[][] ncf = l.toArray(new double[0][]);
        if (ncf.length != cf.length || st.length != ncf.length * ch) st = new double[ncf.length * ch][2];
        cf = ncf;
        preG = on ? (float) Math.pow(10, pre / 20) : 1f;
        gL = bal > 0 ? 1 - bal : 1; gR = bal < 0 ? 1 + bal : 1;
        dirty = false;
    }

    @Override
    protected AudioFormat onConfigure(AudioFormat in) throws UnhandledAudioFormatException {
        if (in.encoding != C.ENCODING_PCM_16BIT) throw new UnhandledAudioFormatException(in);
        ch = Math.max(1, in.channelCount); sr = in.sampleRate; msr = sr; dirty = true;
        return in;
    }

    @Override
    public void queueInput(ByteBuffer inb) {
        int len = inb.remaining();
        if (len == 0) return;
        if (dirty) rebuild();
        ByteBuffer out = replaceOutputBuffer(len);
        double[][] f = cf, s = st; int nf = f.length;
        float lp = 0, rp = 0; double ls = 0, rs = 0; int frames = 0;
        int need = len / 2 / ch + 1; if (monoBuf.length < need) monoBuf = new float[need]; float[] mono = monoBuf; int mi = 0;
        // Tor bez obróbki (korektor wyłączony, płaskie ustawienia): próbki przechodzą bit w bit.
        boolean pass = nf == 0 && preG == 1f && gL == 1f && gR == 1f;
        double rel = 1 - Math.exp(-1.0 / (0.08 * sr));     // limiter: powrót wzmocnienia ~80 ms
        double[] y = yBuf.length >= ch ? yBuf : (yBuf = new double[ch]);
        while (inb.remaining() >= 2 * ch) {
            float sum = 0;
            if (pass) {
                for (int c = 0; c < ch; c++) {
                    short v = inb.getShort(); out.putShort(v);
                    double x = v / 32768.0; float a = (float) Math.abs(x);
                    if (c == 0 || ch == 1) { if (a > lp) lp = a; ls += x * x; }
                    if (c == 1 || ch == 1) { if (a > rp) rp = a; rs += x * x; }
                    sum += x;
                }
                mono[mi++] = sum / ch; frames++;
                continue;
            }
            double pk = 0;
            for (int c = 0; c < ch; c++) {
                double x = inb.getShort() / 32768.0 * preG;
                for (int k = 0; k < nf; k++) {
                    double[] q = f[k], z = s[k * ch + c];
                    double o = q[0] * x + z[0];
                    z[0] = q[1] * x - q[3] * o + z[1];
                    z[1] = q[2] * x - q[4] * o;
                    x = o;
                }
                x *= (c == 0 ? gL : c == 1 ? gR : 1);
                y[c] = x; double ax = Math.abs(x); if (ax > pk) pk = ax;
            }
            // Miękki limiter (wspólny dla kanałów) zamiast twardego obcinania: bez trzasków przy podbiciu korektora.
            double tg = pk * lim > CEIL ? CEIL / pk : 1.0;
            if (tg < lim) lim = tg; else lim += (1.0 - lim) * rel;
            for (int c = 0; c < ch; c++) {
                double x = y[c] * lim;
                // Dither TPDF przy zaokrąglaniu do 16 bitów: mniej zniekształceń w cichych fragmentach.
                rnd ^= rnd << 13; rnd ^= rnd >>> 7; rnd ^= rnd << 17; double d1 = (rnd & 0xFFFFFF) / 16777216.0;
                rnd ^= rnd << 13; rnd ^= rnd >>> 7; rnd ^= rnd << 17; double d2 = (rnd & 0xFFFFFF) / 16777216.0;
                long q = Math.round(x * 32768.0 + (d1 - d2));
                if (q > 32767) q = 32767; else if (q < -32768) q = -32768;
                out.putShort((short) q);
                float a = (float) Math.abs(x);
                if (c == 0 || ch == 1) { if (a > lp) lp = a; ls += x * x; }
                if (c == 1 || ch == 1) { if (a > rp) rp = a; rs += x * x; }
                sum += x;
            }
            mono[mi++] = sum / ch; frames++;
        }
        inb.position(inb.limit());
        out.flip();
        synchronized (M) {
            if (lp > pkL) pkL = lp; if (rp > pkR) pkR = rp; ssL += ls; ssR += rs; n += frames;
            for (int i = 0; i < mi; i++) { ring[ri] = mono[i]; ri = (ri + 1) & 2047; }
        }
    }

    @Override protected void onFlush() { st = new double[cf.length * ch][2]; lim = 1.0; }
    @Override protected void onReset() { dirty = true; }

    /** pkL,rmsL,pkR,rmsR (dB) + 32 pasma widma 0..1 */
    static String levels() {
        float[] buf = new float[1024]; float a, b; double sl, sr2; int cnt, sRate;
        synchronized (M) {
            a = pkL; b = pkR; sl = ssL; sr2 = ssR; cnt = n; sRate = msr;
            pkL = pkR = 0; ssL = ssR = 0; n = 0;
            for (int i = 0; i < 1024; i++) buf[i] = ring[(ri - 1024 + i + 2048) & 2047];
        }
        StringBuilder o = new StringBuilder();
        if (cnt == 0) o.append("-90,-90,-90,-90");
        else o.append(db(a)).append(',').append(db(Math.sqrt(sl / cnt))).append(',').append(db(b)).append(',').append(db(Math.sqrt(sr2 / cnt)));
        double[] re = new double[1024], im = new double[1024];
        for (int i = 0; i < 1024; i++) re[i] = buf[i] * (0.5 - 0.5 * Math.cos(2 * Math.PI * i / 1023));
        fft(re, im);
        for (int i = 0; i < 32; i++) {
            double f0 = 25 * Math.pow(800, i / 32.0), f1 = 25 * Math.pow(800, (i + 1) / 32.0);
            int x0 = Math.max(1, (int) Math.floor(f0 / (sRate / 2.0) * 512)), x1 = Math.max(x0 + 1, (int) Math.ceil(f1 / (sRate / 2.0) * 512));
            double m = 0;
            for (int j = x0; j < x1 && j < 512; j++) { double v = Math.hypot(re[j], im[j]) / 512 * 2; if (v > m) m = v; }
            double d = 20 * Math.log10(m + 1e-9), v = cnt == 0 ? 0 : Math.max(0, Math.min(1, (d + 100) / 70));
            o.append(',').append(Math.round(v * 1000) / 1000.0);
        }
        return o.toString();
    }
    private static String db(double v) { return String.valueOf(Math.round(20 * Math.log10(v + 1e-9) * 10) / 10.0); }

    private static void fft(double[] re, double[] im) {
        int n = re.length;
        for (int i = 1, j = 0; i < n; i++) { int bit = n >> 1; for (; (j & bit) != 0; bit >>= 1) j ^= bit; j ^= bit; if (i < j) { double t = re[i]; re[i] = re[j]; re[j] = t; t = im[i]; im[i] = im[j]; im[j] = t; } }
        for (int len = 2; len <= n; len <<= 1) {
            double ang = -2 * Math.PI / len, wr = Math.cos(ang), wi = Math.sin(ang);
            for (int i = 0; i < n; i += len) {
                double cr = 1, ci = 0;
                for (int j = 0; j < len / 2; j++) {
                    int u = i + j, v = i + j + len / 2;
                    double xr = re[v] * cr - im[v] * ci, xi = re[v] * ci + im[v] * cr;
                    re[v] = re[u] - xr; im[v] = im[u] - xi; re[u] += xr; im[u] += xi;
                    double t = cr * wr - ci * wi; ci = cr * wi + ci * wr; cr = t;
                }
            }
        }
    }
}
