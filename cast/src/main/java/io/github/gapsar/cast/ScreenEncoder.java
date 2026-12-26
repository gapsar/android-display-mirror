package io.github.gapsar.cast;

import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.media.projection.MediaProjection;
import android.os.Bundle;
import android.view.Surface;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Locale;

// picture -> H.264; keeps running across reconnects because a projection allows only one display
final class ScreenEncoder {
  // what draws into the encoder: the mirrored phone screen or the mapping renderer
  interface Source {
    void attach(Surface input, int width, int height) throws IOException;

    // a still picture produces no new frame by itself
    void kick();

    void release();
  }

  static final class Mirror implements Source {
    private final MediaProjection projection;
    private VirtualDisplay display;
    private Surface input;

    Mirror(MediaProjection projection) {
      this.projection = projection;
    }

    @Override
    public void attach(Surface surface, int width, int height) throws IOException {
      input = surface;
      display =
          projection.createVirtualDisplay(
              "Projector Cast",
              width,
              height,
              160,
              DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
              surface,
              null,
              null);
      if (display == null) throw new IOException("no virtual display");
    }

    @Override
    public void kick() {
      display.setSurface(null);
      display.setSurface(input);
    }

    @Override
    public void release() {
      if (display != null) display.release();
    }
  }

  interface Sink {
    // blocks while the network cannot keep up
    void onFrame(byte[] annexB, boolean keyframe, long ageMs);
  }

  private static final int FPS = 30;
  private static final int MIN_BITRATE = 800_000;
  private static final long WINDOW_NS = 1_000_000_000L;

  private final MediaCodec codec;
  private final Surface surface;
  private final Source source;
  private final Sink sink;
  private final Thread thread;
  private final int maxBitrate;
  private int bitrate;
  private volatile boolean running = true;

  // encoder thread only
  private long windowStart;
  private long windowBlocked;
  private int goodWindows;
  private long reportStart;
  private long reportBytes;
  private int reportFrames;
  private long reportWorst;

  ScreenEncoder(Source source, int width, int height, Sink sink) throws IOException {
    this.sink = sink;
    MediaFormat format =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
    maxBitrate = height <= 480 ? 2_000_000 : height <= 720 ? 4_000_000 : 8_000_000;
    bitrate = maxBitrate * 3 / 4;
    format.setInteger(MediaFormat.KEY_BIT_RATE, bitrate);
    format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
    // TCP never loses a frame, so regular keyframes only add bursts the wifi has to swallow
    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 60);
    format.setInteger(
        MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
    format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
    format.setInteger(MediaFormat.KEY_LATENCY, 1);
    format.setInteger(MediaFormat.KEY_PRIORITY, 0);
    format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FPS);
    // refines a still picture after the last change
    format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);

    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
    if (codec
        .getCodecInfo()
        .getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        .getEncoderCapabilities()
        .isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
      format.setInteger(
          MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR);
    }
    Surface input = null;
    try {
      codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      input = codec.createInputSurface();
      codec.start();
      source.attach(input, width, height);
    } catch (RuntimeException | IOException e) {
      source.release();
      if (input != null) input.release();
      codec.release();
      throw e;
    }
    surface = input;
    this.source = source;
    thread = new Thread(this::loop, "encoder");
    thread.start();
    CastLog.add("encoding " + width + "x" + height);
  }

  // a new session can only start on a keyframe, and a still screen produces none by itself
  void restartStream() {
    try {
      Bundle params = new Bundle();
      params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
      codec.setParameters(params);
      source.kick();
    } catch (IllegalStateException e) {
      CastLog.add("restartStream: " + e);
    }
  }

  // the encode thread owns the codec teardown so it never reads from a released codec
  void stop() {
    // the source stops drawing first, while the encoder still drains, so it cannot stall on a full queue
    source.release();
    running = false;
  }

  // time spent waiting for the network tells whether the bitrate fits
  private void adapt(long now, long blocked) {
    windowBlocked += blocked;
    if (windowStart == 0) windowStart = now;
    if (now - windowStart < WINDOW_NS) return;
    int next = bitrate;
    if (windowBlocked > 150_000_000L) {
      next = Math.max(MIN_BITRATE, bitrate * 7 / 10);
      goodWindows = 0;
    } else if (windowBlocked < 30_000_000L && ++goodWindows >= 5) {
      next = Math.min(maxBitrate, bitrate + maxBitrate / 10);
      goodWindows = 0;
    }
    windowStart = now;
    windowBlocked = 0;
    if (next == bitrate) return;
    bitrate = next;
    Bundle params = new Bundle();
    params.putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, next);
    codec.setParameters(params);
  }

  private void report(long now, long blocked, int bytes) {
    if (reportStart == 0) reportStart = now;
    reportFrames++;
    reportBytes += bytes;
    reportWorst = Math.max(reportWorst, blocked);
    double seconds = (now - reportStart) / 1e9;
    if (seconds < 10) return;
    CastLog.add(
        String.format(
            Locale.US,
            "%.0f fps, %.1f Mbps (limit %.1f), worst stall %d ms",
            reportFrames / seconds,
            reportBytes * 8 / seconds / 1e6,
            bitrate / 1e6,
            reportWorst / 1_000_000));
    reportStart = now;
    reportFrames = 0;
    reportBytes = 0;
    reportWorst = 0;
  }

  private void loop() {
    MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
    byte[] config = new byte[0];
    try {
      while (running) {
        int index = codec.dequeueOutputBuffer(info, 100_000);
        if (index < 0) continue;
        ByteBuffer buffer = codec.getOutputBuffer(index);
        if (buffer == null || info.size == 0) {
          codec.releaseOutputBuffer(index, false);
          continue;
        }
        buffer.position(info.offset);
        if ((info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
          config = new byte[info.size];
          buffer.get(config);
          codec.releaseOutputBuffer(index, false);
          continue;
        }
        boolean key = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
        int lead = key ? config.length : 0;
        byte[] frame = new byte[lead + info.size];
        System.arraycopy(config, 0, frame, 0, lead);
        buffer.get(frame, lead, info.size);
        codec.releaseOutputBuffer(index, false);
        long before = System.nanoTime();
        // surface frames carry the capture time on the same clock
        long age = before / 1_000_000 - info.presentationTimeUs / 1000;
        sink.onFrame(frame, key, age >= 0 && age < 10_000 ? age : 0);
        long now = System.nanoTime();
        adapt(now, now - before);
        report(now, now - before, frame.length);
      }
    } catch (IllegalStateException e) {
      if (running) CastLog.add("encoder stopped: " + e);
    } finally {
      try {
        codec.stop();
      } catch (IllegalStateException ignored) {
      }
      codec.release();
      surface.release();
    }
  }
}
