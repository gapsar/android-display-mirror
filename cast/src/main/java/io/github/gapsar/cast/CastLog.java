package io.github.gapsar.cast;

import android.util.Log;
import java.text.SimpleDateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.Locale;

final class CastLog {
  private static final int MAX_LINES = 300;
  private static final ArrayDeque<String> lines = new ArrayDeque<>();

  static synchronized void add(String msg) {
    Log.i("ProjectorCast", msg);
    lines.add(new SimpleDateFormat("HH:mm:ss", Locale.US).format(new Date()) + " " + msg);
    while (lines.size() > MAX_LINES) lines.remove();
  }

  static synchronized String text() {
    return String.join("\n", lines);
  }

  private CastLog() {}
}
