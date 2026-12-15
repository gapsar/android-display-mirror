package io.github.gapsar.cast;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Process;

// karaoke mic: plays the voice on the current media output, and Android mixes it with whatever app plays the song
public class MicService extends Service {
  interface Listener {
    void onMicChanged();
  }

  private static final String ACTION_STOP = "stop";
  private static final String CHANNEL = "mic";
  private static final int NOTIFICATION = 2;
  private static final int RATE = 48000;
  private static final int BLOCK = 240;

  private static Listener listener;
  private static boolean on;
  private static volatile boolean onPhoneSpeaker;
  private static volatile VoiceChain chain;
  // 0..100, kept here so sliders work before and during singing
  private static volatile int volume = 60;
  private static volatile int reverb = 25;
  private static volatile int gate = 40;

  private final Handler main = new Handler(Looper.getMainLooper());
  private volatile Thread thread;

  static void setListener(Listener l) {
    listener = l;
  }

  static boolean isOn() {
    return on;
  }

  // the voice is muted on the phone's own speaker because it sits right next to the mic
  static boolean isOnPhoneSpeaker() {
    return onPhoneSpeaker;
  }

  static int levelPercent() {
    VoiceChain c = chain;
    return c == null ? 0 : toPercent(c.level());
  }

  static boolean turnedDown() {
    VoiceChain c = chain;
    return c != null && c.safety() < 0.7f;
  }

  static void set(int newVolume, int newReverb, int newGate) {
    volume = newVolume;
    reverb = newReverb;
    gate = newGate;
    VoiceChain c = chain;
    if (c != null) apply(c);
  }

  private static void apply(VoiceChain c) {
    float v = volume / 100f;
    c.setGain(6f * v * v);
    c.setReverb(reverb / 100f * 0.6f);
    c.setGate(gate == 0 ? 0 : (float) Math.pow(10, (gate * 0.6 - 60) / 20));
  }

  // same -60..0 dB scale as the gate slider
  private static int toPercent(float level) {
    double db = 20 * Math.log10(level + 1e-6);
    return (int) Math.max(0, Math.min(100, (db + 60) / 0.6));
  }

  static void start(Context context) {
    context.startForegroundService(new Intent(context, MicService.class));
  }

  static void stop(Context context) {
    context.stopService(new Intent(context, MicService.class));
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent == null
        || ACTION_STOP.equals(intent.getAction())
        || checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
      stopSelf();
      return START_NOT_STICKY;
    }
    startForeground(
        NOTIFICATION, notification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
    if (thread == null) {
      Thread t = new Thread(this::run, "mic");
      thread = t;
      on = true;
      t.start();
      changed();
    }
    return START_NOT_STICKY;
  }

  @Override
  public void onDestroy() {
    thread = null;
    on = false;
    onPhoneSpeaker = false;
    changed();
    super.onDestroy();
  }

  private static void changed() {
    if (listener != null) listener.onMicChanged();
  }

  private void run() {
    Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
    AudioRecord in = null;
    AudioTrack out = null;
    try {
      in = openMic();
      out = openOutput();
      if (in.getState() != AudioRecord.STATE_INITIALIZED
          || out.getState() != AudioTrack.STATE_INITIALIZED) {
        throw new IllegalStateException("audio device not available");
      }
      VoiceChain c = new VoiceChain(RATE);
      apply(c);
      chain = c;
      in.startRecording();
      out.play();
      CastLog.add("mic on, output buffer " + out.getBufferSizeInFrames() * 1000 / RATE + " ms");
      loop(in, out, c);
    } catch (RuntimeException e) {
      CastLog.add("mic stopped: " + e);
    } finally {
      chain = null;
      if (in != null) in.release();
      if (out != null) out.release();
      Thread self = Thread.currentThread();
      main.post(
          () -> {
            if (thread == self) stopSelf();
          });
    }
  }

  private static AudioRecord openMic() {
    int min =
        AudioRecord.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT);
    // a phone mic stays a media-quality mic here; voice call modes would drop the speaker to call quality
    return new AudioRecord.Builder()
        .setAudioSource(MediaRecorder.AudioSource.VOICE_PERFORMANCE)
        .setAudioFormat(
            new AudioFormat.Builder()
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_IN_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .build())
        .setBufferSizeInBytes(Math.max(min, BLOCK * 4 * 8))
        .build();
  }

  private static AudioTrack openOutput() {
    int min =
        AudioTrack.getMinBufferSize(
            RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT);
    return new AudioTrack.Builder()
        .setAudioAttributes(
            new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build())
        .setAudioFormat(
            new AudioFormat.Builder()
                .setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .build())
        .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
        .setTransferMode(AudioTrack.MODE_STREAM)
        .setBufferSizeInBytes(Math.max(min, BLOCK * 4 * 2))
        .build();
  }

  private void loop(AudioRecord in, AudioTrack out, VoiceChain c) {
    Thread self = Thread.currentThread();
    float[] block = new float[BLOCK];
    float[] spare = new float[BLOCK];
    boolean mute = true;
    boolean waited = true;
    for (int i = 0; thread == self; i++) {
      long before = System.nanoTime();
      int n = in.read(block, 0, BLOCK, AudioRecord.READ_BLOCKING);
      if (System.nanoTime() - before > 500_000) waited = true;
      if (n < 0) throw new IllegalStateException("read " + n);
      if (i % 100 == 0) {
        AudioDeviceInfo device = out.getRoutedDevice();
        mute = device != null && isPhoneSpeaker(device.getType());
        onPhoneSpeaker = mute;
        // never waiting for the mic means a backlog: its clock outruns the speaker's and the delay would grow
        if (!waited) in.read(spare, 0, BLOCK, AudioRecord.READ_NON_BLOCKING);
        waited = false;
      }
      c.process(block, n);
      if (mute) java.util.Arrays.fill(block, 0, n, 0f);
      int written = out.write(block, 0, n, AudioTrack.WRITE_BLOCKING);
      if (written < 0) throw new IllegalStateException("write " + written);
    }
  }

  private static boolean isPhoneSpeaker(int type) {
    return type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
        || type == AudioDeviceInfo.TYPE_BUILTIN_EARPIECE;
  }

  private Notification notification() {
    getSystemService(NotificationManager.class)
        .createNotificationChannel(
            new NotificationChannel(
                CHANNEL, getString(R.string.mic), NotificationManager.IMPORTANCE_LOW));
    PendingIntent open =
        PendingIntent.getActivity(
            this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
    PendingIntent stop =
        PendingIntent.getService(
            this,
            2,
            new Intent(this, MicService.class).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE);
    return new Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_cast)
        .setContentTitle(getString(R.string.mic_on))
        .setContentIntent(open)
        .setOngoing(true)
        .addAction(new Notification.Action.Builder(null, getString(R.string.stop), stop).build())
        .build();
  }
}
