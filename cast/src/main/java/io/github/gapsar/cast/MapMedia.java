package io.github.gapsar.cast;

import android.content.ContentResolver;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// copies picked, shared or dropped media into the app, so the layout still works after the source app lets go
final class MapMedia {
  interface Done {
    void onImported(int added, int failed);
  }

  private static final ExecutorService worker = Executors.newSingleThreadExecutor();

  static void importAll(Context context, List<Uri> uris, Runnable release, Done done) {
    Context app = context.getApplicationContext();
    Handler main = new Handler(Looper.getMainLooper());
    MapScene scene = MapScene.INSTANCE;
    worker.execute(
        () -> {
          int added = 0;
          int failed = 0;
          for (Uri uri : uris) {
            try {
              Imported m = copy(app, uri);
              main.post(() -> scene.add(m.type, m.path, m.aspect));
              added++;
            } catch (IOException | RuntimeException e) {
              CastLog.add("cannot add " + uri + ": " + e);
              failed++;
            }
          }
          if (release != null) main.post(release);
          int a = added;
          int f = failed;
          main.post(
              () -> {
                scene.save(app);
                done.onImported(a, f);
              });
        });
  }

  private static final class Imported {
    int type;
    String path;
    float aspect;
  }

  private static Imported copy(Context context, Uri uri) throws IOException {
    ContentResolver resolver = context.getContentResolver();
    String mime = resolver.getType(uri);
    boolean video = mime != null && mime.startsWith("video/");
    if (mime == null || !(video || mime.startsWith("image/"))) {
      throw new IOException("not an image or video: " + mime);
    }
    File dir = new File(context.getFilesDir(), "media");
    if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("no media folder");
    File file = new File(dir, System.currentTimeMillis() + "-" + Math.abs(uri.hashCode()));
    try (InputStream in = resolver.openInputStream(uri);
        OutputStream out = new FileOutputStream(file)) {
      if (in == null) throw new IOException("cannot open");
      byte[] buf = new byte[1 << 16];
      for (int n; (n = in.read(buf)) > 0; ) out.write(buf, 0, n);
    } catch (IOException e) {
      file.delete();
      throw e;
    }
    Imported m = new Imported();
    m.type = video ? MapScene.VIDEO : MapScene.IMAGE;
    m.path = file.getAbsolutePath();
    try {
      m.aspect = video ? videoAspect(m.path) : imageAspect(file);
    } catch (IOException | RuntimeException e) {
      file.delete();
      throw new IOException("unreadable " + (video ? "video" : "image"), e);
    }
    return m;
  }

  private static float imageAspect(File file) throws IOException {
    // small decode: the size already accounts for EXIF rotation
    Bitmap b =
        ImageDecoder.decodeBitmap(
            ImageDecoder.createSource(file),
            (decoder, info, source) -> {
              int w = info.getSize().getWidth();
              int h = info.getSize().getHeight();
              float scale = Math.min(1f, 256f / Math.max(w, h));
              decoder.setTargetSize(Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)));
            });
    float aspect = b.getWidth() / (float) b.getHeight();
    b.recycle();
    return aspect;
  }

  static float videoAspect(String path) throws IOException {
    MediaMetadataRetriever r = new MediaMetadataRetriever();
    try {
      r.setDataSource(path);
      float w = Float.parseFloat(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
      float h = Float.parseFloat(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
      String rot = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION);
      boolean sideways = rot != null && (rot.equals("90") || rot.equals("270"));
      return sideways ? h / w : w / h;
    } finally {
      r.release();
    }
  }

  // small preview for the phone's editor; null if the file cannot be read
  static Bitmap thumbnail(MapScene.Layer layer) {
    try {
      if (layer.type == MapScene.VIDEO) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
          r.setDataSource(layer.path);
          return r.getScaledFrameAtTime(0, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, 480, 480);
        } finally {
          r.release();
        }
      }
      return ImageDecoder.decodeBitmap(
          ImageDecoder.createSource(new File(layer.path)),
          (decoder, info, source) -> {
            int w = info.getSize().getWidth();
            int h = info.getSize().getHeight();
            float scale = Math.min(1f, 480f / Math.max(w, h));
            decoder.setTargetSize(Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)));
          });
    } catch (IOException | RuntimeException e) {
      return null;
    }
  }

  private MapMedia() {}
}
