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

  /** This many are shown at once. */
  static final int COMMON = 7;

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

  /** What the first bubble says, for whoever hasn't seen the app: in their language. */
  static String greeting(String code) {
    return switch (code) {
      case "de" -> "Hallo. Diese App übersetzt, was wir sagen. Sprich einfach ganz normal.";
      case "es" -> "Hola. Esta app traduce lo que decimos. Habla con normalidad.";
      case "fr" -> "Bonjour. Cette appli traduit ce que nous disons. Parle normalement.";
      case "it" -> "Ciao. Questa app traduce quello che diciamo. Parla normalmente.";
      case "pt" -> "Olá. Esta app traduz o que dizemos. Fala normalmente.";
      case "tr" -> "Merhaba. Bu uygulama söylediklerimizi çeviriyor. Normal konuşabilirsin.";
      case "ar" -> "مرحبًا. هذا التطبيق يترجم ما نقوله. تحدّث بشكل عادي.";
      case "pl" -> "Cześć. Ta aplikacja tłumaczy to, co mówimy. Mów normalnie.";
      case "ru" -> "Здравствуйте. Это приложение переводит то, что мы говорим. Говорите как обычно.";
      case "uk" -> "Вітаю. Цей застосунок перекладає те, що ми говоримо. Говоріть як зазвичай.";
      case "nl" -> "Hallo. Deze app vertaalt wat we zeggen. Praat gewoon normaal.";
      case "el" -> "Γεια σας. Αυτή η εφαρμογή μεταφράζει όσα λέμε. Μιλήστε κανονικά.";
      case "ro" -> "Bună. Această aplicație traduce ce spunem. Vorbește normal.";
      case "zh" -> "你好。这个应用会翻译我们说的话。请正常说话。";
      case "ja" -> "こんにちは。このアプリは私たちの会話を翻訳します。普通に話してください。";
      case "hi" -> "नमस्ते। यह ऐप हमारी बातों का अनुवाद करता है। सामान्य रूप से बोलिए।";
      default -> "Hello. This app translates what we say. Just talk normally.";
    };
  }
}
