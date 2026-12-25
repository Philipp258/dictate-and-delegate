package app.driftdictation;

/** The languages the translator offers: the common ones first, the rest behind "More". */
final class Languages {
  private Languages() {}

  record Language(String code, String flag, String name, String english) {}

  static final Language[] ALL = {
    new Language("en", "🇬🇧", "English", "English"),
    new Language("de", "🇩🇪", "Deutsch", "German"),
    new Language("es", "🇪🇸", "Español", "Spanish"),
    new Language("fr", "🇫🇷", "Français", "French"),
    new Language("it", "🇮🇹", "Italiano", "Italian"),
    new Language("pt", "🇵🇹", "Português", "Portuguese"),
    new Language("tr", "🇹🇷", "Türkçe", "Turkish"),
    new Language("ar", "🌐", "العربية", "Arabic"),
    new Language("pl", "🇵🇱", "Polski", "Polish"),
    new Language("ru", "🇷🇺", "Русский", "Russian"),
    new Language("uk", "🇺🇦", "Українська", "Ukrainian"),
    new Language("nl", "🇳🇱", "Nederlands", "Dutch"),
    new Language("el", "🇬🇷", "Ελληνικά", "Greek"),
    new Language("ro", "🇷🇴", "Română", "Romanian"),
    new Language("zh", "🇨🇳", "中文", "Chinese"),
    new Language("ja", "🇯🇵", "日本語", "Japanese"),
    new Language("hi", "🇮🇳", "हिन्दी", "Hindi")
  };

  static Language of(String code) {
    for (Language l : ALL) if (l.code().equals(code)) return l;
    return new Language(code == null ? "" : code, "🌐", code == null ? "" : code, code == null || code.isEmpty() ? "Unknown language" : code);
  }

  static boolean known(String code) {
    for (Language l : ALL) if (l.code().equals(code)) return true;
    return false;
  }

  /** The code of a language given as code or English name; "" when it isn't one of these. */
  static String code(String language) {
    for (Language l : ALL) if (l.code().equalsIgnoreCase(language) || l.english().equalsIgnoreCase(language)) return l.code();
    return "";
  }

  static String english(String code) {
    return of(code).english();
  }
}
