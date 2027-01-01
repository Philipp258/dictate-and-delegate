package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.graphics.drawable.GradientDrawable;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.HeaderViewListAdapter;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * What the app shows when you open it: your recordings and your assistants, with the button that
 * starts a recording below both. Also the first start. Part of MainActivity, which has the frame.
 */
final class HomePages {
  private final MainActivity a;
  private final Ui ui;
  private ListView list;
  private View head;
  private EditText search;
  private Button start;
  private List<NoteList.Note> notes = new ArrayList<>();
  /** Calls from before 5.0 (a recording per message), opened to show their messages. */
  private final Set<String> openCalls = new HashSet<>();
  private boolean loaded;
  private String query = "";
  private final MonthCard month;

  HomePages(MainActivity activity, Ui ui) {
    a = activity;
    this.ui = ui;
    month = new MonthCard(activity, ui);
  }

  static boolean has(String page) {
    return page.equals("home") || page.equals("assistants");
  }

  // ------------------------------------------------------------------ the frame of both

  /** The name, settings, and the two tabs. */
  void top(LinearLayout root, String page) {
    LinearLayout bar = ui.horizontal();
    bar.setPadding(ui.dp(20), ui.dp(6), ui.dp(8), 0);
    bar.addView(ui.title(BuildConfig.BETA ? a.getString(R.string.app_name) : "Dictate & Delegate", 22), new LinearLayout.LayoutParams(0, -2, 1));
    ImageView gear = new ImageView(a);
    gear.setImageResource(R.drawable.i_gear);
    gear.setColorFilter(Ui.MUTED);
    gear.setPadding(ui.dp(12), ui.dp(12), ui.dp(12), ui.dp(12));
    gear.setContentDescription(tr("Settings"));
    gear.setOnClickListener(v -> a.open("settings"));
    bar.addView(gear, new LinearLayout.LayoutParams(ui.dp(48), ui.dp(48)));
    root.addView(bar);
    LinearLayout tabs = ui.horizontal();
    tabs.setPadding(ui.dp(20), 0, ui.dp(20), 0);
    tab(tabs, tr("History"), "home", page);
    tab(tabs, tr("Assistants"), "assistants", page);
    root.addView(tabs);
    root.addView(ui.divider());
  }

  private void tab(LinearLayout tabs, String label, String of, String page) {
    boolean on = of.equals(page);
    LinearLayout t = ui.vertical();
    TextView w = ui.text(label, 15, on ? Ui.INK : Ui.MUTED);
    w.setTypeface(Ui.MEDIUM);
    w.setGravity(Gravity.CENTER);
    t.addView(w, new LinearLayout.LayoutParams(-1, ui.dp(42)));
    View line = new View(a);
    line.setBackground(ui.shape(on ? Ui.TEAL : 0, 0, 2));
    t.addView(line, new LinearLayout.LayoutParams(-1, ui.dp(3)));
    t.setSelected(on);
    t.setOnClickListener(v -> {
      if (on) return;
      a.stack.clear();
      if (of.equals("assistants")) a.stack.push("home"); // Back leads to the recordings.
      a.show(of);
    });
    tabs.addView(t, new LinearLayout.LayoutParams(0, -2, 1));
  }

  /** Below both: Start, or the way to the recording going on. */
  void bottom(LinearLayout root) {
    LinearLayout bar = ui.vertical();
    bar.setPadding(ui.dp(20), ui.dp(10), ui.dp(20), ui.dp(12));
    start = startButton();
    bar.addView(start, new LinearLayout.LayoutParams(-1, ui.dp(58)));
    root.addView(ui.divider());
    root.addView(bar);
    status();
  }

  private Button startButton() {
    Button b = ui.button(tr("Start"), Ui.Kind.PRIMARY, v -> a.startRecording(Chat.NOBODY));
    b.setTextSize(17);
    return b;
  }

  /** The button as it is right now. */
  void status() {
    if (start == null) return;
    ChatHub.Recording r = ChatHub.get(a).now;
    String label = r == null ? tr("Start") : "●  " + ChatRow.clock(r.before + r.ms()) + "   " + tr("%1$s. Open it", ChatHub.get(a).kindNow());
    if (label.contentEquals(start.getText())) return;
    start.setText(label);
    start.setBackground(ui.shape(r == null ? Ui.TEAL : Ui.REC, 0, 16));
  }

  void forget() {
    list = null;
    head = null;
    start = null;
    search = null;
    month.forget();
  }

  /** What the recordings cost, once all are read. */
  void show(Spending read, String wrong, boolean before) {
    month.show(read, wrong, before);
  }

  // ------------------------------------------------------------------ recordings

  /** All recordings can be thousands: only the rows on screen are made. */
  ListView recordings(LinearLayout content) {
    ListView l = new ListView(a);
    l.setDivider(null);
    l.setSelector(new android.graphics.drawable.ColorDrawable(0));
    l.setPadding(ui.dp(20), 0, ui.dp(20), ui.dp(20));
    l.setClipToPadding(false);
    l.setScrollBarStyle(View.SCROLLBARS_OUTSIDE_OVERLAY);
    content.setPadding(0, 0, 0, 0);
    l.addHeaderView(content, null, false);
    head = content;
    list = l;
    l.setAdapter(new Rows());
    return l;
  }

  /** Above the list: what stands in the way, what the month cost, then the search. */
  void home(LinearLayout c) {
    a.updateBanner();
    a.needsLink();
    String page = null, text = "";
    if (Cloud.on() && !Cloud.signedIn()) {
      page = "cloud";
      text = tr("Sign in to the cloud to use the app");
    } else if (!ChatHub.get(a).blocked().isEmpty()) {
      page = Cloud.on() ? "cloud" : "access";
      text = ChatHub.get(a).blocked();
    } else if (!a.microphone()) {
      page = "setup";
      text = tr("The app may not use the microphone yet: allow it");
    } else if (Cloud.on() && Cloud.low) {
      page = "cloud";
      text = CloudPages.line();
    }
    if (page != null) {
      String to = page;
      LinearLayout warn = ui.add(c, ui.card(Ui.WARN_SOFT, 0), 14);
      warn.addView(ui.strong(text + "  ›", 15));
      warn.setOnClickListener(v -> a.open(to));
    }
    month.add(c);
    if (!notes.isEmpty() || !query.isEmpty()) searchField(c);
    render();
    a.loadNotes();
    a.askNotifications();
  }

  private void searchField(LinearLayout c) {
    search = ui.input(query, tr("Search"), false);
    search.setBackground(ui.shape(Ui.PANEL, 0, 14));
    search.addTextChangedListener(MainActivity.after(s -> {
      query = s;
      render();
    }));
    ui.add(c, search, 12);
  }

  /** The recordings read so far. */
  void show(List<NoteList.Note> read) {
    notes = read;
    loaded = true;
    if (list == null) return;
    if (search == null && !read.isEmpty() && head instanceof LinearLayout c) searchField(c);
    render();
  }

  private record Day(String text) {}

  /** A message of an opened call, listed under it. */
  private record Turn(NoteList.Note note) {}

  private List<Object> items = new ArrayList<>();

  private void render() {
    if (list == null) return;
    List<NoteList.Note> shown = new ArrayList<>();
    for (NoteList.Note n : NoteList.search(notes, query)) if (!n.shown().json.optString("status").equals("recording")) shown.add(n);
    List<Object> out = new ArrayList<>();
    if (shown.isEmpty() && loaded) out.add(query.isBlank() ? tr("Nothing recorded yet.\n\nTap Start and talk: what you say is written down. You can also give it to an assistant, which writes the text you need from it, or does something for you.") : tr("Nothing matches."));
    long from = Long.MAX_VALUE;
    for (Object item : NoteList.withCalls(shown)) {
      long at = item instanceof NoteList.Call c ? c.latest() : ((NoteList.Note) item).created();
      if (at < from) {
        from = MainActivity.dayStart(at);
        out.add(new Day(MainActivity.dayLabel(at)));
      }
      out.add(item);
      if (item instanceof NoteList.Call c && openCalls.contains(c.id()))
        for (int i = c.turns().size() - 1; i >= 0; i--) out.add(new Turn(c.turns().get(i)));
    }
    items = out;
    ((BaseAdapter) ((HeaderViewListAdapter) list.getAdapter()).getWrappedAdapter()).notifyDataSetChanged();
  }

  private final class Rows extends BaseAdapter {
    public int getCount() {
      return items.size();
    }

    public Object getItem(int i) {
      return items.get(i);
    }

    public long getItemId(int i) {
      return i;
    }

    public int getViewTypeCount() {
      return 2;
    }

    public int getItemViewType(int i) {
      return items.get(i) instanceof Day || items.get(i) instanceof String ? 1 : 0;
    }

    public boolean isEnabled(int i) {
      return false;
    }

    public View getView(int i, View old, ViewGroup parent) {
      Object item = items.get(i);
      if (item instanceof Day || item instanceof String) {
        LinearLayout box = old == null ? ui.vertical() : (LinearLayout) old;
        box.removeAllViews();
        if (item instanceof Day d) ui.add(box, ui.label(d.text()), 18);
        else ui.add(box, ui.text((String) item, 15, Ui.MUTED), 22);
        return box;
      }
      Row row = old == null ? new Row() : (Row) old.getTag();
      if (item instanceof NoteList.Call c) row.call(c);
      else if (item instanceof Turn t) row.note(t.note(), true);
      else row.note((NoteList.Note) item, false);
      return row.view;
    }
  }

  private final class Row {
    final LinearLayout view = ui.vertical(), line = ui.horizontal(), words = ui.vertical();
    final TextView text = ui.text("", 15.5f, Ui.INK), under = ui.text("", 13, Ui.MUTED), cost = ui.text("", 13, Ui.MUTED);
    final LinearLayout robots = ui.horizontal();

    Row() {
      text.setMaxLines(2);
      text.setEllipsize(TextUtils.TruncateAt.END);
      under.setSingleLine(true);
      under.setEllipsize(TextUtils.TruncateAt.END);
      words.addView(text);
      cost.setSingleLine(true);
      LinearLayout second = ui.horizontal();
      second.addView(under, new LinearLayout.LayoutParams(0, -2, 1));
      LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(-2, -2);
      l.leftMargin = ui.dp(10);
      second.addView(cost, l);
      ui.add(words, second, 3);
      line.setGravity(Gravity.CENTER_VERTICAL);
      line.setPadding(0, ui.dp(11), 0, ui.dp(12));
      line.addView(words, new LinearLayout.LayoutParams(0, -2, 1));
      line.addView(robots);
      view.addView(line);
      view.addView(ui.divider());
      view.setTag(this);
    }

    void note(NoteList.Note n, boolean turn) {
      HistoryEntry e = n.shown();
      line.setPadding(turn ? ui.dp(18) : 0, ui.dp(11), 0, ui.dp(12));
      String said = short_(e.json.has("received") ? e.json.optString("received") : e.text());
      text.setText(said.isEmpty() ? tr("No text yet") : said);
      String state = state(n);
      boolean bad = state.startsWith("!");
      String when = (turn ? "" : kind(e) + " · ") + DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(n.created())) + (e.duration() > 0 ? " · " + ChatRow.clock(Math.round(e.duration() * 1000)) : "");
      under.setText(state.isEmpty() ? when : when + " · " + (bad ? state.substring(1) : state));
      under.setTextColor(bad ? Ui.WARN : Ui.MUTED);
      lines(state.isEmpty() ? 1 : 2); // What went wrong is never cut off for the cost beside it.
      cost.setText(state.equals(tr("Writing it down…")) ? "" : MonthCard.price(n.versions())); // Until then it isn't known.
      robots(e);
      view.setOnClickListener(v -> a.startActivity(ChatActivity.open(a, n.id())));
    }

    private void lines(int n) {
      under.setSingleLine(n == 1);
      under.setMaxLines(n);
      under.setEllipsize(TextUtils.TruncateAt.END);
    }

    /** What it is, by what is in it; notes of earlier versions by whom they were for. */
    private String kind(HistoryEntry e) {
      Chat c = ChatHub.kept(e);
      return ChatHub.kind(c != null ? c.kind() : NoteFlow.meantForAssistant(e.json) || NoteFlow.sent(e.json) || e.json.has("received") || e.json.has("processed") ? Chat.Kind.CHAT : Chat.Kind.DICTATION);
    }

    /** The assistants it was given to. */
    private void robots(HistoryEntry e) {
      robots.removeAllViews();
      Set<Integer> with = new java.util.TreeSet<>();
      Chat c = ChatHub.kept(e);
      boolean fresh = false;
      if (c != null)
        for (Chat.Item i : c.items) {
          if (i.who == Chat.Who.ASSISTANT && i.number != Chat.YOU) with.add(i.number);
          else if (i.handedTo != Chat.NOBODY) with.add(i.handedTo);
          fresh |= i.fresh;
        }
      else {
        if (e.json.has("processed")) with.add(Chat.BUILT_IN);
        if (NoteFlow.meantForAssistant(e.json) || NoteFlow.sent(e.json) || e.json.has("received")) with.add(NoteFlow.assistant(e.json));
      }
      ChatLook look = ChatLook.app();
      for (int w : with) {
        ImageView v = new ImageView(a);
        v.setImageDrawable(Robots.drawable(a, w, look.over(Robots.color(a, w))));
        v.setContentDescription(ChatHub.get(a).name(w));
        LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ui.dp(22), ui.dp(22));
        l.leftMargin = ui.dp(8);
        robots.addView(v, l);
      }
      if (!fresh) return;
      View dot = new View(a);
      GradientDrawable d = new GradientDrawable();
      d.setShape(GradientDrawable.OVAL);
      d.setColor(Ui.TEAL);
      dot.setBackground(d);
      dot.setContentDescription(tr("New answer"));
      LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ui.dp(9), ui.dp(9));
      l.leftMargin = ui.dp(8);
      robots.addView(dot, l);
    }

    void call(NoteList.Call c) {
      line.setPadding(0, ui.dp(11), 0, ui.dp(12));
      robots.removeAllViews();
      int n = c.turns().size();
      text.setText((openCalls.contains(c.id()) ? "▾  " : "▸  ") + tr("Call") + " · " + (n == 1 ? tr("1 message") : tr("%1$d messages", n)));
      List<HistoryEntry> all = new ArrayList<>();
      for (NoteList.Note t : c.turns()) all.addAll(t.versions());
      cost.setText(MonthCard.price(all));
      lines(1);
      under.setTextColor(Ui.MUTED);
      under.setText(DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date(c.created())) + " · " + short_(c.turns().get(n - 1).shown().text()));
      view.setOnClickListener(v -> {
        if (!openCalls.remove(c.id())) openCalls.add(c.id());
        render();
      });
    }
  }

  /** Two lines show; laying out all of a long text would make scrolling stutter. */
  private static String short_(String s) {
    String t = s.substring(0, Math.min(s.length(), 600)).replaceAll("\\s+", " ").trim();
    return t.length() > 300 ? t.substring(0, Character.isHighSurrogate(t.charAt(299)) ? 299 : 300) : t;
  }

  /** What isn't as it should be with a recording ("!…"), or is still going on; "" nothing to say. */
  private String state(NoteList.Note n) {
    HistoryEntry e = n.shown();
    for (HistoryEntry v : n.versions()) if (v.id().equals(v.recordingId())) e = v;
    if (DictationService.transcribing(e.id()) || e.json.optString("status").equals("pending")) return tr("Writing it down…");
    if (e.json.optString("status").equals("needs attention")) return "!" + tr("Not written down yet");
    ChatHub.Recording r = ChatHub.get(a).now;
    if (e.json.optString("status").equals("recording") && (r == null || !r.id.equals(e.id()))) return "!" + tr("Not saved");
    if (e.json.optString("status").equals("no speech")) return tr("No speech recognized");
    if (ScreenVideo.waiting(a, e.id()) != null) return "!" + tr("Screen recording not sent");
    Chat c = ChatHub.kept(e);
    if (c != null) {
      boolean failed = false, sending = false, gap = false;
      for (Chat.Item i : c.items) {
        failed |= i.sent == Chat.Sent.FAILED;
        sending |= i.sent == Chat.Sent.SENDING;
        gap |= i.who == Chat.Who.GAP;
      }
      return failed ? "!" + tr("Not sent or not answered") : gap ? "!" + tr("Part of it isn't written down") : sending ? tr("On its way") : "";
    }
    NoteFlow.Status st = a.noteStatus(e);
    return st.problem() ? "!" + st.line() : "";
  }

  // ------------------------------------------------------------------ assistants

  void assistants(LinearLayout c) {
    for (int as : new int[] {Chat.BUILT_IN, 0, 1}) {
      boolean there = as == Chat.BUILT_IN || Link.ready(a, as) || Assistants.needsLink(a, as);
      if (!there) continue;
      String line =
          as == Chat.BUILT_IN
              ? (OpenRouter.ready(a) || Anthropic.hasKey(a) ? tr("Turns what you said into the text you need, or answers a question") : tr("Needs an OpenRouter key or the cloud"))
              : Link.ready(a, as) ? Link.line(a, as) : tr("Needs a new link");
      assistant(c, as, ChatHub.get(a).name(as), line, v -> {
        if (as == Chat.BUILT_IN) a.open("builtin");
        else a.openConnection(as);
      });
    }
    int free = !Link.ready(a, 0) && !Assistants.needsLink(a, 0) ? 0 : !Link.ready(a, 1) && !Assistants.needsLink(a, 1) ? 1 : -1;
    if (free >= 0) ui.add(c, ui.button("+  " + tr("Connect an assistant"), Ui.Kind.OUTLINE, v -> a.openConnection(free)), 16);
    ui.add(c, ui.text(tr("While you record, tap an assistant: it gets what you say when you tap Send or Stop. Without one, it's only written down."), 14, Ui.MUTED), 18);
  }

  private void assistant(LinearLayout c, int as, String name, String line, View.OnClickListener click) {
    LinearLayout card = ui.add(c, ui.card(Ui.BG, Ui.LINE), 14);
    LinearLayout row = ui.horizontal();
    row.setGravity(Gravity.CENTER_VERTICAL);
    row.addView(face(as, 52), new LinearLayout.LayoutParams(ui.dp(52), ui.dp(52)));
    LinearLayout words = ui.vertical();
    words.addView(ui.strong(name, 17));
    ui.add(words, ui.text(line, 13.5f, Ui.MUTED), 2);
    LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(0, -2, 1);
    l.leftMargin = ui.dp(14);
    row.addView(words, l);
    row.addView(ui.text("›", 22, Ui.MUTED));
    card.addView(row);
    card.setOnClickListener(click);
  }

  private ImageView face(int as, int size) {
    return face(Robots.image(a, as), Robots.COLORS[Math.max(0, colorOf(as))], size);
  }

  private int colorOf(int as) {
    int color = Robots.color(a, as);
    for (int i = 0; i < Robots.COLORS.length; i++) if (Robots.COLORS[i] == color) return i;
    return 0;
  }

  private ImageView face(int image, int color, int size) {
    ChatLook look = ChatLook.app();
    ImageView v = new ImageView(a);
    android.graphics.drawable.Drawable d = a.getDrawable(Robots.IMAGES[image]).mutate();
    d.setTint(look.over(color));
    v.setImageDrawable(d);
    v.setPadding(ui.dp(size / 5f), ui.dp(size / 5f), ui.dp(size / 5f), ui.dp(size / 5f));
    v.setBackground(ui.shape(look.bubble(color), 0, size / 3.4f));
    return v;
  }

  /** How it looks: an image and a colour. */
  void robot(LinearLayout c, int as) {
    int image = Robots.image(a, as), color = colorOf(as);
    ui.add(c, ui.strong(tr("How it looks"), 15), 20);
    LinearLayout images = ui.horizontal(), colors = ui.horizontal();
    for (int i = 0; i < Robots.IMAGES.length; i++) {
      int of = i;
      ImageView v = face(i, Robots.COLORS[color], 46);
      v.setAlpha(i == image ? 1f : 0.45f);
      if (i == image) v.setBackground(ui.shape(ChatLook.app().bubble(Robots.COLORS[color]), ChatLook.app().over(Robots.COLORS[color]), 14));
      v.setContentDescription(tr("Robot %1$d", i + 1));
      v.setOnClickListener(x -> pick(as, of, color));
      place(images, v, 46, i);
    }
    for (int i = 0; i < Robots.COLORS.length; i++) {
      int of = i;
      View v = new View(a);
      v.setBackground(ui.shape(Robots.COLORS[i], i == color ? Ui.INK : 0, 15));
      v.setContentDescription(tr("Colour %1$d", i + 1));
      v.setOnClickListener(x -> pick(as, image, of));
      place(colors, v, 30, i);
    }
    ui.add(c, images, 10);
    ui.add(c, colors, 12);
  }

  private void place(LinearLayout row, View v, int size, int i) {
    LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ui.dp(size), ui.dp(size));
    l.leftMargin = i == 0 ? 0 : ui.dp(9);
    row.addView(v, l);
  }

  private void pick(int as, int image, int color) {
    Robots.set(a, as, image, color);
    a.show(a.page);
  }

  /** The app's own assistant: how it looks, and what it knows and uses. */
  void builtIn(LinearLayout c) {
    a.heading(tr("Assistants"), tr("Built-in assistant"), tr("Works out what your text is for and improves it towards that: a message, an email, a list. Or say what you want, while you talk or afterwards: a reply, a summary, an answer."));
    robot(c, Chat.BUILT_IN);
    LinearLayout rows = ui.add(c, ui.card(Ui.BG, Ui.LINE), 22);
    rows.setPadding(0, 0, 0, 0);
    a.builtInRows(rows);
  }

  // ------------------------------------------------------------------ the first start

  void welcome(LinearLayout c) {
    LinearLayout art = ui.vertical();
    art.setGravity(Gravity.CENTER_VERTICAL);
    art.setPadding(ui.dp(16), ui.dp(20), ui.dp(16), ui.dp(20));
    art.setBackground(ui.shape(Ui.PANEL, 0, 28));
    art.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
    ChatLook look = ChatLook.app();
    bubble(art, tr("Dear Mr. Weber, uh, the tap in the kitchen, no actually the one in the bathroom, has been dripping since Monday. Make that a polite email."), look.me(), Gravity.END, -1);
    bubble(art, tr("Dear Mr. Weber,\n\nThe bathroom tap has been dripping since Monday. Could someone take a look at it?"), look.bubble(Robots.COLORS[0]), Gravity.START, Chat.BUILT_IN);
    c.addView(art, new LinearLayout.LayoutParams(-1, -2));
    ui.add(c, ui.title(tr("Talk. It's written down."), 32), 26);
    ui.add(c, ui.text(tr("In any app: start, talk, stop, and put the text where you type.\n\nOr talk with an assistant: what you say goes to it, and its answer appears in the chat. Switch on a language, and what others say is translated."), 16, Ui.MUTED), 12);
    a.spacer();
    ui.add(c, ui.button(tr("Get started"), Ui.Kind.PRIMARY, v -> a.open("access1")), 24);
  }

  private void bubble(LinearLayout box, String text, int color, int side, int robot) {
    LinearLayout row = ui.horizontal();
    row.setGravity(side | Gravity.TOP);
    if (side == Gravity.START) {
      LinearLayout.LayoutParams l = new LinearLayout.LayoutParams(ui.dp(32), ui.dp(32));
      l.rightMargin = ui.dp(8);
      row.addView(face(robot, 32), l);
    }
    TextView t = ui.text(text, 14.5f, Ui.INK);
    t.setBackground(ui.shape(color, 0, 16));
    t.setPadding(ui.dp(13), ui.dp(10), ui.dp(13), ui.dp(10));
    t.setMaxWidth(ui.dp(250));
    row.addView(t);
    ui.add(box, row, box.getChildCount() == 0 ? 0 : 10);
  }

  /** The first recording. */
  void tryIt(LinearLayout c) {
    a.steps(true);
    boolean done = !notes.isEmpty();
    a.heading(null, tr("Try it"), done ? tr("That's it. It's in the history; you can copy it, change it, or go on talking.") : tr("Tap Start, say a sentence, tap Stop."));
    start = startButton();
    ui.add(c, start, 22);
    start.getLayoutParams().height = ui.dp(58);
    if (done) {
      LinearLayout last = ui.add(c, ui.card(Ui.PANEL, 0), 18);
      String text = short_(notes.get(0).shown().text());
      last.addView(ui.text(text.isEmpty() ? tr("Writing it down…") : text, 15, Ui.INK));
      last.setOnClickListener(v -> a.startActivity(ChatActivity.open(a, notes.get(0).id())));
      a.continueButton(tr("Continue"));
    }
    if (!loaded || !done) a.loadNotes();
  }

  boolean tried() {
    return !notes.isEmpty();
  }

  /** From any app: the tile, the window, Insert. */
  void overApps(LinearLayout c) {
    a.steps(true);
    a.heading(null, tr("Use it in any app"), tr("All three are optional, and are in Settings later."));
    a.tileCard(tr("1 · Start from anywhere"));
    a.overlayCard(tr("2 · A small window over other apps"));
    a.accessCard(tr("3 · Insert where you type"));
    a.continueButton(tr("Continue"));
  }

}
