package io.github.gapsar.cast;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.OutputConfiguration;
import android.hardware.camera2.params.SessionConfiguration;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.os.Handler;
import android.os.HandlerThread;
import android.util.Range;
import android.util.Size;
import android.view.Surface;
import java.util.Collections;
import java.util.concurrent.Executor;

// the back camera streaming into a texture of the mapping renderer
final class CameraFeed {
  private final HandlerThread thread = new HandlerThread("camera");
  private final Handler handler;
  private volatile boolean closed;
  private CameraDevice device;
  private CameraCaptureSession session;

  CameraFeed(Context context, SurfaceTexture frames, Surface surface) {
    thread.start();
    handler = new Handler(thread.getLooper());
    handler.post(() -> open(context, frames, surface));
  }

  // the back camera's sensor orientation in quarter turns, to show it upright on a portrait phone
  static int backRotation(Context context) {
    try {
      CameraManager manager = context.getSystemService(CameraManager.class);
      String id = backId(manager);
      if (id == null) return 0;
      Integer o = manager.getCameraCharacteristics(id).get(CameraCharacteristics.SENSOR_ORIENTATION);
      return o == null ? 0 : (o / 90) % 4;
    } catch (CameraAccessException | RuntimeException e) {
      return 0;
    }
  }

  private static String backId(CameraManager manager) throws CameraAccessException {
    String first = null;
    for (String id : manager.getCameraIdList()) {
      Integer facing = manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING);
      if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) return id;
      if (first == null) first = id;
    }
    return first;
  }

  private void open(Context context, SurfaceTexture frames, Surface surface) {
    if (context.checkSelfPermission(Manifest.permission.CAMERA)
        != PackageManager.PERMISSION_GRANTED) {
      CastLog.add("camera permission missing");
      return;
    }
    try {
      CameraManager manager = context.getSystemService(CameraManager.class);
      String id = backId(manager);
      if (id == null) {
        CastLog.add("no camera");
        return;
      }
      StreamConfigurationMap map =
          manager
              .getCameraCharacteristics(id)
              .get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
      Size size = pick(map == null ? null : map.getOutputSizes(SurfaceTexture.class));
      frames.setDefaultBufferSize(size.getWidth(), size.getHeight());
      manager.openCamera(
          id,
          new CameraDevice.StateCallback() {
            @Override
            public void onOpened(CameraDevice camera) {
              if (closed) {
                camera.close();
                return;
              }
              device = camera;
              startSession(camera, surface);
              CastLog.add("camera " + size.getWidth() + "x" + size.getHeight());
            }

            @Override
            public void onDisconnected(CameraDevice camera) {
              CastLog.add("camera taken by another app");
              camera.close();
              device = null;
            }

            @Override
            public void onError(CameraDevice camera, int error) {
              CastLog.add("camera error " + error);
              camera.close();
              device = null;
            }
          },
          handler);
    } catch (CameraAccessException | SecurityException | IllegalArgumentException e) {
      CastLog.add("camera unavailable: " + e);
    }
  }

  // 16:9 near 1280x720 keeps the encoder and the radio comfortable
  private static Size pick(Size[] sizes) {
    Size best = new Size(1280, 720);
    if (sizes == null) return best;
    int bestScore = Integer.MAX_VALUE;
    for (Size s : sizes) {
      boolean wide = Math.abs(s.getWidth() * 9 - s.getHeight() * 16) < s.getHeight();
      int score = Math.abs(s.getWidth() - 1280) + (wide ? 0 : 100_000);
      if (score < bestScore) {
        bestScore = score;
        best = s;
      }
    }
    return best;
  }

  private void startSession(CameraDevice camera, Surface surface) {
    Executor onCamera = handler::post;
    try {
      camera.createCaptureSession(
          new SessionConfiguration(
              SessionConfiguration.SESSION_REGULAR,
              Collections.singletonList(new OutputConfiguration(surface)),
              onCamera,
              new CameraCaptureSession.StateCallback() {
                @Override
                public void onConfigured(CameraCaptureSession s) {
                  if (closed) {
                    s.close();
                    return;
                  }
                  session = s;
                  try {
                    CaptureRequest.Builder request =
                        camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                    request.addTarget(surface);
                    request.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, new Range<>(30, 30));
                    s.setRepeatingRequest(request.build(), null, handler);
                  } catch (CameraAccessException | IllegalStateException e) {
                    CastLog.add("camera start failed: " + e);
                  }
                }

                @Override
                public void onConfigureFailed(CameraCaptureSession s) {
                  CastLog.add("camera session failed");
                }
              }));
    } catch (CameraAccessException | IllegalStateException e) {
      CastLog.add("camera session: " + e);
    }
  }

  // blocks until the camera has let go of the surface, so the texture can be freed safely
  void close() {
    closed = true;
    Runnable shut =
        () -> {
          if (session != null) session.close();
          if (device != null) device.close();
          session = null;
          device = null;
        };
    java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
    handler.post(
        () -> {
          shut.run();
          done.countDown();
        });
    try {
      done.await(2, java.util.concurrent.TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    thread.quitSafely();
  }
}
