package io.github.gapsar.cast;

import java.util.Arrays;

// mic processing for singing through a nearby speaker: rumble cut, howl notches, gate, reverb, limiter
// plain Java without Android types so it can be tested on a computer
final class VoiceChain {
  private static final int N = 2048;
  private static final int HOP = 1024;
  private static final int PEAKS = 3;
  private static final int STEADY_FRAMES = 11;
  private static final int MAX_NOTCHES = 8;
  private static final float CEILING = 0.7f;

  private final float rate;
  private final Biquad[] rumble = {new Biquad(), new Biquad()};
  private final Notch[] notches = new Notch[MAX_NOTCHES];
  private final Reverb reverb;

  // set from the ui thread
  private volatile float gain = 1f;
  private volatile float wet = 0.2f;
  private volatile float gateLevel = 0.01f;
  private volatile float level;

  private float envelope;
  private int hold;
  private float gate;
  private float limiter = 1f;
  private float smoothGain;
  // automatic turn-down: drops fast when the loop runs away, then creeps back up
  private float safety = 1f;
  private int overloaded;
  private int safetyClock;
  private float blockPower;
  private int blockSize;
  private float unbroken;

  private final float[] history = new float[N];
  private int historyPos;
  private int sinceAnalysis;
  private long frames;
  private final float[] window = new float[N];
  private final float[] re = new float[N];
  private final float[] im = new float[N];
  private final float[] db = new float[N / 2];
  private final Track[] tracks = new Track[PEAKS * 2];
  private int notchesPlaced;

  VoiceChain(int sampleRate) {
    rate = sampleRate;
    for (Biquad b : rumble) b.highPass(120f / rate, 0.707f);
    for (int i = 0; i < notches.length; i++) notches[i] = new Notch();
    for (int i = 0; i < tracks.length; i++) tracks[i] = new Track();
    for (int i = 0; i < N; i++) window[i] = (float) (0.5 - 0.5 * Math.cos(2 * Math.PI * i / N));
    reverb = new Reverb(sampleRate);
  }

  void setGain(float value) {
    gain = value;
  }

  void setReverb(float value) {
    wet = value;
  }

  // sounds quieter than this (0..1) are treated as background
  void setGate(float value) {
    gateLevel = value;
  }

  float level() {
    return level;
  }

  int notchesPlaced() {
    return notchesPlaced;
  }

  void process(float[] buf, int n) {
    float targetGain = gain;
    float reverbAmount = wet;
    float threshold = gateLevel;
    float fall = (float) Math.exp(-1 / (0.05 * rate));
    float open = 1 - (float) Math.exp(-1 / (0.003 * rate));
    float close = 1 - (float) Math.exp(-1 / (0.08 * rate));
    float recover = 1 - (float) Math.exp(-1 / (0.25 * rate));
    float glide = 1 - (float) Math.exp(-1 / (0.02 * rate));
    for (int i = 0; i < n; i++) {
      float x = rumble[1].run(rumble[0].run(buf[i]));
      envelope = Math.max(Math.abs(x), envelope * fall);
      // stays open a little below the threshold so note endings are not chopped
      if (envelope > threshold || (hold > 0 && envelope > threshold * 0.6f)) {
        hold = (int) (0.25f * rate);
      } else if (hold > 0) {
        hold--;
      }
      gate += (hold > 0 ? open : close) * ((hold > 0 ? 1f : 0f) - gate);

      history[historyPos] = x;
      historyPos = (historyPos + 1) % N;
      if (++sinceAnalysis >= HOP) {
        sinceAnalysis = 0;
        findHowl();
      }
      for (Notch notch : notches) if (notch.depth < 0) x = notch.filter.run(x);

      smoothGain += glide * (targetGain * safety - smoothGain);
      x *= gate * smoothGain;
      x += reverbAmount * reverb.run(x);
      float peak = Math.abs(x) * limiter;
      if (peak > CEILING) limiter *= CEILING / peak;
      else limiter += recover * (1f - limiter);
      buf[i] = x * limiter;
      if (limiter < 0.7f) overloaded++;
      blockPower += buf[i] * buf[i];
      if (++blockSize >= rate * 0.05f) {
        // words and breaths make dips; several mixed howl tones drone on without any
        unbroken = blockPower / blockSize > 0.01f ? unbroken + 0.05f : 0;
        blockPower = 0;
        blockSize = 0;
        if (unbroken > 3f) {
          turnDown(0.6f);
          unbroken = 2f;
        }
      }
    }
    level = envelope;
    safetyClock += n;
    if (safetyClock >= rate * 0.4f) {
      // a voice leaves gaps under the limiter, a howl does not
      if (overloaded > safetyClock * 0.75f) turnDown(0.6f);
      else safety = Math.min(1f, safety * 1.004f);
      overloaded = 0;
      safetyClock = 0;
    }
  }

  private void turnDown(float factor) {
    safety = Math.max(0.06f, safety * factor);
  }

  // 1 = untouched, lower when the app had to turn the mic down to stop a howl
  float safety() {
    return safety;
  }

  // howling is a lone, perfectly steady tone; a sung note has overtones and wavers by a few hertz
  private void findHowl() {
    frames++;
    for (Notch notch : notches) {
      if (notch.depth < 0 && frames - notch.since > 30 * rate / HOP) notch.depth = 0;
    }
    for (int i = 0; i < N; i++) {
      re[i] = history[(historyPos + i) % N] * window[i];
      im[i] = 0;
    }
    fft(re, im);
    for (int i = 0; i < N / 2; i++) {
      db[i] = (float) (10 * Math.log10(re[i] * re[i] + im[i] * im[i] + 1e-12));
    }
    for (Track t : tracks) t.seen = false;
    int lo = (int) (150 * N / rate);
    int hi = (int) (10000 * N / rate);
    // full scale sine is 20log10(N/4); ignore anything under -50 dB of it
    float floor = (float) (20 * Math.log10(N / 4.0)) - 50;
    int[] best = new int[PEAKS];
    Arrays.fill(best, -1);
    for (int k = lo; k < hi; k++) {
      if (db[k] < floor || db[k] < db[k - 1] || db[k] <= db[k + 1]) continue;
      for (int b = 0; b < PEAKS; b++) {
        if (best[b] < 0 || db[k] > db[best[b]]) {
          System.arraycopy(best, b, best, b + 1, PEAKS - 1 - b);
          best[b] = k;
          break;
        }
      }
    }
    for (int k : best) {
      if (k < 0 || !lonely(k)) continue;
      float a = db[k - 1];
      float b = db[k];
      float c = db[k + 1];
      follow((k + 0.5f * (a - c) / (a - 2 * b + c)) * rate / N);
    }
    for (Track t : tracks) if (!t.seen) t.count = 0;
  }

  private boolean lonely(int k) {
    float p = db[k];
    if (p - around(k - 8, 3) < 18 || p - around(k + 8, 3) < 18) return false;
    return p - peakNear(2 * k) > 30 && p - peakNear(3 * k) > 30 && p - peakNear(k / 2) > 12;
  }

  private float around(int k, int r) {
    float max = -200;
    for (int i = Math.max(1, k - r); i <= Math.min(N / 2 - 1, k + r); i++) max = Math.max(max, db[i]);
    return max;
  }

  private float peakNear(int k) {
    return k >= N / 2 - 3 ? -200 : around(k, 2);
  }

  private void follow(float hz) {
    Track free = null;
    for (Track t : tracks) {
      if (t.count == 0) {
        free = t;
      } else if (!t.seen && Math.abs(t.hz - hz) < 12) {
        t.seen = true;
        t.min = Math.min(t.min, hz);
        t.max = Math.max(t.max, hz);
        t.hz = hz;
        if (t.max - t.min > 3f) t.restart(hz);
        else if (++t.count >= STEADY_FRAMES) {
          t.count = 0;
          placeNotch(hz);
        }
        return;
      }
    }
    if (free != null) {
      free.restart(hz);
      free.seen = true;
    }
  }

  private void placeNotch(float hz) {
    Notch pick = null;
    for (Notch n : notches) {
      if (n.depth < 0 && Math.abs(n.hz - hz) < hz * 0.04f) pick = n;
    }
    if (pick == null) {
      for (Notch n : notches) {
        if (n.depth == 0) {
          pick = n;
          break;
        }
        if (pick == null || n.since < pick.since) pick = n;
      }
      pick.depth = 0;
      pick.hz = hz;
    }
    pick.depth = Math.max(-40, pick.depth - 16);
    pick.since = frames;
    pick.filter.peak(hz / rate, 6f, pick.depth);
    notchesPlaced++;
    turnDown(0.8f);
  }

  private static void fft(float[] re, float[] im) {
    int n = re.length;
    for (int i = 1, j = 0; i < n; i++) {
      int bit = n >> 1;
      for (; (j & bit) != 0; bit >>= 1) j ^= bit;
      j ^= bit;
      if (i < j) {
        float t = re[i];
        re[i] = re[j];
        re[j] = t;
        t = im[i];
        im[i] = im[j];
        im[j] = t;
      }
    }
    for (int len = 2; len <= n; len <<= 1) {
      double step = -2 * Math.PI / len;
      for (int k = 0; k < len / 2; k++) {
        float wr = (float) Math.cos(step * k);
        float wi = (float) Math.sin(step * k);
        for (int i = k; i < n; i += len) {
          int j = i + len / 2;
          float xr = re[j] * wr - im[j] * wi;
          float xi = re[j] * wi + im[j] * wr;
          re[j] = re[i] - xr;
          im[j] = im[i] - xi;
          re[i] += xr;
          im[i] += xi;
        }
      }
    }
  }

  private static final class Track {
    int count;
    boolean seen;
    float hz;
    float min;
    float max;

    void restart(float f) {
      count = 1;
      hz = min = max = f;
    }
  }

  private static final class Notch {
    final Biquad filter = new Biquad();
    float hz;
    float depth;
    long since;
  }

  private static final class Biquad {
    private float b0 = 1;
    private float b1;
    private float b2;
    private float a1;
    private float a2;
    private float z1;
    private float z2;

    void highPass(float f, float q) {
      double w = 2 * Math.PI * f;
      double alpha = Math.sin(w) / (2 * q);
      double c = Math.cos(w);
      set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha);
    }

    void peak(float f, float q, float gainDb) {
      double w = 2 * Math.PI * f;
      double alpha = Math.sin(w) / (2 * q);
      double c = Math.cos(w);
      double a = Math.pow(10, gainDb / 40);
      set(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a);
    }

    private void set(double b0, double b1, double b2, double a0, double a1, double a2) {
      this.b0 = (float) (b0 / a0);
      this.b1 = (float) (b1 / a0);
      this.b2 = (float) (b2 / a0);
      this.a1 = (float) (a1 / a0);
      this.a2 = (float) (a2 / a0);
    }

    float run(float x) {
      float y = b0 * x + z1;
      z1 = b1 * x - a1 * y + z2;
      z2 = b2 * x - a2 * y;
      return y;
    }
  }

  // small Schroeder room
  private static final class Reverb {
    private final float[][] combs = new float[4][];
    private final int[] combPos = new int[4];
    private final float[] damp = new float[4];
    private final float[][] passes = new float[2][];
    private final int[] passPos = new int[2];

    Reverb(int rate) {
      int[] c = {1557, 1617, 1491, 1422};
      int[] p = {225, 556};
      for (int i = 0; i < 4; i++) combs[i] = new float[c[i] * rate / 44100];
      for (int i = 0; i < 2; i++) passes[i] = new float[p[i] * rate / 44100];
    }

    float run(float x) {
      float out = 0;
      for (int i = 0; i < 4; i++) {
        float y = combs[i][combPos[i]];
        damp[i] = y * 0.7f + damp[i] * 0.3f;
        combs[i][combPos[i]] = x + damp[i] * 0.78f;
        combPos[i] = (combPos[i] + 1) % combs[i].length;
        out += y;
      }
      out *= 0.35f;
      for (int i = 0; i < 2; i++) {
        float y = passes[i][passPos[i]];
        float in = out + y * 0.5f;
        passes[i][passPos[i]] = in;
        passPos[i] = (passPos[i] + 1) % passes[i].length;
        out = y - in * 0.5f;
      }
      return out;
    }
  }
}
