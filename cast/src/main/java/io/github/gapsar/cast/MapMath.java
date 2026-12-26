package io.github.gapsar.cast;

// corner-pin geometry; corners are 8 floats (x0,y0 .. x3,y3) for top-left, top-right, bottom-right, bottom-left
final class MapMath {
  // 3x3 column-major matrix taking (u, v, 1) on the unit square to homogeneous (X, Y, W)
  static float[] squareToQuad(float[] q) {
    double x0 = q[0], y0 = q[1], x1 = q[2], y1 = q[3], x2 = q[4], y2 = q[5], x3 = q[6], y3 = q[7];
    double sx = x0 - x1 + x2 - x3;
    double sy = y0 - y1 + y2 - y3;
    double dx1 = x1 - x2, dx2 = x3 - x2, dy1 = y1 - y2, dy2 = y3 - y2;
    double den = dx1 * dy2 - dx2 * dy1;
    double g = den == 0 ? 0 : (sx * dy2 - dx2 * sy) / den;
    double h = den == 0 ? 0 : (dx1 * sy - sx * dy1) / den;
    double a = x1 - x0 + g * x1, b = x3 - x0 + h * x3, c = x0;
    double d = y1 - y0 + g * y1, e = y3 - y0 + h * y3, f = y0;
    return new float[] {
      (float) a, (float) d, (float) g, (float) b, (float) e, (float) h, (float) c, (float) f, 1f
    };
  }

  // the same quad in GL clip space, where y points up
  static float[] toClip(float[] q) {
    float[] out = new float[8];
    for (int i = 0; i < 4; i++) {
      out[2 * i] = 2 * q[2 * i] - 1;
      out[2 * i + 1] = 1 - 2 * q[2 * i + 1];
    }
    return out;
  }

  // a corner pin only makes sense for a convex, untwisted quad
  static boolean isConvex(float[] q) {
    int sign = 0;
    for (int i = 0; i < 4; i++) {
      float ax = q[(2 * i + 2) % 8] - q[2 * i], ay = q[(2 * i + 3) % 8] - q[2 * i + 1];
      float bx = q[(2 * i + 4) % 8] - q[(2 * i + 2) % 8], by = q[(2 * i + 5) % 8] - q[(2 * i + 3) % 8];
      float cross = ax * by - ay * bx;
      if (Math.abs(cross) < 1e-6f) return false;
      int s = cross > 0 ? 1 : -1;
      if (sign != 0 && s != sign) return false;
      sign = s;
    }
    return true;
  }

  static boolean contains(float[] q, float x, float y) {
    boolean in = false;
    for (int i = 0, j = 3; i < 4; j = i++) {
      float xi = q[2 * i], yi = q[2 * i + 1], xj = q[2 * j], yj = q[2 * j + 1];
      if ((yi > y) != (yj > y) && x < (xj - xi) * (y - yi) / (yj - yi) + xi) in = !in;
    }
    return in;
  }

  // centered rectangle of the given aspect (width / height) in a frame of the given aspect
  static float[] centered(float mediaAspect, float frameAspect, float size) {
    float h = size;
    float w = h * mediaAspect / frameAspect;
    if (w > size) {
      w = size;
      h = w * frameAspect / mediaAspect;
    }
    float l = 0.5f - w / 2, t = 0.5f - h / 2, r = 0.5f + w / 2, b = 0.5f + h / 2;
    return new float[] {l, t, r, t, r, b, l, b};
  }

  private MapMath() {}
}
