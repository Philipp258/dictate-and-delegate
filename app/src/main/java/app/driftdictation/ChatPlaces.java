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
 * else in it a recording is only the sheet.
 */
final class ChatPlaces extends LinearLayout {
  interface Actions {
    /** A bubble in the chat was tapped or held. */
    void bubble(Chat.Item i, View at);

    void again(Chat.Item i);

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
  private final Sheet sheet;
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
    sheet = new Sheet(context);
    sheet.setOrientation(VERTICAL);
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
    });
    sheet.addView(words);
    sheet.setOnClickListener(v -> actions.sheet());
    addView(sheet);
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
    });
    addView(chat, new LayoutParams(-1, 0, 1));
  }

  /** As high as its text, up to a limit; or as high as there is room. */
  private static final class Sheet extends LinearLayout {
    int most;

    Sheet(Context c) {
      super(c);
    }

    @Override
    protected void onMeasure(int width, int height) {
      if (most > 0 && MeasureSpec.getMode(height) != MeasureSpec.EXACTLY) height = MeasureSpec.makeMeasureSpec(Math.min(most, MeasureSpec.getSize(height)), MeasureSpec.AT_MOST);
      super.onMeasure(width, height);
    }
  }

  /** How much of the height the text may take when the chat is under it. */
  private int room;
  private boolean alone, onlySaid;

  @Override
  protected void onMeasure(int width, int height) {
    room = MeasureSpec.getSize(height);
    sheet.most = alone ? room : onlySaid ? ui.dp(over ? 76 : 100) : Math.round(room * 0.45f);
    super.onMeasure(width, height);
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
    // Said since, and not to an assistant: that belongs to the text, so it's what you said again.
    Chat.Item last = texts.get(texts.size() - 1);
    if (s.live()) return last; // What you say now is on its way to an assistant.
    for (int n = c.index(last.id) + 1; n < c.items.size(); n++) {
      Chat.Item i = c.items.get(n);
      if (i.person() && i.handedTo == Chat.NOBODY && !i.sound && !i.text.isBlank()) return null;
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

  /** stacked: there is room for both, the text above the chat. first: this bubble from its beginning. hint: said while there is nothing. */
  void show(ChatHub.Shown s, boolean stacked, Chat.Item first, String hint) {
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
    boolean any = c.anyWords(), texts = !c.texts().isEmpty(), hasText = !talked || texts || !s.live() && any;
    int now = !talked ? TEXT : !hasText ? CHAT : tab != AUTO ? tab : auto(s);
    if (tab == AUTO) before = now;
    boolean both = stacked && talked && hasText;
    textSeen = hasText && (both || now == TEXT);
    chatSeen = talked && (both || now == CHAT);

    onlySaid = both && !texts;
    alone = !both;
    // On the whole screen a short text is a short sheet.
    boolean fill = !both && over;
    size(sheet, fill);
    size(words, fill);
    sheet.setVisibility(textSeen ? VISIBLE : GONE);
    if (textSeen) {
      Chat.Item shown = shown(s);
      sheetHead(s, shown, talked && hasText && !both, any);
      if (shown == null) {
        Chat all = c.sheet(hub::name);
        words.show(s.with(all, live(v, all)), over && !stacked, (version == SAID || both && !s.live()) && !all.items.isEmpty() ? all.items.get(0) : null, hint);
      } else {
        Chat one = new Chat();
        Chat.Item i = new Chat.Item();
        i.text = shown.text;
        i.id = VERSION + shown.id;
        one.items.add(i);
        words.show(s.with(one, null), over && !stacked, i, "");
      }
    }
    chat.setVisibility(chatSeen ? VISIBLE : GONE);
    chatHead.setVisibility(chatSeen && (both || hasText) ? VISIBLE : GONE);
    if (chatSeen) {
      if (chatHead.getVisibility() == VISIBLE) chatHead(s, !both);
      chat.show(s, over && !stacked, first, hint);
    }
  }

  private static void size(View v, boolean fill) {
    LayoutParams l = (LayoutParams) v.getLayoutParams();
    if (l != null && l.weight == (fill ? 1 : 0) && l.width == -1) return;
    v.setLayoutParams(fill ? new LayoutParams(-1, 0, 1) : new LayoutParams(-1, -2));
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
    for (Chat.Item i : s.chat().items) if (i.who == Chat.Who.ASSISTANT) has.append(' ').append(i.id);
    if (!had.contentEquals(has)) newest();
    had = has.toString();
  }

  /** Where to look first: at the text, unless what came last is talk. */
  private int auto(ChatHub.Shown s) {
    if (s.live()) return CHAT;
    Chat c = s.chat();
    Chat.Item awaited = c.awaited();
    if (awaited != null) return before != AUTO ? before : CHAT;
    Chat.Item last = null;
    for (Chat.Item i : c.items) if (i.who == Chat.Who.ASSISTANT) last = i;
    if (last == null) return CHAT; // Other people, or a translation.
    if (last.insert) return TEXT;
    for (Chat.Item i : c.texts()) if (!last.request.isEmpty() && i.request.equals(last.request)) return TEXT;
    return CHAT;
  }

  // ------------------------------------------------------------------ the heads

  private String builtSheet = "", builtChat = "";

  private void sheetHead(ChatHub.Shown s, Chat.Item shown, boolean tabs, boolean any) {
    List<Chat.Item> texts = s.chat().texts();
    int count = texts.size() + (any ? 1 : 0), at = shown == null ? 1 : count;
    for (int n = 0; shown != null && n < texts.size(); n++) if (texts.get(n).id == shown.id) at = n + 1 + (any ? 1 : 0);
    String what = shown == null ? tr("What you said") : shown.title.isEmpty() ? hub.name(shown.number) : shown.title;
    boolean tools = !over && !s.live() && count > 0;
    String key = tabs + what + at + "/" + count + s.live() + tools;
    if (key.equals(builtSheet)) return;
    builtSheet = key;
    sheetHead.removeAllViews();
    if (tabs) tabs(sheetHead, true, false);
    else label(sheetHead, tr("Text"), 0xff8a6410);
    TextView name = ui.text(s.live() && count <= 1 ? "" : count > 1 ? what + " · " + tr("%1$d of %2$d", at, count) : what, 12.5f, paper.muted());
    name.setMaxLines(1);
    name.setEllipsize(TextUtils.TruncateAt.END);
    name.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
    LayoutParams l = new LayoutParams(0, -1, 1);
    l.leftMargin = ui.dp(8);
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

  private void chatHead(ChatHub.Shown s, boolean tabs) {
    int with = s.live() ? s.view().assistant() : ChatRow.with(s.chat());
    boolean ready = false;
    for (Chat.Item i : s.chat().texts()) ready |= i.fresh;
    String key = tabs + "|" + with + ready + (with == Chat.NOBODY ? "" : hub.name(with));
    if (key.equals(builtChat)) return;
    builtChat = key;
    chatHead.removeAllViews();
    chatHead.setPadding(ui.dp(tabs ? 10 : 4), 0, 0, 0);
    if (tabs) tabs(chatHead, false, ready);
    else label(chatHead, with == Chat.NOBODY ? tr("Chat") : tr("Chat with %1$s", with == Chat.BUILT_IN ? tr("the assistant") : hub.name(with)), look.muted());
  }

  private void label(LinearLayout to, String text, int color) {
    TextView t = ui.text(text, 12.5f, color);
    t.setTypeface(Ui.BOLD);
    t.setGravity(Gravity.CENTER_VERTICAL);
    to.addView(t, new LayoutParams(-2, -1));
  }

  /** ready: a text came that you haven't seen. */
  private void tabs(LinearLayout to, boolean text, boolean ready) {
    int ink = text ? paper.text() : look.text(), page = text ? paper.back() : ChatLook.ON;
    for (boolean t : new boolean[] {true, false}) {
      boolean on = t == text;
      TextView v = ui.text((t ? tr("Text") : tr("Chat")) + (t && ready ? " ●" : ""), 12.5f, on ? page : t && ready ? ChatLook.YOU : text ? paper.muted() : look.muted());
      v.setTypeface(Ui.BOLD);
      v.setGravity(Gravity.CENTER);
      v.setPadding(ui.dp(10), 0, ui.dp(10), 0);
      if (on) v.setBackground(ui.shape(ink, 0, 11));
      v.setSelected(on);
      v.setContentDescription(!t ? tr("Chat") : ready ? tr("A text is ready. Show it") : tr("Text"));
      v.setMinWidth(ui.dp(44));
      LayoutParams l = new LayoutParams(-2, ui.dp(21));
      l.leftMargin = to.getChildCount() == 0 ? 0 : ui.dp(3);
      if (!on) v.setOnClickListener(x -> {
        tab = t ? TEXT : CHAT;
        hub.changed();
      });
      // The word is small, its place to tap isn't.
      to.addView(v, l);
    }
  }
}
