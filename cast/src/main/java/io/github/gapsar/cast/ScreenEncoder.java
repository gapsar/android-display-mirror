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

// screen -> H.264; keeps running across reconnects because a projection allows only one display
final class ScreenEncoder {
  interface Sink {
    void onFrame(byte[] annexB, boolean keyframe);
  }

  private static final int FPS = 30;

  private final MediaCodec codec;
  private final Surface surface;
  private final VirtualDisplay display;
  private final Sink sink;
  private final Thread thread;
  private volatile boolean running = true;

  ScreenEncoder(MediaProjection projection, int width, int height, Sink sink) throws IOException {
    this.sink = sink;
    MediaFormat format =
        MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height);
    format.setInteger(
        MediaFormat.KEY_BIT_RATE,
        height <= 480 ? 2_000_000 : height <= 720 ? 4_000_000 : 8_000_000);
    format.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
    format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 3);
    format.setInteger(
        MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
    format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0);
    format.setInteger(MediaFormat.KEY_LATENCY, 1);
    format.setInteger(MediaFormat.KEY_PRIORITY, 0);
    format.setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, FPS);
    // refines a still picture after the last change
    format.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000);

    codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC);
    Surface input = null;
    VirtualDisplay virtual = null;
    try {
      codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
      input = codec.createInputSurface();
      codec.start();
      virtual =
          projection.createVirtualDisplay(
              "Projector Cast",
              width,
              height,
              160,
              DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
              input,
              null,
              null);
      if (virtual == null) throw new IOException("no virtual display");
    } catch (RuntimeException | IOException e) {
      if (input != null) input.release();
      codec.release();
      throw e;
    }
    surface = input;
    display = virtual;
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
      display.setSurface(null);
      display.setSurface(surface);
    } catch (IllegalStateException e) {
      CastLog.add("restartStream: " + e);
    }
  }

  // the encode thread owns the codec teardown so it never reads from a released codec
  void stop() {
    running = false;
    display.release();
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
        sink.onFrame(frame, key);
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
