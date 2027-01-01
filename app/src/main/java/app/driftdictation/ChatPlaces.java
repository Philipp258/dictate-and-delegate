package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.content.Context;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.List;

/**
 * A recording's two places. The text, on a light sheet: exactly what Insert and Copy take, at first
 * what you said, then also what an assistant or you made of it, each as another version; what you
 * said stays the first. And the chat, where you talk with an assistant or others. Without anybody
 * else in it a recording is only the sheet; what you said to an assistant is only in the chat, until
 * there is a text to take.
 */
final class ChatPlaces extends LinearLayout {
  interface Actions {
    /** A bubble in the chat was tapped or held. */
    void bubble(Chat.Item i, View at);

    void again(Chat.Item i);

    /** A message's copy button: all of its text. */
    void copy(Chat.Item i, String text);

    /** The sheet was tapped. */
    void sheet();
  }

  private static final int AUTO = 0, TEXT = 1, CHAT = 2;
  /** The version that is what you said; the others are their item's ID. */
  private static final int SAID = -1;
  /** The sheet's rows of the other versions. */
  private static final int VERSION = 1_000_000;

  private final Ui ui;
  private final ChatHub hub;
  private final ChatLook look, paper;
  private final boolean over;
  private final LinearLayout sheet, tabBar;
  private final TextView note;
  private final LinearLayout sheetHead, chatHead;
  private final ChatView words, chat;
  /** What you tapped; AUTO until then and again as soon as something new comes. */
  private int tab, version;
  private String had = "", of = "";
  /** Where it was before an answer was awaited: it stays there until it comes. */
  private int before;
  /** It became a chat while it's recorded: it stays one. */
  private boolean talked;
  private boolean textSeen, chatSeen;

  /** over: the window over other apps. */
  ChatPlaces(Context context, ChatLook look, boolean over, Actions actions) {
    super(context);
    setOrientation(VERTICAL);
    ui = new Ui(context);
    hub = ChatHub.get(context);
    this.look = look;
    this.over = over;
    paper = ChatLook.paper();
    tabBar = ui.horizontal();
    addView(tabBar, new LayoutParams(-1, ui.dp(46)));
    note = ui.text("", 14, look.muted());
    note.setMaxLines(2);
    note.setPadding(ui.dp(4), ui.dp(8), ui.dp(4), 0);
    addView(note);
    tabBar.setVisibility(GONE); // Only on the whole screen; the window has them in the heads.
    note.setVisibility(GONE);
    sheet = ui.vertical();
    sheet.setBackground(ui.shape(paper.back(), look.line(), over ? 10 : 14));
    sheet.setPadding(ui.dp(over ? 10 : 14), 0, ui.dp(over ? 10 : 14), ui.dp(over ? 3 : 8));
    sheetHead = ui.horizontal();
    sheet.addView(sheetHead, new LayoutParams(-1, ui.dp(over ? 28 : 42)));
    words = new ChatView(context, paper, new ChatView.Actions() {
      public void bubble(Chat.Item i, View at) {
        actions.sheet();
      }

      public void again(Chat.Item i) {
        actions.again(i);
      }

      public void copy(Chat.Item i, String text) {}
    });
    sheet.addView(words);
    sheet.setOnClickListener(v -> actions.sheet());
    addView(sheet, new LayoutParams(-1, -2));
    chatHead = ui.horizontal();
    addView(chatHead, new LayoutParams(-1, ui.dp(over ? 28 : 34)));
    chat = new ChatView(context, look, new ChatView.Actions() {
      public void bubble(Chat.Item i, View at) {
        if (i.insert) version(i.id);
        else actions.bubble(i, at);
      }

      public void again(Chat.Item i) {
        actions.again(i);
      }

      public void copy(Chat.Item i, String text) {
        actions.copy(i, text);
      }
    });
    addView(chat, new LayoutParams(-1, 0, 1));
  }

  void size(float sp) {
    words.size(sp);
    chat.size(sp);
  }

  void toEnd() {
    words.toEnd();
    chat.toEnd();
  }

  /** What is newest again, whatever was tapped. */
  void newest() {
    tab = AUTO;
    version = AUTO;
  }

  /** The text is in view: what Insert and Copy would take can be read. */
  boolean text() {
    return textSeen;
  }

  boolean chat() {
    return chatSeen;
  }

  void toChat() {
    tab = CHAT;
    hub.changed();
  }

  /** You put a text there yourself: it is in front. */
  void toText() {
    tab = TEXT;
    version = AUTO;
    hub.changed();
  }

  void version(int id) {
    tab = TEXT;
    version = id;
    hub.changed();
  }

  /** The text shown; null: what you said. */
  Chat.Item shown(ChatHub.Shown s) {
    Chat c = s.chat();
    if (version == SAID) return null;
    if (version != AUTO && c.get(version) != null) return c.get(version);
    List<Chat.Item> texts = c.texts();
    if (texts.isEmpty() || s.live() && s.view().assistant() == Chat.NOBODY) return null;
    // Dictated since: that belongs to the text, so it's what you said again.
    Chat.Item last = texts.get(texts.size() - 1);
    if (s.live()) return last; // What you say now is on its way to an assistant.
    for (int n = c.index(last.id) + 1; n < c.items.size(); n++) {
      Chat.Item i = c.items.get(n);
      if (i.person() && (i.handedTo == Chat.NOBODY || i.handedTo == Chat.BUILT_IN && !i.dictated.isEmpty()) && !i.sound && !i.text.isBlank()) return null;
    }
    return last;
  }

  /** What the assistant wrote in the chat along with this text; null nothing. */
  static Chat.Item along(Chat c, Chat.Item text) {
    if (text == null || text.number == Chat.YOU) return null;
    for (int n = c.index(text.id) - 1; n >= 0; n--) {
      Chat.Item i = c.items.get(n);
      if (i.who != Chat.Who.ASSISTANT || i.number != text.number || !i.request.equals(text.request)) return null;
      if (!i.insert) return i;
    }
    return null;
  }

  /** A line about the chat while the text is in front, or the other way round. tap null: nothing to do. end: its end is what counts when there isn't room for all of it. */
  record Line(String text, int color, Runnable tap, boolean end) {
    Line(String text, int color, Runnable tap) {
      this(text, color, tap, false);
    }
  }

  /** What you have said and are saying, not sent yet: the last of it; "" nothing. screen: the recording of the screen that goes on. */
  static String saying(ChatHub.Shown s, String screen) {
    List<Chat.Item> said = s.chat().unsent(screen);
    ChatSession.Live l = s.view().live();
    return ((said.isEmpty() ? "" : said.get(said.size() - 1).text) + (l == null ? "" : " " + l.text())).trim();
  }

  /** What happens in the chat while the text is in front; null nothing. */
  Line beside(ChatHub.Shown s) {
    if (!textSeen || !talked) return null;
    Chat c = s.chat();
    if (s.live()) { // Your words stay in view.
      String words = saying(s, hub.now != null && hub.now.screen != null ? hub.now.screen.id : "");
      return words.isEmpty() ? null : new Line(words, look.muted(), this::toChat);
    }
    Chat.Item awaited = c.awaited();
    if (awaited != null) return state(s, awaited);
    Chat.Item said = along(c, shown(s));
    return said == null ? null : new Line(Markdown.plain(said.text).replaceAll("\\s+", " "), look.over(Robots.color(getContext(), said.number)), this::toChat);
  }

  /** It goes along with a recording of the screen. */
  private static boolean ofScreen(Chat c, Chat.Item item) {
    for (Chat.Item i : c.items) if (i.videoMs > 0 && i.request.equals(item.request)) return true;
    return false;
  }

  /** How a message stands that has no answer. */
  Line state(ChatHub.Shown s, Chat.Item item) {
    String who = hub.name(item.handedTo);
    return switch (item.sent) {
      case SENDING -> ofScreen(s.chat(), item) && !item.why.isEmpty() ? new Line(ChatView.sentence(item.why), look.muted(), null) : new Line(s.writing() ? tr("Writing it down, then it goes to %1$s", who) : item.why.isEmpty() ? tr("On its way to %1$s…", who) : tr("Goes to %1$s by itself: %2$s", who, item.why), look.muted(), null);
      case THERE -> ofScreen(s.chat(), item) && !item.why.isEmpty() ? new Line(ChatView.sentence(item.why), look.muted(), null) : new Line(item.why.isEmpty() ? tr("%1$s is answering…", who) : tr("%1$s waits: %2$s", who, item.why), look.muted(), null);
      case FAILED -> new Line(tr("%1$s: %2$s Tap to try again.", who, ChatView.sentence(item.why)), look.bad(), () -> hub.sendAgain(s.id(), item.request));
      default -> null;
    };
  }

  /** What is in front has been seen now. The other one keeps its dot; a short sentence that came with the text stands in the line above it. */
  void seen(ChatHub.Shown s) {
    Chat.Item said = textSeen && !s.live() ? along(s.chat(), shown(s)) : null;
    hub.seen(s.id(), textSeen, chatSeen || said != null && said.text.length() <= 60);
  }

  /** few: only a few lines are seen. first: this bubble from its beginning. hint: said while there is nothing. */
  void show(ChatHub.Shown s, boolean few, Chat.Item first, String hint) {
    Chat c = s.chat();
    ChatSession.View v = s.view();
    if (!s.id().equals(of)) {
      of = s.id();
      had = "";
      before = AUTO;
      talked = false;
    }
    news(s);
    boolean with = v != null && (v.assistant() != Chat.NOBODY || !v.into().isEmpty());
    talked = c.talk() || with || talked && s.live() && c.several();
    boolean any = c.anyWords(), texts = !c.texts().isEmpty(), hasText = !talked || texts || !s.live() && any && (c.own() || c.given() || c.notMade());
    int now = !talked ? TEXT : !hasText ? CHAT : tab != AUTO ? tab : auto(s);
    if (tab == AUTO) before = now;
    boolean tabs = talked && hasText;
    textSeen = now == TEXT;
    chatSeen = now == CHAT;
    if (!over) {
      tabBar.setVisibility(tabs ? VISIBLE : GONE);
      if (tabs) tabBar(s);
      Line line = beside(s);
      note.setVisibility(line == null ? GONE : VISIBLE);
      if (line != null) {
        note.setText(line.text());
        note.setTextColor(line.color());
        note.setEllipsize(s.live() ? TextUtils.TruncateAt.START : TextUtils.TruncateAt.END);
        note.setSingleLine(s.live());
        if (!s.live()) note.setMaxLines(2);
        note.setOnClickListener(line.tap() == null ? null : x -> line.tap().run());
      }
      ((LayoutParams) sheet.getLayoutParams()).topMargin = tabs ? ui.dp(8) : 0;
    }
    // On the whole screen a short text is a short sheet.
    size(sheet, over);
    size(words, over);
    sheet.setVisibility(textSeen ? VISIBLE : GONE);
    if (textSeen) {
      Chat.Item shown = shown(s);
      sheetHead(s, shown, tabs && over, any);
      if (shown == null) {
        Chat all = c.sheet(hub::name);
        words.show(s.with(all, live(v, all)), few, (version == SAID || !few && !s.live()) && !all.items.isEmpty() ? all.items.get(0) : null, hint);
      } else {
        Chat one = new Chat();
        Chat.Item i = new Chat.Item();
        i.text = shown.text;
        i.id = VERSION + shown.id;
        one.items.add(i);
        words.show(s.with(one, null), few, i, "");
      }
    }
    chat.setVisibility(chatSeen ? VISIBLE : GONE);
    chatHead.setVisibility(chatSeen && tabs && over ? VISIBLE : GONE);
    if (chatSeen) {
      if (chatHead.getVisibility() == VISIBLE) chatHead(s);
      chat.show(s, few, first, hint);
    }
  }

  private static void size(View v, boolean fill) {
    LayoutParams l = (LayoutParams) v.getLayoutParams();
    if (l != null && l.weight == (fill ? 1 : 0) && l.width == -1) return;
    LayoutParams now = fill ? new LayoutParams(-1, 0, 1) : new LayoutParams(-1, -2);
    if (l != null) now.topMargin = l.topMargin;
    v.setLayoutParams(now);
  }

  /** The words being recognised go on at the end of the running text. */
  private static ChatSession.Live live(ChatSession.View v, Chat all) {
    ChatSession.Live l = v == null ? null : v.live();
    if (l == null) return null;
    Chat.Item last = all.last();
    return new ChatSession.Live(Chat.Who.ME, 0, l.text(), l.lang(), "", last != null && last.person() ? last.id : 0);
  }

  /** An answer, or going on: then what is newest is shown again. */
  private void news(ChatHub.Shown s) {
    StringBuilder has = new StringBuilder(s.live() ? "live" + s.view().assistant() : "over");
    for (Chat.Item i : s.chat().items) if (i.who == Chat.Who.ASSISTANT && !(i.insert && i.request.isEmpty() && (i.number == Chat.YOU || !s.live()))) has.append(' ').append(i.id);
    if (!had.contentEquals(has)) newest();
    had = has.toString();
  }

  /** Where to look first: at the text, unless what came last is talk. */
  private int auto(ChatHub.Shown s) {
    if (s.live()) return CHAT;
    Chat c = s.chat();
    if (c.kind() == Chat.Kind.CHAT && c.ownLast()) return TEXT; // Dictated since, for nobody else.
    Chat.Item awaited = c.awaited();
    if (awaited != null && !awaited.dictated.isEmpty() && awaited.handedTo == Chat.BUILT_IN) return TEXT;
    Chat.Item last = null;
    for (Chat.Item i : c.items) if (i.who == Chat.Who.ASSISTANT) last = i;
    if (last == null && c.notMade()) return TEXT; // Nothing came of it: there are your words, to insert or to try again.
    if (awaited != null) return before != AUTO ? before : CHAT;
    if (last == null) return CHAT; // Other people, or a translation.
    if (last.insert) return TEXT;
    for (Chat.Item i : c.texts()) if (!last.request.isEmpty() && i.request.equals(last.request)) return TEXT;
    return CHAT;
  }

  // ------------------------------------------------------------------ the heads

  private String builtSheet = "", builtChat = "", builtTabs = "";

  private void sheetHead(ChatHub.Shown s, Chat.Item shown, boolean tabs, boolean any) {
    List<Chat.Item> texts = s.chat().texts();
    int count = texts.size() + (any ? 1 : 0), at = shown == null ? 1 : count;
    for (int n = 0; shown != null && n < texts.size(); n++) if (texts.get(n).id == shown.id) at = n + 1 + (any ? 1 : 0);
    String what = shown == null ? tr("What you said") : shown.title.isEmpty() ? hub.name(shown.number) : shown.title;
    boolean tools = !over && !s.live() && count > 0;
    boolean dot = tabs && fresh(s, false);
    String key = tabs + "" + talked + dot + what + at + "/" + count + s.live() + tools;
    for (Chat.Item i : texts) key += "." + i.id;
    if (key.equals(builtSheet)) return;
    builtSheet = key;
    sheetHead.removeAllViews();
    if (tabs) tabs(sheetHead, true, dot);
    else if (!talked) label(sheetHead, tr("Text"), 0xff8a6410);
    TextView name = ui.text(s.live() && count <= 1 ? "" : count > 1 ? what + " · " + tr("%1$d of %2$d", at, count) : what, 12.5f, paper.muted());
    name.setMaxLines(1);
    name.setEllipsize(TextUtils.TruncateAt.END);
    name.setGravity((!over && talked ? Gravity.START : Gravity.END) | Gravity.CENTER_VERTICAL);
    LayoutParams l = new LayoutParams(0, -1, 1);
    l.leftMargin = sheetHead.getChildCount() == 0 ? 0 : ui.dp(8);
    sheetHead.addView(name, l);
    int number = at;
    if (count > 1) {
      arrow(true, at > 1 ? v -> version(id(texts, number - 1, any)) : null);
      arrow(false, at < count ? v -> version(id(texts, number + 1, any)) : null);
    }
    if (tools) {
      tool(R.drawable.i_copy, tr("Copy the text"), v -> ((ChatActivity) getContext()).copy());
      tool(R.drawable.i_edit, tr("Change the text"), v -> ((ChatActivity) getContext()).change());
    }
  }

  private static int id(List<Chat.Item> texts, int at, boolean any) {
    int n = at - (any ? 2 : 1);
    return n < 0 ? SAID : texts.get(n).id;
  }

  private void arrow(boolean back, OnClickListener click) {
    ImageView v = new ImageView(getContext());
    v.setImageResource(R.drawable.i_back);
    if (!back) v.setRotation(180);
    v.setColorFilter(paper.text());
    v.setPadding(ui.dp(8), ui.dp(7), ui.dp(8), ui.dp(7));
    v.setContentDescription(back ? tr("The version before") : tr("The version after"));
    v.setOnClickListener(click);
    if (click == null) {
      v.setAlpha(0.2f);
      v.setClickable(false);
    }
    sheetHead.addView(v, new LayoutParams(ui.dp(34), -1));
  }

  private void tool(int image, String description, OnClickListener click) {
    ImageView v = new ImageView(getContext());
    v.setImageResource(image);
    v.setColorFilter(paper.text());
    v.setPadding(ui.dp(10), ui.dp(10), ui.dp(10), ui.dp(10));
    v.setContentDescription(description);
    v.setTooltipText(description);
    v.setOnClickListener(click);
    sheetHead.addView(v, new LayoutParams(ui.dp(42), -1));
  }

  /** Something came there that you haven't seen: a text, or an answer in the chat. */
  private static boolean fresh(ChatHub.Shown s, boolean text) {
    for (Chat.Item i : s.chat().items) if (i.who == Chat.Who.ASSISTANT && i.fresh && i.insert == text) return true;
    return false;
  }

  private void chatHead(ChatHub.Shown s) {
    boolean ready = fresh(s, true);
    if (builtChat.equals("" + ready)) return;
    builtChat = "" + ready;
    chatHead.removeAllViews();
    chatHead.setPadding(ui.dp(10), 0, 0, 0);
    tabs(chatHead, false, ready);
  }

  private static String told(boolean text, boolean dot) {
    return text ? dot ? tr("A text is ready. Show it") : tr("Text") : dot ? tr("Chat") + ", " + tr("New answer") : tr("Chat");
  }

  /** On the whole screen the two are chosen like the pages of the app: half the width each. */
  private void tabBar(ChatHub.Shown s) {
    String key = textSeen + "" + fresh(s, true) + fresh(s, false);
    if (key.equals(builtTabs)) return;
    builtTabs = key;
    tabBar.removeAllViews();
    for (boolean t : new boolean[] {true, false}) {
      boolean on = t == textSeen, dot = !on && fresh(s, t);
      LinearLayout tab = ui.vertical();
      TextView w = ui.text((t ? tr("Text") : tr("Chat")) + (dot ? " ●" : ""), 15, on ? look.text() : dot ? Ui.TEAL : look.muted());
      w.setTypeface(Ui.MEDIUM);
      w.setGravity(Gravity.CENTER);
      tab.addView(w, new LayoutParams(-1, ui.dp(42)));
      View line = new View(getContext());
      line.setBackground(ui.shape(on ? Ui.TEAL : 0, 0, 2));
      tab.addView(line, new LayoutParams(-1, ui.dp(3)));
      tab.setSelected(on);
      tab.setContentDescription(told(t, dot));
      if (!on) tab.setOnClickListener(v -> pick(t));
      tabBar.addView(tab, new LayoutParams(0, -2, 1));
    }
  }

  private void pick(boolean text) {
    tab = text ? TEXT : CHAT;
    hub.changed();
  }

  private void label(LinearLayout to, String text, int color) {
    TextView t = ui.text(text, 12.5f, color);
    t.setTypeface(Ui.BOLD);
    t.setGravity(Gravity.CENTER_VERTICAL);
    to.addView(t, new LayoutParams(-2, -1));
  }

  /** text: it is in front. dot: something new is in the other one. */
  private void tabs(LinearLayout to, boolean text, boolean dot) {
    int ink = text ? paper.text() : look.text(), page = text ? paper.back() : ChatLook.ON;
    for (boolean t : new boolean[] {true, false}) {
      boolean on = t == text;
      TextView v = ui.text((t ? tr("Text") : tr("Chat")) + (!on && dot ? " ●" : ""), 12.5f, on ? page : dot ? text ? 0xff8a6410 : ChatLook.YOU : text ? paper.muted() : look.muted());
      v.setTypeface(Ui.BOLD);
      v.setGravity(Gravity.CENTER);
      v.setPadding(ui.dp(10), 0, ui.dp(10), 0);
      if (on) v.setBackground(ui.shape(ink, 0, 11));
      v.setSelected(on);
      v.setContentDescription(told(t, !on && dot));
      v.setMinWidth(ui.dp(44));
      LayoutParams l = new LayoutParams(-2, ui.dp(21));
      l.leftMargin = to.getChildCount() == 0 ? 0 : ui.dp(3);
      if (!on) v.setOnClickListener(x -> pick(t));
      // The word is small, its place to tap isn't.
      to.addView(v, l);
    }
  }
}
