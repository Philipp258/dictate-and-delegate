package app.driftdictation;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.drawable.Drawable;
import java.util.ArrayList;
import java.util.List;

/** Each assistant looks like what it is: a robot in its own colour, which you pick. Chat.BUILT_IN is the app's own. */
final class Robots {
  private Robots() {}

  static final int[] IMAGES = {R.drawable.i_robot_1, R.drawable.i_robot_2, R.drawable.i_robot_3, R.drawable.i_robot_4, R.drawable.i_robot_5, R.drawable.i_robot_6};

  /** The colours to pick from; the first is the built-in one's until you choose. */
  static final int[] COLORS = {0xffb79cff, 0xff6fa8ff, 0xffff9d5c, 0xff4fd1b5, 0xffff8fb1, 0xffd6c95a};

  private static String key(int assistant, String what) {
    return "robot." + (assistant + 1) + "." + what;
  }

  private static SharedPreferences prefs(Context c) {
    return TalkAccess.prefs(c);
  }

  static int image(Context c, int assistant) {
    return Math.floorMod(prefs(c).getInt(key(assistant, "image"), assistant + 1), IMAGES.length);
  }

  static int color(Context c, int assistant) {
    return COLORS[Math.floorMod(prefs(c).getInt(key(assistant, "color"), assistant + 1), COLORS.length)];
  }

  static void set(Context c, int assistant, int image, int color) {
    prefs(c).edit().putInt(key(assistant, "image"), image).putInt(key(assistant, "color"), color).apply();
  }

  static Drawable drawable(Context c, int assistant, int tint) {
    Drawable d = c.getDrawable(IMAGES[image(c, assistant)]).mutate();
    d.setTint(tint);
    return d;
  }

  /** Those you can choose now: the built-in one, and the connected ones. */
  static List<Integer> offered(Context c) {
    List<Integer> out = new ArrayList<>();
    if (OpenRouter.ready(c) || Anthropic.hasKey(c)) out.add(Chat.BUILT_IN);
    out.addAll(Assistants.offered(c));
    return out;
  }

  /** The colour over another, by so much of it (0 to 1). */
  static int mix(int color, int under, float share) {
    int out = 0xff;
    for (int shift = 16; shift >= 0; shift -= 8) out = out << 8 | Math.round((color >> shift & 0xff) * share + (under >> shift & 0xff) * (1 - share));
    return out;
  }
}
