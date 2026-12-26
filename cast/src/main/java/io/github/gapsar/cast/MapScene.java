package io.github.gapsar.cast;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

// the projection-mapping layout: surfaces drawn back to front, edited on the phone and rendered for the projector
final class MapScene {
  static final int IMAGE = 0;
  static final int VIDEO = 1;
  static final int MASK = 2;
  // live sources: what the phone shows, and its back camera
  static final int SCREEN = 3;
  static final int CAMERA = 4;

  static final class Layer {
    final long id;
    final int type;
    final String path;
    final float aspect;
    final float[] corners;
    // quarter turns clockwise of the picture inside its surface
    int rotation;

    Layer(long id, int type, String path, float aspect, float[] corners, int rotation) {
      this.id = id;
      this.type = type;
      this.path = path;
      this.aspect = aspect;
      this.corners = corners;
      this.rotation = rotation;
    }

    boolean live() {
      return type == SCREEN || type == CAMERA;
    }

    // width / height as shown, after rotation
    float shownAspect() {
      return rotation % 2 == 0 ? aspect : 1 / aspect;
    }

    Layer copy() {
      return new Layer(id, type, path, aspect, corners.clone(), rotation);
    }
  }

  interface Listener {
    void onSceneChanged();
  }

  static final MapScene INSTANCE = new MapScene();

  private final List<Layer> layers = new ArrayList<>();
  private final List<Listener> listeners = new CopyOnWriteArrayList<>();
  private long nextId = 1;
  private long selected;
  private boolean outlines = true;
  private boolean sound;
  private float frameAspect = 16f / 9f;
  private boolean loaded;
  private int version;

  void addListener(Listener l) {
    listeners.add(l);
  }

  void removeListener(Listener l) {
    listeners.remove(l);
  }

  synchronized List<Layer> snapshot() {
    List<Layer> out = new ArrayList<>(layers.size());
    for (Layer l : layers) out.add(l.copy());
    return out;
  }

  synchronized int version() {
    return version;
  }

  synchronized long selected() {
    return selected;
  }

  synchronized boolean outlines() {
    return outlines;
  }

  synchronized boolean sound() {
    return sound;
  }

  synchronized float frameAspect() {
    return frameAspect;
  }

  synchronized Layer find(long id) {
    for (Layer l : layers) if (l.id == id) return l.copy();
    return null;
  }

  synchronized boolean isEmpty() {
    return layers.isEmpty();
  }

  long add(int type, String path, float aspect) {
    return add(type, path, aspect, 0);
  }

  long add(int type, String path, float aspect, int rotation) {
    long id;
    synchronized (this) {
      id = nextId++;
      float size = type == MASK ? 0.3f : 0.6f;
      float shown = rotation % 2 == 0 ? aspect : 1 / aspect;
      float[] c = MapMath.centered(shown, frameAspect, size);
      // stagger new surfaces so they do not hide each other exactly
      float shift = (layers.size() % 5) * 0.04f;
      for (int i = 0; i < 8; i++) c[i] += shift;
      layers.add(new Layer(id, type, path, aspect, c, rotation));
      selected = id;
    }
    changed();
    return id;
  }

  // false if the new shape would fold over itself
  boolean setCorners(long id, float[] corners) {
    if (!MapMath.isConvex(corners)) return false;
    synchronized (this) {
      Layer l = locate(id);
      if (l == null) return false;
      System.arraycopy(corners, 0, l.corners, 0, 8);
    }
    changed();
    return true;
  }

  void select(long id) {
    synchronized (this) {
      if (selected == id) return;
      selected = id;
    }
    changed();
  }

  // returns the media file to delete, if any
  String remove(long id) {
    String path = null;
    synchronized (this) {
      Layer l = locate(id);
      if (l == null) return null;
      layers.remove(l);
      if (selected == id) selected = layers.isEmpty() ? 0 : layers.get(layers.size() - 1).id;
      path = l.path;
      for (Layer other : layers) if (path != null && path.equals(other.path)) path = null;
    }
    changed();
    return path;
  }

  void toFront(long id) {
    synchronized (this) {
      Layer l = locate(id);
      if (l == null) return;
      layers.remove(l);
      layers.add(l);
    }
    changed();
  }

  void reset(long id) {
    synchronized (this) {
      Layer l = locate(id);
      if (l == null) return;
      float[] c = MapMath.centered(l.shownAspect(), frameAspect, l.type == MASK ? 0.3f : 0.6f);
      System.arraycopy(c, 0, l.corners, 0, 8);
    }
    changed();
  }

  void rotate(long id) {
    synchronized (this) {
      Layer l = locate(id);
      if (l == null) return;
      l.rotation = (l.rotation + 1) % 4;
    }
    changed();
  }

  synchronized boolean has(int type) {
    for (Layer l : layers) if (l.type == type) return true;
    return false;
  }

  void setOutlines(boolean on) {
    synchronized (this) {
      outlines = on;
    }
    changed();
  }

  void setSound(boolean on) {
    synchronized (this) {
      sound = on;
    }
    changed();
  }

  // surfaces keep their place on the wall when the output size changes, so this only affects new ones
  void setFrameAspect(float aspect) {
    synchronized (this) {
      if (Math.abs(aspect - frameAspect) < 1e-3f) return;
      frameAspect = aspect;
    }
    changed();
  }

  private Layer locate(long id) {
    for (Layer l : layers) if (l.id == id) return l;
    return null;
  }

  private void changed() {
    synchronized (this) {
      version++;
    }
    for (Listener l : listeners) l.onSceneChanged();
  }

  synchronized void load(Context context) {
    if (loaded) return;
    loaded = true;
    SharedPreferences prefs = context.getSharedPreferences("mapping", Context.MODE_PRIVATE);
    try {
      JSONObject root = new JSONObject(prefs.getString("scene", "{}"));
      outlines = root.optBoolean("outlines", true);
      sound = root.optBoolean("sound", false);
      frameAspect = (float) root.optDouble("frameAspect", 16.0 / 9.0);
      JSONArray list = root.optJSONArray("layers");
      for (int i = 0; list != null && i < list.length(); i++) {
        JSONObject o = list.getJSONObject(i);
        String path = o.optString("path", null);
        if (path != null && !new File(path).exists()) continue;
        JSONArray c = o.getJSONArray("corners");
        float[] corners = new float[8];
        for (int k = 0; k < 8; k++) corners[k] = (float) c.getDouble(k);
        layers.add(
            new Layer(
                nextId++,
                o.getInt("type"),
                path,
                (float) o.optDouble("aspect", 1),
                corners,
                o.optInt("rotation", 0)));
      }
    } catch (JSONException e) {
      CastLog.add("mapping layout unreadable: " + e);
    }
    version++;
  }

  synchronized void save(Context context) {
    try {
      JSONObject root = new JSONObject();
      root.put("outlines", outlines);
      root.put("sound", sound);
      root.put("frameAspect", frameAspect);
      JSONArray list = new JSONArray();
      for (Layer l : layers) {
        JSONObject o = new JSONObject();
        o.put("type", l.type);
        if (l.path != null) o.put("path", l.path);
        o.put("aspect", l.aspect);
        o.put("rotation", l.rotation);
        JSONArray c = new JSONArray();
        for (float v : l.corners) c.put(v);
        o.put("corners", c);
        list.put(o);
      }
      root.put("layers", list);
      context
          .getSharedPreferences("mapping", Context.MODE_PRIVATE)
          .edit()
          .putString("scene", root.toString())
          .apply();
    } catch (JSONException e) {
      CastLog.add("cannot save mapping layout: " + e);
    }
  }

  private MapScene() {}
}
