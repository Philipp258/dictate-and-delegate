package app.driftdictation;

/** The chat's colours: over other apps it's always dark, in the app it's as the app is. */
record ChatLook(int back, int card, int line, int soft, int text, int muted, int dim, int me, int other, int bad, float tint) {
  static final int REC = 0xffff5d55, YOU = 0xfff2c14e, TRANSLATION = 0xff4fd1b5, ON = 0xff0e1013;

  static ChatLook over() {
    return new ChatLook(0xf51b1f26, 0xff171a1f, 0xff454c58, 0xff20242b, 0xffe9e6df, 0xff9aa0aa, 0xff6d7480, 0xff3a3222, 0xff262b33, 0xffffa08f, 0.35f);
  }

  /** The sheet the text stands on: light everywhere, so it's never taken for the chat. */
  static ChatLook paper() {
    return new ChatLook(0xfff3efe4, 0xfff3efe4, 0xffd8d0bd, 0xffe7e0cf, 0xff1c1b18, 0xff5d594e, 0xff99958a, 0, 0, 0xffa8321f, 0);
  }

  boolean sheet() {
    return me == 0;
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
