package io.github.gapsar.cast;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.ImageDecoder;
import android.graphics.SurfaceTexture;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.MediaPlayer;
import android.media.projection.MediaProjection;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLExt;
import android.opengl.EGLSurface;
import android.opengl.GLES11Ext;
import android.opengl.GLES20;
import android.opengl.GLUtils;
import android.view.Surface;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

// draws the mapping scene straight into the encoder, so the projector gets a clean second screen
final class MapRenderer implements ScreenEncoder.Source {
  private static final long FRAME_NS = 33_333_333L;
  private static final int MAX_TEXTURE = 2048;

  private static final String VERTEX =
      "uniform mat3 u_h;\n"
          + "uniform mat4 u_st;\n"
          + "attribute vec2 a_uv;\n"
          + "varying vec2 v_tex;\n"
          + "void main() {\n"
          + "  vec3 p = u_h * vec3(a_uv, 1.0);\n"
          // w carries the perspective, so the GPU interpolates the picture correctly
          + "  gl_Position = vec4(p.xy, 0.0, p.z);\n"
          + "  v_tex = (u_st * vec4(a_uv, 0.0, 1.0)).xy;\n"
          + "}\n";
  private static final String IMAGE =
      "precision mediump float;\n"
          + "uniform sampler2D u_tex;\n"
          + "varying vec2 v_tex;\n"
          + "void main() { gl_FragColor = texture2D(u_tex, v_tex); }\n";
  private static final String VIDEO =
      "#extension GL_OES_EGL_image_external : require\n"
          + "precision mediump float;\n"
          + "uniform samplerExternalOES u_tex;\n"
          + "varying vec2 v_tex;\n"
          + "void main() { gl_FragColor = texture2D(u_tex, v_tex); }\n";
  private static final String COLOR =
      "precision mediump float;\n"
          + "uniform vec4 u_color;\n"
          + "void main() { gl_FragColor = u_color; }\n";

  private static final float[] IDENTITY = {1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1, 0, 0, 0, 0, 1};
  // SurfaceTexture expects GL's bottom-up texture coordinates
  private static final float[] FLIP_V = {1, 0, 0, 0, 0, -1, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};

  private final Context appContext;
  private final MediaProjection projection;
  private Thread thread;
  private volatile boolean running;

  // live sources, shared by every surface of that kind; render thread only
  private Live screen;
  private VirtualDisplay screenDisplay;
  private int screenW;
  private int screenH;
  private int frameCount;
  private Live camera;
  private CameraFeed cameraFeed;

  // projection is null when no live screen was allowed for this session
  MapRenderer(Context context, MediaProjection projection) {
    appContext = context.getApplicationContext();
    this.projection = projection;
  }

  // render thread only
  private EGLDisplay display = EGL14.EGL_NO_DISPLAY;
  private EGLContext context = EGL14.EGL_NO_CONTEXT;
  private EGLSurface surface = EGL14.EGL_NO_SURFACE;
  private int width;
  private int height;
  private final Program[] programs = new Program[3];
  private FloatBuffer square;
  private FloatBuffer grid;
  private int gridLines;
  private final Map<Long, Media> media = new HashMap<>();
  private boolean sound;

  @Override
  public void attach(Surface target, int w, int h) {
    width = w;
    height = h;
    running = true;
    thread = new Thread(() -> run(target), "mapping");
    thread.start();
  }

  @Override
  public void kick() {}

  @Override
  public void release() {
    running = false;
    Thread t = thread;
    if (t == null) return;
    try {
      t.join(1500);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private void run(Surface target) {
    try {
      setUp(target);
      long next = System.nanoTime();
      int seen = -1;
      List<MapScene.Layer> layers = null;
      while (running) {
        MapScene scene = MapScene.INSTANCE;
        if (scene.version() != seen) {
          seen = scene.version();
          layers = scene.snapshot();
          sync(layers, scene.sound());
        }
        if (++frameCount % 15 == 0) followRotation();
        draw(layers, scene.outlines(), scene.selected());
        EGLExt.eglPresentationTimeANDROID(display, surface, System.nanoTime());
        EGL14.eglSwapBuffers(display, surface);
        next += FRAME_NS;
        long wait = next - System.nanoTime();
        if (wait > 0) Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
        else if (wait < -10 * FRAME_NS) next = System.nanoTime();
      }
    } catch (InterruptedException | RuntimeException e) {
      CastLog.add("mapping stopped: " + e);
    } finally {
      tearDown();
    }
  }

  private void setUp(Surface target) {
    display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
    int[] version = new int[2];
    if (!EGL14.eglInitialize(display, version, 0, version, 1)) fail("eglInitialize");
    int[] attributes = {
      EGL14.EGL_RED_SIZE, 8,
      EGL14.EGL_GREEN_SIZE, 8,
      EGL14.EGL_BLUE_SIZE, 8,
      EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT,
      EGLExt.EGL_RECORDABLE_ANDROID, 1,
      EGL14.EGL_NONE
    };
    EGLConfig[] configs = new EGLConfig[1];
    int[] count = new int[1];
    if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] < 1) {
      fail("eglChooseConfig");
    }
    context =
        EGL14.eglCreateContext(
            display,
            configs[0],
            EGL14.EGL_NO_CONTEXT,
            new int[] {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE},
            0);
    if (context == EGL14.EGL_NO_CONTEXT) fail("eglCreateContext");
    surface =
        EGL14.eglCreateWindowSurface(display, configs[0], target, new int[] {EGL14.EGL_NONE}, 0);
    if (surface == EGL14.EGL_NO_SURFACE) fail("eglCreateWindowSurface");
    if (!EGL14.eglMakeCurrent(display, surface, surface, context)) fail("eglMakeCurrent");

    programs[MapScene.IMAGE] = new Program(IMAGE);
    programs[MapScene.VIDEO] = new Program(VIDEO);
    programs[MapScene.MASK] = new Program(COLOR);
    square = floats(0, 0, 1, 0, 1, 1, 0, 1);
    float[] g = new float[6 * 4];
    int k = 0;
    for (int i = 1; i <= 3; i++) {
      float t = i / 4f;
      g[k++] = t;
      g[k++] = 0;
      g[k++] = t;
      g[k++] = 1;
      g[k++] = 0;
      g[k++] = t;
      g[k++] = 1;
      g[k++] = t;
    }
    grid = floats(g);
    gridLines = g.length / 2;
    GLES20.glViewport(0, 0, width, height);
    CastLog.add("mapping output " + width + "x" + height);
  }

  // keeps one texture or player per surface, matching the scene
  private void sync(List<MapScene.Layer> layers, boolean withSound) {
    Set<Long> keep = new HashSet<>();
    boolean wantScreen = false;
    boolean wantCamera = false;
    for (MapScene.Layer l : layers) {
      keep.add(l.id);
      wantScreen |= l.type == MapScene.SCREEN;
      wantCamera |= l.type == MapScene.CAMERA;
      if (l.live()) continue;
      Media m = media.get(l.id);
      if (m != null && java.util.Objects.equals(m.path, l.path)) continue;
      if (m != null) m.release();
      media.put(l.id, load(l));
    }
    for (Long id : new HashSet<>(media.keySet())) {
      if (!keep.contains(id)) media.remove(id).release();
    }
    if (withSound != sound) {
      sound = withSound;
      for (Media m : media.values()) m.setSound(sound);
    }
    // the projection allows a single display, so once made it stays until the session ends
    if (wantScreen && screen == null && projection != null) startScreen();
    if (wantCamera && camera == null) startCamera();
    else if (!wantCamera && camera != null) stopCamera();
  }

  private void startScreen() {
    int[] size = screenSize();
    screenW = size[0];
    screenH = size[1];
    screen = new Live(screenW, screenH);
    try {
      screenDisplay =
          projection.createVirtualDisplay(
              "Projector Cast live",
              screenW,
              screenH,
              appContext.getResources().getDisplayMetrics().densityDpi,
              DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
              screen.surface,
              null,
              null);
      CastLog.add("live screen " + screenW + "x" + screenH);
    } catch (RuntimeException e) {
      CastLog.add("live screen refused: " + e);
    }
  }

  // the phone's current shape, at most 1280 on the long side
  private int[] screenSize() {
    DisplayManager dm = appContext.getSystemService(DisplayManager.class);
    android.graphics.Point p = new android.graphics.Point();
    dm.getDisplay(android.view.Display.DEFAULT_DISPLAY).getRealSize(p);
    float scale = Math.min(1f, 1280f / Math.max(p.x, p.y));
    return new int[] {Math.round(p.x * scale) & ~1, Math.round(p.y * scale) & ~1};
  }

  // a landscape app on a portrait capture would be a thin strip, so the capture turns with the phone
  private void followRotation() {
    if (screenDisplay == null) return;
    int[] size = screenSize();
    if ((size[0] > size[1]) == (screenW > screenH)) return;
    screenW = size[0];
    screenH = size[1];
    screen.frames.setDefaultBufferSize(screenW, screenH);
    try {
      screenDisplay.resize(
          screenW, screenH, appContext.getResources().getDisplayMetrics().densityDpi);
    } catch (RuntimeException e) {
      CastLog.add("live screen resize: " + e);
    }
  }

  private void startCamera() {
    camera = new Live(1280, 720);
    cameraFeed = new CameraFeed(appContext, camera.frames, camera.surface);
  }

  private void stopCamera() {
    if (cameraFeed != null) cameraFeed.close();
    cameraFeed = null;
    if (camera != null) camera.release();
    camera = null;
  }

  private Media load(MapScene.Layer l) {
    Media m = new Media();
    m.path = l.path;
    if (l.type == MapScene.MASK) return m;
    try {
      if (l.type == MapScene.IMAGE) loadImage(m, l.path);
      else loadVideo(m, l.path);
    } catch (IOException | RuntimeException e) {
      CastLog.add("cannot show " + l.path + ": " + e);
    }
    return m;
  }

  private void loadImage(Media m, String path) throws IOException {
    Bitmap b =
        ImageDecoder.decodeBitmap(
            ImageDecoder.createSource(new File(path)),
            (decoder, info, source) -> {
              decoder.setAllocator(ImageDecoder.ALLOCATOR_SOFTWARE);
              int w = info.getSize().getWidth();
              int h = info.getSize().getHeight();
              float scale = Math.min(1f, (float) MAX_TEXTURE / Math.max(w, h));
              decoder.setTargetSize(Math.max(1, (int) (w * scale)), Math.max(1, (int) (h * scale)));
            });
    m.texture = texture(GLES20.GL_TEXTURE_2D);
    GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, b, 0);
    b.recycle();
  }

  private void loadVideo(Media m, String path) throws IOException {
    m.texture = texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES);
    m.frames = new SurfaceTexture(m.texture);
    m.surface = new Surface(m.frames);
    MediaPlayer player = new MediaPlayer();
    m.player = player;
    player.setDataSource(path);
    player.setSurface(m.surface);
    player.setLooping(true);
    m.setSound(sound);
    player.setOnPreparedListener(MediaPlayer::start);
    player.setOnErrorListener(
        (p, what, extra) -> {
          CastLog.add("video error " + what + "/" + extra + " in " + path);
          return true;
        });
    player.prepareAsync();
  }

  private static int texture(int target) {
    int[] id = new int[1];
    GLES20.glGenTextures(1, id, 0);
    GLES20.glBindTexture(target, id[0]);
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR);
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR);
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE);
    GLES20.glTexParameteri(target, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE);
    return id[0];
  }

  private final float[] st = new float[16];

  private void draw(List<MapScene.Layer> layers, boolean outlines, long selected) {
    GLES20.glClearColor(0, 0, 0, 1);
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT);
    if (layers == null) return;
    if (screen != null) screen.update();
    if (camera != null) camera.update();
    for (MapScene.Layer l : layers) {
      float[] h = MapMath.squareToQuad(MapMath.toClip(l.corners));
      Program color = programs[MapScene.MASK];
      if (l.type == MapScene.MASK) {
        quad(color, h, IDENTITY, GLES20.GL_TRIANGLE_FAN, square, 4, 0, 0, 0, 1);
        continue;
      }
      int texture = 0;
      float[] base = null;
      if (l.type == MapScene.SCREEN && screen != null) {
        texture = screen.texture;
        base = screen.transform;
      } else if (l.type == MapScene.CAMERA && camera != null && camera.started) {
        texture = camera.texture;
        base = camera.transform;
      } else if (!l.live()) {
        Media m = media.get(l.id);
        if (m != null && m.texture != 0) {
          texture = m.texture;
          if (m.frames != null) {
            m.frames.updateTexImage();
            m.frames.getTransformMatrix(st);
            android.opengl.Matrix.multiplyMM(m.transform, 0, st, 0, FLIP_V, 0);
            base = m.transform;
          }
        }
      }
      if (texture == 0) {
        // a live source that is not running yet
        if (l.live()) quad(color, h, IDENTITY, GLES20.GL_TRIANGLE_FAN, square, 4, .1f, .1f, .15f, 1);
        continue;
      }
      float[] transform = withRotation(base, l.rotation);
      boolean external = base != null;
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0);
      GLES20.glBindTexture(
          external ? GLES11Ext.GL_TEXTURE_EXTERNAL_OES : GLES20.GL_TEXTURE_2D, texture);
      Program p = programs[external ? MapScene.VIDEO : MapScene.IMAGE];
      quad(p, h, transform, GLES20.GL_TRIANGLE_FAN, square, 4, 1, 1, 1, 1);
    }
    if (!outlines) return;
    // alignment aids, drawn over everything
    for (MapScene.Layer l : layers) {
      float[] h = MapMath.squareToQuad(MapMath.toClip(l.corners));
      boolean sel = l.id == selected;
      Program p = programs[MapScene.MASK];
      GLES20.glLineWidth(sel ? 4 : 2);
      if (sel) quad(p, h, IDENTITY, GLES20.GL_LINES, grid, gridLines, 1f, 0.8f, 0f, 1);
      quad(p, h, IDENTITY, GLES20.GL_LINE_LOOP, square, 4, sel ? 1f : 0.2f, sel ? 0.8f : 0.6f, sel ? 0f : 1f, 1);
    }
  }

  private final float[] rotated = new float[16];
  private final float[] step = new float[16];

  // (u, v) -> (v, 1 - u) per quarter turn, applied before the source's own transform
  private float[] withRotation(float[] base, int turns) {
    float[] out = base == null ? IDENTITY : base;
    if (turns % 4 == 0) return out;
    System.arraycopy(out, 0, rotated, 0, 16);
    for (int i = 0; i < turns % 4; i++) {
      android.opengl.Matrix.multiplyMM(step, 0, rotated, 0, QUARTER, 0);
      System.arraycopy(step, 0, rotated, 0, 16);
    }
    return rotated;
  }

  private static final float[] QUARTER = {0, -1, 0, 0, 1, 0, 0, 0, 0, 0, 1, 0, 0, 1, 0, 1};

  private void quad(
      Program p,
      float[] h,
      float[] transform,
      int mode,
      FloatBuffer vertices,
      int count,
      float r,
      float g,
      float b,
      float a) {
    GLES20.glUseProgram(p.id);
    GLES20.glUniformMatrix3fv(p.h, 1, false, h, 0);
    GLES20.glUniformMatrix4fv(p.st, 1, false, transform, 0);
    if (p.color >= 0) GLES20.glUniform4f(p.color, r, g, b, a);
    if (p.texture >= 0) GLES20.glUniform1i(p.texture, 0);
    vertices.position(0);
    GLES20.glEnableVertexAttribArray(p.uv);
    GLES20.glVertexAttribPointer(p.uv, 2, GLES20.GL_FLOAT, false, 0, vertices);
    GLES20.glDrawArrays(mode, 0, count);
    GLES20.glDisableVertexAttribArray(p.uv);
  }

  private void tearDown() {
    for (Media m : media.values()) m.release();
    media.clear();
    stopCamera();
    if (screenDisplay != null) screenDisplay.release();
    screenDisplay = null;
    if (screen != null) screen.release();
    screen = null;
    if (display != EGL14.EGL_NO_DISPLAY) {
      EGL14.eglMakeCurrent(
          display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
      if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
      if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
      EGL14.eglReleaseThread();
      EGL14.eglTerminate(display);
    }
    display = EGL14.EGL_NO_DISPLAY;
    context = EGL14.EGL_NO_CONTEXT;
    surface = EGL14.EGL_NO_SURFACE;
  }

  private static void fail(String what) {
    throw new IllegalStateException(what + " failed: 0x" + Integer.toHexString(EGL14.eglGetError()));
  }

  private static FloatBuffer floats(float... v) {
    FloatBuffer b =
        ByteBuffer.allocateDirect(v.length * 4).order(ByteOrder.nativeOrder()).asFloatBuffer();
    b.put(v).position(0);
    return b;
  }

  private static final class Program {
    final int id;
    final int h;
    final int st;
    final int uv;
    final int color;
    final int texture;

    Program(String fragment) {
      id = GLES20.glCreateProgram();
      GLES20.glAttachShader(id, shader(GLES20.GL_VERTEX_SHADER, VERTEX));
      GLES20.glAttachShader(id, shader(GLES20.GL_FRAGMENT_SHADER, fragment));
      GLES20.glLinkProgram(id);
      int[] ok = new int[1];
      GLES20.glGetProgramiv(id, GLES20.GL_LINK_STATUS, ok, 0);
      if (ok[0] == 0) throw new IllegalStateException("link: " + GLES20.glGetProgramInfoLog(id));
      h = GLES20.glGetUniformLocation(id, "u_h");
      st = GLES20.glGetUniformLocation(id, "u_st");
      uv = GLES20.glGetAttribLocation(id, "a_uv");
      color = GLES20.glGetUniformLocation(id, "u_color");
      texture = GLES20.glGetUniformLocation(id, "u_tex");
    }

    private static int shader(int type, String source) {
      int s = GLES20.glCreateShader(type);
      GLES20.glShaderSource(s, source);
      GLES20.glCompileShader(s);
      int[] ok = new int[1];
      GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0);
      if (ok[0] == 0) throw new IllegalStateException("shader: " + GLES20.glGetShaderInfoLog(s));
      return s;
    }
  }

  // a texture fed by a live producer
  private static final class Live {
    final int texture = texture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES);
    final SurfaceTexture frames = new SurfaceTexture(texture);
    final Surface surface;
    final float[] transform = new float[16];
    private final float[] raw = new float[16];
    volatile boolean started;

    Live(int w, int h) {
      frames.setDefaultBufferSize(w, h);
      frames.setOnFrameAvailableListener(f -> started = true);
      surface = new Surface(frames);
      System.arraycopy(FLIP_V, 0, transform, 0, 16);
    }

    void update() {
      if (!started) return;
      frames.updateTexImage();
      frames.getTransformMatrix(raw);
      android.opengl.Matrix.multiplyMM(transform, 0, raw, 0, FLIP_V, 0);
    }

    void release() {
      surface.release();
      frames.release();
      GLES20.glDeleteTextures(1, new int[] {texture}, 0);
    }
  }

  private static final class Media {
    String path;
    int texture;
    SurfaceTexture frames;
    Surface surface;
    MediaPlayer player;
    final float[] transform = new float[16];

    void setSound(boolean on) {
      if (player != null) player.setVolume(on ? 1f : 0f, on ? 1f : 0f);
    }

    void release() {
      if (player != null) player.release();
      if (surface != null) surface.release();
      if (frames != null) frames.release();
      if (texture != 0) GLES20.glDeleteTextures(1, new int[] {texture}, 0);
    }
  }
}
