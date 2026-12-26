package io.github.gapsar.cast;

import android.Manifest;
import android.app.Activity;
import android.content.ClipData;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.view.DragAndDropPermissions;
import android.view.DragEvent;
import android.widget.Button;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.io.File;
import java.util.ArrayList;
import java.util.List;

// projection mapping: the projector becomes a second screen showing only the mapped surfaces
public class MappingActivity extends Activity implements MapScene.Listener {
  private static final int REQUEST_MEDIA = 10;
  private static final int REQUEST_REPLACE = 11;
  private static final int REQUEST_CAPTURE = 12;
  private static final int REQUEST_CAMERA = 13;

  private final MapScene scene = MapScene.INSTANCE;
  private SharedPreferences prefs;
  private MapEditorView editor;
  private TextView status;
  private Button castButton;
  private Button replace;
  private Button front;
  private Button delete;
  private Button reset;
  private Button rotate;
  private long replacing;

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    setContentView(R.layout.mapping);
    prefs = getSharedPreferences("cast", MODE_PRIVATE);
    scene.load(this);
    editor = findViewById(R.id.editor);
    status = findViewById(R.id.map_status);
    castButton = findViewById(R.id.map_cast);
    replace = findViewById(R.id.map_replace);
    front = findViewById(R.id.map_front);
    delete = findViewById(R.id.map_delete);
    reset = findViewById(R.id.map_reset);
    rotate = findViewById(R.id.map_rotate);

    editor.setSaver(() -> scene.save(this));
    editor.setOnDragListener((v, e) -> onDrag(e));
    findViewById(R.id.map_add).setOnClickListener(v -> pick(REQUEST_MEDIA));
    findViewById(R.id.map_mask).setOnClickListener(v -> added(scene.add(MapScene.MASK, null, 1f)));
    replace.setOnClickListener(
        v -> {
          replacing = scene.selected();
          pick(REQUEST_REPLACE);
        });
    findViewById(R.id.map_screen).setOnClickListener(v -> addScreen());
    findViewById(R.id.map_camera).setOnClickListener(v -> addCamera());
    rotate.setOnClickListener(v -> edit(() -> scene.rotate(scene.selected())));
    front.setOnClickListener(v -> edit(() -> scene.toFront(scene.selected())));
    reset.setOnClickListener(v -> edit(() -> scene.reset(scene.selected())));
    delete.setOnClickListener(v -> edit(() -> forget(scene.remove(scene.selected()))));
    castButton.setOnClickListener(v -> onCastButton());

    Switch outlines = findViewById(R.id.map_outlines);
    outlines.setChecked(scene.outlines());
    outlines.setOnCheckedChangeListener((b, on) -> edit(() -> scene.setOutlines(on)));
    Switch sound = findViewById(R.id.map_sound);
    sound.setChecked(scene.sound());
    sound.setOnCheckedChangeListener((b, on) -> edit(() -> scene.setSound(on)));
    Switch fine = findViewById(R.id.map_fine);
    fine.setOnCheckedChangeListener((b, on) -> editor.setFine(on));

    receive(getIntent());
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    receive(intent);
  }

  @Override
  protected void onStart() {
    super.onStart();
    scene.addListener(this);
    CastService.setListener((state, error) -> refresh(error));
  }

  @Override
  protected void onStop() {
    scene.removeListener(this);
    CastService.setListener(null);
    scene.save(this);
    super.onStop();
  }

  @Override
  public void onSceneChanged() {
    runOnUiThread(() -> refresh(0));
  }

  private void edit(Runnable change) {
    change.run();
    scene.save(this);
  }

  private void added(long id) {
    scene.save(this);
  }

  private void forget(String path) {
    if (path != null && !new File(path).delete()) CastLog.add("could not delete " + path);
  }

  private void refresh(int error) {
    MapScene.Layer sel = scene.find(scene.selected());
    boolean has = sel != null;
    replace.setEnabled(has && sel.type != MapScene.MASK && !sel.live());
    rotate.setEnabled(has && sel.type != MapScene.MASK);
    front.setEnabled(has);
    delete.setEnabled(has);
    reset.setEnabled(has);
    CastService.State state = CastService.state();
    boolean mine = CastService.isMapping();
    if (state == CastService.State.IDLE) {
      castButton.setText(R.string.map_start);
      castButton.setEnabled(true);
      if (error != 0) status.setText(error);
      else status.setText(scene.isEmpty() ? R.string.map_empty : R.string.map_ready);
    } else if (!mine) {
      castButton.setText(R.string.map_start);
      castButton.setEnabled(false);
      status.setText(R.string.map_busy);
    } else {
      castButton.setText(R.string.stop);
      castButton.setEnabled(true);
      if (state == CastService.State.CASTING
          && scene.has(MapScene.SCREEN)
          && !CastService.hasLiveScreen()) {
        status.setText(R.string.map_restart_screen);
      } else {
        status.setText(
            state == CastService.State.CASTING
                ? R.string.map_live
                : state == CastService.State.RECONNECTING
                    ? R.string.state_reconnecting
                    : R.string.state_connecting);
      }
    }
  }

  private void onCastButton() {
    if (CastService.isMapping()) {
      CastService.stop(this);
      return;
    }
    if (prefs.getString("host", null) == null) {
      Toast.makeText(this, R.string.map_no_projector, Toast.LENGTH_LONG).show();
      return;
    }
    if (scene.has(MapScene.SCREEN)) {
      // no fixed display here, so Android offers to share a single app or the whole screen
      MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
      startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CAPTURE);
    } else {
      startMapping(0, null);
    }
  }

  private void startMapping(int code, Intent data) {
    CastService.startMapping(
        this,
        code,
        data,
        prefs.getString("host", null),
        prefs.getInt("port", 7000),
        prefs.getBoolean("light", false),
        prefs.getBoolean("smooth", true));
  }

  private void addScreen() {
    // a landscape surface suits most apps worth projecting; the capture turns with the phone
    android.graphics.Point p = new android.graphics.Point();
    getDisplay().getRealSize(p);
    float aspect = Math.max(p.x, p.y) / (float) Math.min(p.x, p.y);
    scene.add(MapScene.SCREEN, null, aspect);
    scene.save(this);
    if (CastService.isMapping() && !CastService.hasLiveScreen()) {
      Toast.makeText(this, R.string.map_restart_screen, Toast.LENGTH_LONG).show();
    }
  }

  private void addCamera() {
    if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[] {Manifest.permission.CAMERA}, REQUEST_CAMERA);
      return;
    }
    int turns = CameraFeed.backRotation(this);
    scene.add(MapScene.CAMERA, null, 16f / 9f, turns);
    scene.save(this);
    CastService.refresh(this);
  }

  @Override
  public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(request, permissions, results);
    if (request != REQUEST_CAMERA) return;
    if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) addCamera();
    else Toast.makeText(this, R.string.map_camera_denied, Toast.LENGTH_LONG).show();
  }

  private void pick(int request) {
    boolean many = request == REQUEST_MEDIA;
    Intent intent;
    if (Build.VERSION.SDK_INT >= 33) {
      intent = new Intent(MediaStore.ACTION_PICK_IMAGES);
      if (many) intent.putExtra(MediaStore.EXTRA_PICK_IMAGES_MAX, 10);
    } else {
      intent =
          new Intent(Intent.ACTION_OPEN_DOCUMENT)
              .addCategory(Intent.CATEGORY_OPENABLE)
              .setType("*/*")
              .putExtra(Intent.EXTRA_MIME_TYPES, new String[] {"image/*", "video/*"})
              .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, many);
    }
    startActivityForResult(intent, request);
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request == REQUEST_CAPTURE) {
      // refused: the other surfaces still go up, the live one stays dark
      if (result == RESULT_OK && data != null) startMapping(result, data);
      else startMapping(0, null);
      return;
    }
    if (result != RESULT_OK || data == null) return;
    List<Uri> uris = uris(data.getClipData(), data.getData());
    if (request == REQUEST_REPLACE && !uris.isEmpty()) {
      long old = replacing;
      MapScene.Layer before = scene.find(old);
      importMedia(
          uris.subList(0, 1),
          null,
          () -> {
            // the new surface takes the old one's place on the wall
            long fresh = scene.selected();
            if (before != null && fresh != old) {
              scene.setCorners(fresh, before.corners);
              forget(scene.remove(old));
              scene.select(fresh);
              scene.save(this);
            }
          });
    } else if (request == REQUEST_MEDIA) {
      importMedia(uris, null, null);
    }
  }

  // shared from the gallery, files or any other app
  private void receive(Intent intent) {
    if (intent == null) return;
    String action = intent.getAction();
    if (!Intent.ACTION_SEND.equals(action) && !Intent.ACTION_SEND_MULTIPLE.equals(action)) return;
    importMedia(uris(intent.getClipData(), intent.getParcelableExtra(Intent.EXTRA_STREAM)), null, null);
    setIntent(new Intent());
  }

  // dragged in from another app in split screen
  private boolean onDrag(DragEvent e) {
    switch (e.getAction()) {
      case DragEvent.ACTION_DRAG_STARTED:
        return e.getClipDescription() != null
            && (e.getClipDescription().hasMimeType("image/*")
                || e.getClipDescription().hasMimeType("video/*"));
      case DragEvent.ACTION_DROP:
        DragAndDropPermissions permissions = requestDragAndDropPermissions(e);
        float[] at = editor.toScene(e.getX(), e.getY());
        importMedia(
            uris(e.getClipData(), null),
            permissions == null ? null : permissions::release,
            () -> moveTo(scene.selected(), at[0], at[1]));
        return true;
      default:
        return true;
    }
  }

  private void moveTo(long id, float x, float y) {
    MapScene.Layer l = scene.find(id);
    if (l == null) return;
    float cx = 0;
    float cy = 0;
    for (int i = 0; i < 4; i++) {
      cx += l.corners[2 * i] / 4;
      cy += l.corners[2 * i + 1] / 4;
    }
    for (int i = 0; i < 4; i++) {
      l.corners[2 * i] += x - cx;
      l.corners[2 * i + 1] += y - cy;
    }
    scene.setCorners(id, l.corners);
    scene.save(this);
  }

  private void importMedia(List<Uri> uris, Runnable release, Runnable after) {
    if (uris.isEmpty()) {
      if (release != null) release.run();
      return;
    }
    Toast.makeText(this, R.string.map_adding, Toast.LENGTH_SHORT).show();
    MapMedia.importAll(
        this,
        uris,
        release,
        (added, failed) -> {
          if (failed > 0) Toast.makeText(this, R.string.map_failed, Toast.LENGTH_LONG).show();
          if (added > 0 && after != null) after.run();
        });
  }

  private static List<Uri> uris(ClipData clip, Uri single) {
    List<Uri> out = new ArrayList<>();
    if (clip != null) {
      for (int i = 0; i < clip.getItemCount(); i++) {
        Uri u = clip.getItemAt(i).getUri();
        if (u != null) out.add(u);
      }
    }
    if (single != null && !out.contains(single)) out.add(single);
    return out;
  }
}
