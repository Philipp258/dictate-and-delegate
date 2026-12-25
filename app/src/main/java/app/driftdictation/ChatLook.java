package app.driftdictation;

/** The chat's colours: over other apps it's always dark, in the app it's as the app is. */
record ChatLook(int back, int card, int line, int soft, int text, int muted, int dim, int me, int other, int bad, float tint) {
  static final int REC = 0xffff5d55, YOU = 0xfff2c14e, TRANSLATION = 0xff4fd1b5, ON = 0xff0e1013;

  static ChatLook over() {
    return new ChatLook(0xf51b1f26, 0xff171a1f, 0xff454c58, 0xff20242b, 0xffe9e6df, 0xff9aa0aa, 0xff6d7480, 0xff3a3222, 0xff262b33, 0xffffa08f, 0.35f);
  }

  static ChatLook app() {
    if (Ui.dark) return new ChatLook(Ui.BG, Ui.SOFT_BG, Ui.LINE, Ui.PANEL, Ui.INK, Ui.MUTED, 0xff6d7480, 0xff3a3222, 0xff262b33, Ui.WARN, 0.35f);
    return new ChatLook(Ui.BG, Ui.SOFT_BG, Ui.LINE, Ui.PANEL, Ui.INK, Ui.MUTED, 0xff8b9893, 0xfffcf0cf, 0xffeef2f0, Ui.WARN, 0.25f);
  }

  /** An assistant's colour as a line on this background: darker on a light one, so it can be seen. */
  int over(int color) {
    return (back & 0xff) > 0x80 ? Robots.mix(color, 0xff000000, 0.72f) : color;
  }

  /** An assistant's bubble. */
  int bubble(int color) {
    return Robots.mix(color, 0xff000000 | back, tint);
  }
}
