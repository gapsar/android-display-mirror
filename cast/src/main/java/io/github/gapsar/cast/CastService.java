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
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import airplaylib.Airplaylib;
import airplaylib.EventHandler;
import airplaylib.Session;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// owns the projection, the encoder and the AirPlay session; all state changes happen on the main thread
public class CastService extends Service {
  enum State {
    IDLE,
    CONNECTING,
    CASTING,
    RECONNECTING
  }

  interface Listener {
    void onState(State state, int errorRes);
  }

  private static final String ACTION_STOP = "stop";
  private static final String ACTION_REFRESH = "refresh";
  private static final String CHANNEL = "cast";
  private static final int NOTIFICATION = 1;
  private static final int MAX_RETRIES = 15;
  private static final int RETRY_MS = 2000;

  private static State state = State.IDLE;
  private static int lastError;
  private static Listener listener;
  private static boolean mappingMode;
  private static boolean liveScreen;

  private final Handler main = new Handler(Looper.getMainLooper());
  // disconnect() talks to the receiver and can block
  private final ExecutorService background = Executors.newCachedThreadPool();

  private String host;
  private int port;
  private int raopPort;
  private boolean light;
  private boolean smooth;
  private boolean mapping;
  private boolean capture;
  private MediaProjection projection;
  private ScreenEncoder encoder;
  private WifiManager.WifiLock wifiLock;
  private int retries;
  // the session being set up or in use; callbacks from any other one are stale
  private Session current;
  private volatile Session live;

  static void setListener(Listener l) {
    listener = l;
    if (l != null) l.onState(state, lastError);
  }

  static State state() {
    return state;
  }

  static void start(
      Context context,
      int code,
      Intent data,
      String host,
      int port,
      boolean light,
      boolean smooth) {
    context.startForegroundService(
        new Intent(context, CastService.class)
            .putExtra("code", code)
            .putExtra("data", data)
            .putExtra("host", host)
            .putExtra("port", port)
            .putExtra("raop", Finder.raopPort(host))
            .putExtra("light", light)
            .putExtra("smooth", smooth));
  }

  // mapping draws its own picture; screen capture is only needed for a live screen surface (data may be null)
  static void startMapping(
      Context context,
      int code,
      Intent data,
      String host,
      int port,
      boolean light,
      boolean smooth) {
    context.startForegroundService(
        new Intent(context, CastService.class)
            .putExtra("mapping", true)
            .putExtra("code", code)
            .putExtra("data", data)
            .putExtra("host", host)
            .putExtra("port", port)
            .putExtra("raop", Finder.raopPort(host))
            .putExtra("light", light)
            .putExtra("smooth", smooth));
  }

  static boolean isMapping() {
    return state != State.IDLE && mappingMode;
  }

  static boolean hasLiveScreen() {
    return isMapping() && liveScreen;
  }

  // lets the running service add the camera to what it is allowed to use in the background
  static void refresh(Context context) {
    if (state != State.IDLE) {
      context.startService(new Intent(context, CastService.class).setAction(ACTION_REFRESH));
    }
  }

  static void stop(Context context) {
    context.startService(new Intent(context, CastService.class).setAction(ACTION_STOP));
  }

  @Override
  public IBinder onBind(Intent intent) {
    return null;
  }

  @Override
  public int onStartCommand(Intent intent, int flags, int startId) {
    if (intent == null || ACTION_STOP.equals(intent.getAction())) {
      finish(0);
      return START_NOT_STICKY;
    }
    boolean wantsMapping = intent.getBooleanExtra("mapping", false);
    if (ACTION_REFRESH.equals(intent.getAction()) && state == State.IDLE) {
      stopSelf();
      return START_NOT_STICKY;
    }
    // one cast at a time; the other mode has to be stopped first
    if (state != State.IDLE) {
      startForeground(NOTIFICATION, notification(R.string.state_casting), foregroundType());
      return START_NOT_STICKY;
    }
    mapping = wantsMapping;
    mappingMode = mapping;
    capture = intent.getParcelableExtra("data") != null;
    liveScreen = false;
    startForeground(NOTIFICATION, notification(R.string.state_connecting), foregroundType());

    host = intent.getStringExtra("host");
    port = intent.getIntExtra("port", 7000);
    raopPort = intent.getIntExtra("raop", 0);
    light = intent.getBooleanExtra("light", false);
    smooth = intent.getBooleanExtra("smooth", true);
    retries = 0;
    if (mapping && !capture) {
      startCasting();
      return START_NOT_STICKY;
    }
    Intent data = intent.getParcelableExtra("data");
    MediaProjectionManager manager =
        (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
    if (data != null) {
      try {
        projection = manager.getMediaProjection(intent.getIntExtra("code", 0), data);
      } catch (RuntimeException e) {
        CastLog.add("projection refused: " + e);
      }
    }
    if (projection == null && mapping) {
      // carry on without the live screen
      startCasting();
      return START_NOT_STICKY;
    }
    if (projection == null) {
      finish(R.string.err_capture);
      return START_NOT_STICKY;
    }
    liveScreen = mapping;
    MediaProjection mine = projection;
    projection.registerCallback(
        new MediaProjection.Callback() {
          @Override
          public void onStop() {
            // also fires after our own stop(), when there is nothing left to do
            if (projection != mine) return;
            CastLog.add("capture stopped by Android or the user");
            // mapping goes on with its other surfaces; the live one keeps its last picture
            if (mapping) {
              liveScreen = false;
              if (listener != null) listener.onState(state, 0);
            } else {
              finish(0);
            }
          }
        },
        main);
    startCasting();
    return START_NOT_STICKY;
  }

  private int foregroundType() {
    if (!mapping) return ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
    int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
    if (capture) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION;
    // keeps the camera running while another app is on screen
    if (MapScene.INSTANCE.has(MapScene.CAMERA)
        && checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
      type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA;
    }
    return type;
  }

  private void startCasting() {
    // keeps the radio out of power save, which otherwise adds bursts of delay
    WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
    wifiLock = wifi.createWifiLock(WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "cast");
    wifiLock.setReferenceCounted(false);
    wifiLock.acquire();

    setState(State.CONNECTING, 0);
    connect();
  }

  private void connect() {
    CastLog.add("connecting to " + host + ":" + port);
    Events events = new Events();
    Session session = Airplaylib.newSession(events);
    events.session = session;
    current = session;
    session.setAudioEnabled(false);
    session.setVideoLeadMs(smooth ? 60 : 10);
    if (raopPort > 0) session.setRaopPort(raopPort);
    // the receiver's own size wins unless this one is smaller
    session.connect(host, port, light ? 848 : 1920, light ? 480 : 1080, 30);
  }

  private void onConnected(Session session) {
    if (session != current) return;
    retries = 0;
    live = session;
    if (mapping && session.streamHeight() > 0) {
      MapScene.INSTANCE.setFrameAspect(session.streamWidth() / (float) session.streamHeight());
    }
    if (encoder == null) {
      try {
        encoder =
            new ScreenEncoder(
                mapping ? new MapRenderer(this, projection) : new ScreenEncoder.Mirror(projection),
                (int) session.streamWidth(),
                (int) session.streamHeight(),
                this::sendFrame);
      } catch (Exception e) {
        CastLog.add("encoder failed: " + e);
        finish(R.string.err_capture);
        return;
      }
    } else {
      encoder.restartStream();
    }
    setState(State.CASTING, 0);
  }

  // encoder thread
  private void sendFrame(byte[] annexB, boolean keyframe, long ageMs) {
    Session session = live;
    if (session != null) session.sendFrameAged(annexB, keyframe, ageMs);
  }

  private void onLost(Session session, String reason) {
    if (session != current) return;
    CastLog.add("lost: " + reason);
    dropSession();
    if (encoder == null) {
      finish(R.string.err_connect);
    } else if (retries >= MAX_RETRIES) {
      finish(R.string.err_lost);
    } else {
      retries++;
      setState(State.RECONNECTING, 0);
      main.postDelayed(this::connect, RETRY_MS);
    }
  }

  // also unblocks the encoder thread if it is waiting to hand over a frame
  private void dropSession() {
    Session old = current;
    current = null;
    live = null;
    if (old != null) background.execute(old::disconnect);
  }

  private void finish(int errorRes) {
    main.removeCallbacksAndMessages(null);
    dropSession();
    if (encoder != null) {
      encoder.stop();
      encoder = null;
    }
    if (projection != null) {
      MediaProjection p = projection;
      projection = null;
      p.stop();
    }
    if (wifiLock != null) {
      wifiLock.release();
      wifiLock = null;
    }
    setState(State.IDLE, errorRes);
    stopForeground(STOP_FOREGROUND_REMOVE);
    stopSelf();
  }

  @Override
  public void onDestroy() {
    if (state != State.IDLE) finish(0);
    background.shutdown();
    super.onDestroy();
  }

  private void setState(State next, int errorRes) {
    state = next;
    lastError = errorRes;
    if (next == State.CASTING || next == State.RECONNECTING) {
      getSystemService(NotificationManager.class)
          .notify(
              NOTIFICATION,
              notification(
                  next == State.CASTING ? R.string.state_casting : R.string.state_reconnecting));
    }
    if (listener != null) listener.onState(next, errorRes);
  }

  private Notification notification(int textRes) {
    getSystemService(NotificationManager.class)
        .createNotificationChannel(
            new NotificationChannel(
                CHANNEL, getString(R.string.channel), NotificationManager.IMPORTANCE_LOW));
    PendingIntent open =
        PendingIntent.getActivity(
            this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_IMMUTABLE);
    PendingIntent stop =
        PendingIntent.getService(
            this,
            1,
            new Intent(this, CastService.class).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE);
    return new Notification.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_cast)
        .setContentTitle(getString(textRes))
        .setContentIntent(open)
        .setOngoing(true)
        .addAction(new Notification.Action.Builder(null, getString(R.string.stop), stop).build())
        .build();
  }

  // called from Go threads
  private class Events implements EventHandler {
    volatile Session session;

    @Override
    public void onDeviceFound(String json) {}

    @Override
    public void onConnected() {
      main.post(() -> CastService.this.onConnected(session));
    }

    @Override
    public void onDisconnected(String reason) {
      main.post(() -> onLost(session, reason));
    }

    @Override
    public void onError(String error) {
      main.post(() -> onLost(session, error));
    }

    @Override
    public void onPinRequired() {
      main.post(
          () -> {
            if (session == current) finish(R.string.err_pin);
          });
    }

    @Override
    public void onLog(String line) {
      CastLog.add(line);
    }
  }
}
