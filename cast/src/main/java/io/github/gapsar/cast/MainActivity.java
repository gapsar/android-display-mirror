package io.github.gapsar.cast;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.media.projection.MediaProjectionConfig;
import android.media.projection.MediaProjectionManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;
import java.util.ArrayList;
import java.util.List;

public class MainActivity extends Activity {
  private static final int REQUEST_CAPTURE = 1;
  private static final int REQUEST_NOTIFICATIONS = 2;
  private static final int REQUEST_MIC = 3;
  private static final int DEFAULT_PORT = 7000;

  private static final class Device {
    final String name;
    final String host;
    final int port;

    Device(String name, String host, int port) {
      this.name = name;
      this.host = host;
      this.port = port;
    }

    @Override
    public String toString() {
      return name + "  (" + host + ")";
    }
  }

  private final List<Device> devices = new ArrayList<>();
  private ArrayAdapter<Device> adapter;
  private SharedPreferences prefs;
  private TextView status;
  private Spinner spinner;
  private Button mainButton;
  private Button scanButton;
  private Switch light;
  private Switch smooth;
  private Switch mic;
  private TextView micStatus;
  private ProgressBar micLevel;
  private SeekBar micVolume;
  private SeekBar micReverb;
  private SeekBar micGate;
  private final Handler handler = new Handler(Looper.getMainLooper());
  private final Runnable micTicker = this::tickMic;
  private boolean scanning;
  private Device pending;
  private int error;

  @Override
  protected void onCreate(Bundle saved) {
    super.onCreate(saved);
    setContentView(R.layout.main);
    prefs = getSharedPreferences("cast", MODE_PRIVATE);
    status = findViewById(R.id.status);
    spinner = findViewById(R.id.devices);
    mainButton = findViewById(R.id.main_button);
    scanButton = findViewById(R.id.scan);
    light = findViewById(R.id.light);
    smooth = findViewById(R.id.smooth);

    adapter = new ArrayAdapter<>(this, android.R.layout.simple_spinner_item, devices);
    adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
    spinner.setAdapter(adapter);

    // the last projector is usable at once, before the scan ends
    String host = prefs.getString("host", null);
    if (host != null) {
      addDevice(new Device(prefs.getString("name", host), host, prefs.getInt("port", DEFAULT_PORT)));
    }

    light.setChecked(prefs.getBoolean("light", false));
    light.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean("light", on).apply());
    smooth.setChecked(prefs.getBoolean("smooth", true));
    smooth.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean("smooth", on).apply());
    setUpMic();
    mainButton.setOnClickListener(v -> onMainButton());
    scanButton.setOnClickListener(v -> scan());
    findViewById(R.id.manual).setOnClickListener(v -> askAddress());
    findViewById(R.id.log).setOnClickListener(v -> showLog());
    findViewById(R.id.open_mapping)
        .setOnClickListener(v -> startActivity(new Intent(this, MappingActivity.class)));
    spinner.setOnItemSelectedListener(
        new AdapterView.OnItemSelectedListener() {
          @Override
          public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
            remember(devices.get(position));
          }

          @Override
          public void onNothingSelected(AdapterView<?> parent) {}
        });

    if (Build.VERSION.SDK_INT >= 33
        && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED) {
      requestPermissions(
          new String[] {Manifest.permission.POST_NOTIFICATIONS}, REQUEST_NOTIFICATIONS);
    }
    if (CastService.state() == CastService.State.IDLE) scan();
  }

  @Override
  protected void onStart() {
    super.onStart();
    CastService.setListener(
        (state, errorRes) -> {
          error = errorRes;
          show(state);
        });
    MicService.setListener(this::refreshMic);
    refreshMic();
  }

  @Override
  protected void onStop() {
    CastService.setListener(null);
    MicService.setListener(null);
    handler.removeCallbacks(micTicker);
    super.onStop();
  }

  private void show(CastService.State state) {
    boolean idle = state == CastService.State.IDLE;
    switch (state) {
      case CONNECTING:
        status.setText(R.string.state_connecting);
        break;
      case CASTING:
        status.setText(R.string.state_casting);
        break;
      case RECONNECTING:
        status.setText(R.string.state_reconnecting);
        break;
      default:
        if (error != 0) status.setText(error);
        else if (!devices.isEmpty()) status.setText(R.string.state_ready);
        else status.setText(scanning ? R.string.state_searching : R.string.state_none);
    }
    mainButton.setText(idle ? R.string.start : R.string.stop);
    mainButton.setEnabled(!idle || !devices.isEmpty());
    spinner.setEnabled(idle);
    spinner.setVisibility(devices.isEmpty() ? View.GONE : View.VISIBLE);
    scanButton.setEnabled(idle && !scanning);
  }

  private void setUpMic() {
    mic = findViewById(R.id.mic);
    micStatus = findViewById(R.id.mic_status);
    micLevel = findViewById(R.id.mic_level);
    micVolume = slider(R.id.mic_volume, "mic_volume", 60);
    micReverb = slider(R.id.mic_reverb, "mic_reverb", 25);
    micGate = slider(R.id.mic_gate, "mic_gate", 40);
    sendMicSettings();
    // a click only comes from the user, unlike a checked change
    mic.setOnClickListener(
        v -> {
          if (!mic.isChecked()) {
            MicService.stop(this);
          } else if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
              == PackageManager.PERMISSION_GRANTED) {
            MicService.start(this);
          } else {
            mic.setChecked(false);
            requestPermissions(new String[] {Manifest.permission.RECORD_AUDIO}, REQUEST_MIC);
          }
        });
  }

  private SeekBar slider(int id, String key, int initial) {
    SeekBar bar = findViewById(id);
    bar.setMax(100);
    bar.setProgress(prefs.getInt(key, initial));
    bar.setOnSeekBarChangeListener(
        new SeekBar.OnSeekBarChangeListener() {
          @Override
          public void onProgressChanged(SeekBar b, int value, boolean fromUser) {
            if (fromUser) sendMicSettings();
          }

          @Override
          public void onStartTrackingTouch(SeekBar b) {}

          @Override
          public void onStopTrackingTouch(SeekBar b) {
            prefs.edit().putInt(key, b.getProgress()).apply();
          }
        });
    return bar;
  }

  private void sendMicSettings() {
    if (micVolume == null || micReverb == null || micGate == null) return;
    MicService.set(micVolume.getProgress(), micReverb.getProgress(), micGate.getProgress());
  }

  private void refreshMic() {
    mic.setChecked(MicService.isOn());
    handler.removeCallbacks(micTicker);
    tickMic();
  }

  private void tickMic() {
    micLevel.setProgress(MicService.levelPercent());
    if (!MicService.isOn()) micStatus.setText(R.string.mic_desc);
    else if (MicService.isOnPhoneSpeaker()) micStatus.setText(R.string.mic_no_speaker);
    else if (MicService.turnedDown()) micStatus.setText(R.string.mic_turned_down);
    else micStatus.setText(R.string.mic_on);
    if (MicService.isOn()) handler.postDelayed(micTicker, 80);
  }

  @Override
  public void onRequestPermissionsResult(int request, String[] permissions, int[] results) {
    super.onRequestPermissionsResult(request, permissions, results);
    if (request != REQUEST_MIC) return;
    if (results.length > 0 && results[0] == PackageManager.PERMISSION_GRANTED) {
      MicService.start(this);
    } else {
      Toast.makeText(this, R.string.mic_denied, Toast.LENGTH_LONG).show();
    }
  }

  private void refresh() {
    show(CastService.state());
  }

  private void addDevice(Device device) {
    for (int i = 0; i < devices.size(); i++) {
      if (devices.get(i).host.equals(device.host)) {
        devices.set(i, device);
        adapter.notifyDataSetChanged();
        return;
      }
    }
    devices.add(device);
    adapter.notifyDataSetChanged();
  }

  private void scan() {
    if (scanning) return;
    scanning = true;
    error = 0;
    refresh();
    Finder.scan(
        this,
        new Finder.Callback() {
          @Override
          public void onFound(String name, String host, int port) {
            CastLog.add("found " + name + " at " + host + ":" + port);
            addDevice(new Device(name, host, port));
            // same projector, new address: prefer the one that just answered
            if (name.equals(prefs.getString("name", null))) select(host);
            refresh();
          }

          @Override
          public void onDone() {
            scanning = false;
            refresh();
          }
        });
  }

  private void select(String host) {
    for (int i = 0; i < devices.size(); i++) {
      if (devices.get(i).host.equals(host)) spinner.setSelection(i);
    }
  }

  private void onMainButton() {
    if (CastService.state() != CastService.State.IDLE) {
      CastService.stop(this);
      return;
    }
    pending = (Device) spinner.getSelectedItem();
    if (pending == null) return;
    MediaProjectionManager manager = getSystemService(MediaProjectionManager.class);
    Intent request =
        Build.VERSION.SDK_INT >= 34
            ? manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
            : manager.createScreenCaptureIntent();
    startActivityForResult(request, REQUEST_CAPTURE);
  }

  @Override
  protected void onActivityResult(int request, int result, Intent data) {
    super.onActivityResult(request, result, data);
    if (request != REQUEST_CAPTURE || result != RESULT_OK || data == null) return;
    Device device = pending != null ? pending : (Device) spinner.getSelectedItem();
    if (device == null) return;
    remember(device);
    CastService.start(
        this, result, data, device.host, device.port, light.isChecked(), smooth.isChecked());
  }

  private void remember(Device device) {
    prefs
        .edit()
        .putString("name", device.name)
        .putString("host", device.host)
        .putInt("port", device.port)
        .apply();
  }

  private void askAddress() {
    EditText input = new EditText(this);
    input.setHint(R.string.manual_hint);
    input.setSingleLine(true);
    new AlertDialog.Builder(this)
        .setTitle(R.string.manual)
        .setView(input)
        .setNegativeButton(R.string.cancel, null)
        .setPositiveButton(
            R.string.ok,
            (d, w) -> {
              Device device = parseAddress(input.getText().toString().trim());
              if (device == null) {
                Toast.makeText(this, R.string.manual_bad, Toast.LENGTH_LONG).show();
                return;
              }
              addDevice(device);
              select(device.host);
              refresh();
            })
        .show();
  }

  private static Device parseAddress(String text) {
    String[] parts = text.split(":", -1);
    if (parts.length > 2 || !parts[0].matches("[A-Za-z0-9.-]+")) return null;
    int port = DEFAULT_PORT;
    if (parts.length == 2) {
      try {
        port = Integer.parseInt(parts[1]);
      } catch (NumberFormatException e) {
        return null;
      }
      if (port < 1 || port > 65535) return null;
    }
    return new Device(parts[0], parts[0], port);
  }

  private void showLog() {
    String text = CastLog.text();
    new AlertDialog.Builder(this)
        .setTitle(R.string.log)
        .setMessage(text)
        .setNegativeButton(R.string.close, null)
        .setPositiveButton(
            R.string.copy,
            (d, w) ->
                getSystemService(ClipboardManager.class)
                    .setPrimaryClip(ClipData.newPlainText("log", text)))
        .show();
  }
}
