package io.github.gapsar.cast;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.util.AttributeSet;
import android.view.MotionEvent;
import android.view.View;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// phone-side picture of the projector frame: tap to select, drag corners or the whole surface, pinch to resize
public class MapEditorView extends View implements MapScene.Listener {
  interface Saver {
    void onEdited();
  }

  private static final ExecutorService thumbs = Executors.newSingleThreadExecutor();

  private final MapScene scene = MapScene.INSTANCE;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Map<String, Bitmap> previews = new HashMap<>();
  private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
  private final Paint bitmapPaint = new Paint(Paint.FILTER_BITMAP_FLAG);
  private final Matrix matrix = new Matrix();
  private final Path path = new Path();
  private final RectF frame = new RectF();
  private final float density;
  private Saver saver;

  // gesture state
  private long dragging;
  private int corner = -1;
  private float lastX;
  private float lastY;
  private float[] pinchStart;
  private float pinchDistance;
  private float pinchAngle;
  private float pinchCx;
  private float pinchCy;
  private boolean fine;

  public MapEditorView(Context context, AttributeSet attrs) {
    super(context, attrs);
    density = getResources().getDisplayMetrics().density;
    line.setStyle(Paint.Style.STROKE);
  }

  void setSaver(Saver s) {
    saver = s;
  }

  // corners move at a third of the finger's speed, for the last pixel of alignment
  void setFine(boolean on) {
    fine = on;
  }

  @Override
  protected void onAttachedToWindow() {
    super.onAttachedToWindow();
    scene.addListener(this);
  }

  @Override
  protected void onDetachedFromWindow() {
    scene.removeListener(this);
    super.onDetachedFromWindow();
  }

  @Override
  public void onSceneChanged() {
    if (Looper.myLooper() == Looper.getMainLooper()) invalidate();
    else main.post(this::invalidate);
  }

  // drop point in scene coordinates, for media dragged in from another app
  float[] toScene(float x, float y) {
    return new float[] {(x - frame.left) / frame.width(), (y - frame.top) / frame.height()};
  }

  @Override
  protected void onDraw(Canvas canvas) {
    float aspect = scene.frameAspect();
    float pad = 12 * density;
    float w = getWidth() - 2 * pad;
    float h = getHeight() - 2 * pad;
    if (w / h > aspect) w = h * aspect;
    else h = w / aspect;
    frame.set((getWidth() - w) / 2, (getHeight() - h) / 2, (getWidth() + w) / 2, (getHeight() + h) / 2);
    canvas.drawColor(Color.rgb(40, 40, 40));
    fill.setColor(Color.BLACK);
    canvas.drawRect(frame, fill);

    List<MapScene.Layer> layers = scene.snapshot();
    long selected = scene.selected();
    for (MapScene.Layer l : layers) {
      float[] c = toView(l.corners);
      if (l.type == MapScene.MASK) {
        fill.setColor(Color.argb(150, 200, 40, 40));
        canvas.drawPath(quad(c), fill);
        continue;
      }
      if (l.live()) {
        fill.setColor(l.type == MapScene.SCREEN ? Color.rgb(30, 60, 110) : Color.rgb(30, 90, 60));
        canvas.drawPath(quad(c), fill);
        label(canvas, c, l);
        continue;
      }
      Bitmap b = preview(l);
      if (b == null) {
        fill.setColor(Color.DKGRAY);
        canvas.drawPath(quad(c), fill);
      } else {
        float bw = b.getWidth(), bh = b.getHeight();
        float[] img = {0, 0, bw, 0, bw, bh, 0, bh};
        // the corner of the picture that lands on each surface corner after clockwise turns
        float[] src = new float[8];
        for (int i = 0; i < 4; i++) {
          int k = ((i - l.rotation) % 4 + 4) % 4;
          src[2 * i] = img[2 * k];
          src[2 * i + 1] = img[2 * k + 1];
        }
        matrix.setPolyToPoly(src, 0, c, 0, 4);
        canvas.drawBitmap(b, matrix, bitmapPaint);
      }
    }
    for (MapScene.Layer l : layers) {
      float[] c = toView(l.corners);
      boolean sel = l.id == selected;
      line.setStrokeWidth((sel ? 3 : 1.5f) * density);
      line.setColor(sel ? Color.rgb(255, 200, 0) : Color.rgb(60, 150, 255));
      canvas.drawPath(quad(c), line);
      if (!sel) continue;
      for (int i = 0; i < 4; i++) {
        fill.setColor(i == corner ? Color.WHITE : Color.rgb(255, 200, 0));
        canvas.drawCircle(c[2 * i], c[2 * i + 1], 9 * density, fill);
      }
    }
  }

  private void label(Canvas canvas, float[] c, MapScene.Layer l) {
    float cx = (c[0] + c[2] + c[4] + c[6]) / 4;
    float cy = (c[1] + c[3] + c[5] + c[7]) / 4;
    text.setColor(Color.WHITE);
    text.setTextSize(14 * density);
    text.setTextAlign(Paint.Align.CENTER);
    String name =
        getContext().getString(l.type == MapScene.SCREEN ? R.string.map_screen : R.string.map_camera);
    canvas.drawText(name, cx, cy + 5 * density, text);
  }

  private Path quad(float[] c) {
    path.reset();
    path.moveTo(c[0], c[1]);
    for (int i = 1; i < 4; i++) path.lineTo(c[2 * i], c[2 * i + 1]);
    path.close();
    return path;
  }

  private float[] toView(float[] q) {
    float[] out = new float[8];
    for (int i = 0; i < 4; i++) {
      out[2 * i] = frame.left + q[2 * i] * frame.width();
      out[2 * i + 1] = frame.top + q[2 * i + 1] * frame.height();
    }
    return out;
  }

  private Bitmap preview(MapScene.Layer l) {
    if (l.path == null) return null;
    if (previews.containsKey(l.path)) return previews.get(l.path);
    previews.put(l.path, null);
    thumbs.execute(
        () -> {
          Bitmap b = MapMedia.thumbnail(l);
          main.post(
              () -> {
                previews.put(l.path, b);
                invalidate();
              });
        });
    return null;
  }

  @Override
  public boolean onTouchEvent(MotionEvent e) {
    float x = e.getX();
    float y = e.getY();
    switch (e.getActionMasked()) {
      case MotionEvent.ACTION_DOWN:
        pick(x, y);
        lastX = x;
        lastY = y;
        getParent().requestDisallowInterceptTouchEvent(true);
        invalidate();
        return true;
      case MotionEvent.ACTION_POINTER_DOWN:
        if (e.getPointerCount() == 2 && dragging != 0) startPinch(e);
        return true;
      case MotionEvent.ACTION_MOVE:
        if (dragging == 0) return true;
        if (pinchStart != null && e.getPointerCount() >= 2) pinch(e);
        else if (pinchStart == null) move(x - lastX, y - lastY);
        lastX = x;
        lastY = y;
        return true;
      case MotionEvent.ACTION_POINTER_UP:
        // carry on with the finger that stays, without a jump
        pinchStart = null;
        int stay = e.getActionIndex() == 0 ? 1 : 0;
        lastX = e.getX(stay);
        lastY = e.getY(stay);
        corner = -1;
        return true;
      case MotionEvent.ACTION_UP:
      case MotionEvent.ACTION_CANCEL:
        if (dragging != 0 && saver != null) saver.onEdited();
        dragging = 0;
        corner = -1;
        pinchStart = null;
        invalidate();
        return true;
      default:
        return true;
    }
  }

  // a handle of the selected surface wins, then the topmost surface under the finger
  private void pick(float x, float y) {
    dragging = 0;
    corner = -1;
    MapScene.Layer sel = scene.find(scene.selected());
    if (sel != null) {
      float[] c = toView(sel.corners);
      float best = 32 * density;
      for (int i = 0; i < 4; i++) {
        float d = (float) Math.hypot(c[2 * i] - x, c[2 * i + 1] - y);
        if (d < best) {
          best = d;
          corner = i;
        }
      }
      if (corner >= 0) {
        dragging = sel.id;
        return;
      }
    }
    List<MapScene.Layer> layers = scene.snapshot();
    for (int i = layers.size() - 1; i >= 0; i--) {
      MapScene.Layer l = layers.get(i);
      if (MapMath.contains(toView(l.corners), x, y)) {
        dragging = l.id;
        scene.select(l.id);
        return;
      }
    }
  }

  private void move(float dx, float dy) {
    MapScene.Layer l = scene.find(dragging);
    if (l == null) return;
    float sx = dx / frame.width();
    float sy = dy / frame.height();
    float[] c = l.corners;
    if (corner >= 0) {
      float k = fine ? 1 / 3f : 1f;
      c[2 * corner] += sx * k;
      c[2 * corner + 1] += sy * k;
    } else {
      for (int i = 0; i < 4; i++) {
        c[2 * i] += sx;
        c[2 * i + 1] += sy;
      }
    }
    scene.setCorners(l.id, c);
  }

  private void startPinch(MotionEvent e) {
    MapScene.Layer l = scene.find(dragging);
    if (l == null) return;
    pinchStart = l.corners.clone();
    corner = -1;
    pinchDistance = distance(e);
    pinchAngle = angle(e);
    // scene units are not square, so rotate in view pixels
    pinchCx = 0;
    pinchCy = 0;
    for (int i = 0; i < 4; i++) {
      pinchCx += pinchStart[2 * i] / 4;
      pinchCy += pinchStart[2 * i + 1] / 4;
    }
  }

  private void pinch(MotionEvent e) {
    float d = distance(e);
    if (pinchDistance < 1 || d < 1) return;
    float scale = d / pinchDistance;
    double turn = angle(e) - pinchAngle;
    float cos = (float) Math.cos(turn);
    float sin = (float) Math.sin(turn);
    float w = frame.width();
    float h = frame.height();
    float[] c = new float[8];
    for (int i = 0; i < 4; i++) {
      float px = (pinchStart[2 * i] - pinchCx) * w * scale;
      float py = (pinchStart[2 * i + 1] - pinchCy) * h * scale;
      c[2 * i] = pinchCx + (px * cos - py * sin) / w;
      c[2 * i + 1] = pinchCy + (px * sin + py * cos) / h;
    }
    scene.setCorners(dragging, c);
  }

  private static float distance(MotionEvent e) {
    return (float) Math.hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0));
  }

  private static float angle(MotionEvent e) {
    return (float) Math.atan2(e.getY(1) - e.getY(0), e.getX(1) - e.getX(0));
  }
}
