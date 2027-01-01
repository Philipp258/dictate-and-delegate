package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.WindowInsets;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.TextView;
import android.widget.Toast;
import java.text.DateFormat;
import java.util.Date;

/**
 * A chat full screen: the one being recorded, or a kept one. The same bubbles and the same row of
 * buttons as the window over other apps; the details of a recording (versions, sound, costs, log)
 * are behind the menu.
 */
public final class ChatActivity extends Activity implements ChatRow.Host {
  private static final String CHAT = "chat";

  /** The chat in front, "" none. */
  private static volatile String front = "";

  static boolean front(String id) {
    return !id.isEmpty() && id.equals(front);
  }

  /** id "": the one being recorded. */
  static Intent open(Context c, String id) {
    return new Intent(c, ChatActivity.class).putExtra(CHAT, id).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
  }

  private Ui ui;
  private ChatHub hub;
  private ChatRow row;
  private ScreenLine screen;
  private ChatPlaces places;
  private TextView title, under, problem, empty;
  private LinearLayout bar;
  private String id = "";
  private int waited;
  private final Handler main = new Handler(Looper.getMainLooper());
  private final Runnable changed = this::render;
  private final Runnable tick = this::render;

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    Ui.theme(this);
    I18n.init(this);
    ui = new Ui(this);
    hub = ChatHub.get(this);
    ChatLook look = ChatLook.app();
    LinearLayout root = ui.vertical();
    root.setBackgroundColor(Ui.BG);
    LinearLayout head = ui.horizontal();
    head.setPadding(ui.dp(4), ui.dp(4), ui.dp(4), ui.dp(4));
    head.addView(icon(R.drawable.i_back, tr("Back"), v -> finish()));
    LinearLayout names = ui.vertical();
    title = ui.strong("", 17);
    title.setSingleLine(true);
    title.setEllipsize(TextUtils.TruncateAt.END);
    names.addView(title);
    under = ui.text("", 12.5f, Ui.MUTED);
    under.setSingleLine(true);
    under.setEllipsize(TextUtils.TruncateAt.END);
    names.addView(under);
    head.addView(names, new LinearLayout.LayoutParams(0, -2, 1));
    head.addView(icon(R.drawable.i_menu, tr("More"), this::menu));
    root.addView(head, new LinearLayout.LayoutParams(-1, ui.dp(58)));
    problem = ui.text("", 14, Ui.WARN);
    problem.setBackgroundColor(Ui.WARN_SOFT);
    problem.setPadding(ui.dp(16), ui.dp(9), ui.dp(16), ui.dp(9));
    root.addView(problem);
    empty = ui.text("", 15, Ui.MUTED);
    empty.setPadding(ui.dp(20), ui.dp(20), ui.dp(20), 0);
    root.addView(empty);
    places = new ChatPlaces(this, look, false, new ChatPlaces.Actions() {
      public void bubble(Chat.Item i, View v) {
        onBubble(i, v);
      }

      public void again(Chat.Item i) {
        ChatPanel.again(hub, id, i);
      }

      public void copy(Chat.Item i, String text) {
        copied(i, text);
      }

      public void sheet() {}
    });
    places.size(16);
    places.setPadding(ui.dp(12), 0, ui.dp(12), 0);
    root.addView(places, new LinearLayout.LayoutParams(-1, 0, 1));
    bar = ui.vertical();
    bar.setBackgroundColor(Ui.SOFT_BG);
    bar.setPadding(ui.dp(8), ui.dp(9), ui.dp(8), ui.dp(9));
    screen = new ScreenLine(this, look);
    LinearLayout.LayoutParams line = new LinearLayout.LayoutParams(-1, ui.dp(ScreenLine.HIGH + 4));
    line.bottomMargin = ui.dp(6);
    bar.addView(screen, line);
    row = new ChatRow(this, look, this);
    bar.addView(row, new LinearLayout.LayoutParams(-1, ui.dp(42)));
    root.addView(bar);
    setContentView(root);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          Insets i = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
          root.setPadding(i.left, i.top, i.right, 0);
          bar.setPadding(ui.dp(8), ui.dp(9), ui.dp(8), ui.dp(9) + i.bottom);
          return WindowInsets.CONSUMED;
        });
    take(getIntent());
  }

  private ImageView icon(int image, String description, View.OnClickListener click) {
    ImageView v = new ImageView(this);
    v.setImageResource(image);
    v.setColorFilter(Ui.INK);
    v.setPadding(ui.dp(13), ui.dp(13), ui.dp(13), ui.dp(13));
    v.setContentDescription(description);
    v.setTooltipText(description);
    v.setOnClickListener(click);
    v.setLayoutParams(new LinearLayout.LayoutParams(ui.dp(50), ui.dp(50)));
    return v;
  }

  @Override
  protected void onNewIntent(Intent intent) {
    super.onNewIntent(intent);
    take(intent);
    render();
  }

  private void take(Intent intent) {
    if (!front.isEmpty() && front.equals(id)) front = "";
    String asked = intent.getStringExtra(CHAT);
    id = asked == null ? "" : asked;
    waited = 0;
    if (!id.isEmpty()) places.newest();
    places.toEnd();
  }

  @Override
  protected void onResume() {
    super.onResume();
    hub.listen(changed);
    hub.opened();
    render();
  }

  @Override
  protected void onPause() {
    super.onPause();
    hub.unlisten(changed);
    main.removeCallbacks(tick);
    hub.seenNow.remove(id);
    if (front.equals(id)) front = "";
    hub.changed(); // The window takes over.
  }

  private void render() {
    if (id.isEmpty() && hub.now != null) id = hub.now.id; // The one that was just started.
    ChatHub.Shown s = id.isEmpty() ? null : hub.of(id);
    main.removeCallbacks(tick);
    if (s == null) {
      title.setText("");
      under.setText("");
      problem.setVisibility(View.GONE);
      places.setVisibility(View.GONE);
      empty.setVisibility(View.VISIBLE);
      empty.setText(id.isEmpty() ? tr("Starting…") : tr("This was deleted."));
      if (!id.isEmpty()) return;
      if (++waited > 12) finish(); // It didn't begin; why was said.
      else main.postDelayed(tick, 300);
      return;
    }
    boolean was = front.equals(id);
    front = id;
    hub.seenNow.add(id);
    if (!was) hub.changed();
    title.setText(s.live() ? hub.kind(s) : title(s.chat(), s.entry()));
    String how = ChatRow.how(hub, s);
    if (how.isEmpty()) how = ChatRow.translating(s);
    under.setText(s.live() ? how.isEmpty() ? tr("Written down by %1$s", s.writer()) : how : hub.kind(s) + " · " + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(s.entry().created())) + (s.recordedMs() > 0 ? " · " + ChatRow.clock(s.recordedMs()) : ""));
    String wrong = s.problem().isEmpty() ? s.instead() : s.problem();
    if (s.writing()) wrong = s.waits().isEmpty() ? "" : tr("Trying again: %1$s", s.waits());
    problem.setText(s.again() ? wrong + " " + tr("Tap to try again.") : wrong);
    problem.setVisibility(wrong.isEmpty() ? View.GONE : View.VISIBLE);
    problem.setOnClickListener(!s.again() ? null : v -> {
      if (s.live()) hub.now.session.again();
      else hub.finalAgain(id);
    });
    empty.setVisibility(View.GONE);
    places.setVisibility(View.VISIBLE);
    places.show(s, false, null, s.live() ? tr("Say something. It's written down here.\n\nTap a robot to have it do something with what you say: it gets it when you tap Send or Stop.") : ChatPanel.hint(s));
    places.seen(s);
    screen.show(s);
    row.show(s);
    if (s.live()) main.postDelayed(tick, 1000);
  }

  /** The first words; what a list shows too. */
  static String title(Chat c, HistoryEntry e) {
    if (e != null && !e.json.optString("received").isEmpty()) return e.json.optString("received");
    for (Chat.Item i : c.items)
      if (!i.text.isBlank()) {
        String t = i.text.replaceAll("\\s+", " ").trim();
        return t.length() > 60 ? t.substring(0, 60) + "…" : t;
      }
    return ChatHub.kind(c.kind());
  }

  // ------------------------------------------------------------------ the row

  @Override
  public boolean over() {
    return false;
  }

  @Override
  public boolean expanded() {
    return true;
  }

  @Override
  public void expand() {}

  @Override
  public boolean bar() {
    return false;
  }

  @Override
  public void bar(boolean want) {}

  @Override
  public ChatPlaces.Line state(ChatHub.Shown s) {
    return null;
  }

  @Override
  public void choose(int assistant) {
    hub.choose(assistant);
  }

  @Override
  public void close() {}

  @Override
  public boolean text() {
    return places.text();
  }

  @Override
  public void insert() {}

  @Override
  public boolean inserting() {
    return false;
  }

  @Override
  public void copy() {
    ChatHub.Shown s = hub.of(id);
    if (s == null) return;
    Chat.Item i = places.shown(s);
    copied(i, ChatPanel.text(hub, s, i));
  }

  private void copied(Chat.Item i, String text) {
    DictationService.copy(this, text);
    hub.took(i);
    Toast.makeText(this, tr("Copied"), Toast.LENGTH_SHORT).show();
  }

  /** What stands on the sheet, changed by hand: another version, what was there stays. */
  void change() {
    ChatHub.Shown s = hub.of(id);
    if (s == null) return;
    Chat.Item shown = places.shown(s);
    ask(tr("Change the text"), ChatPanel.text(hub, s, shown), t -> {
      hub.text(id, Chat.YOU, "", t, shown == null ? 0 : shown.id);
      if (shown == null || shown.number != Chat.YOU) places.toText();
    });
  }

  @Override
  public void screenshot() {} // Only the window over other apps has the button.

  @Override
  public void screen(boolean on) {
    ChatService.screen(this, on);
  }

  @Override
  public void attach() {
    startActivity(new Intent(this, AttachActivity.class));
  }

  @Override
  public void more() {
    ChatHub.Shown s = hub.of(id);
    if (s == null) return;
    if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
      requestPermissions(new String[] {android.Manifest.permission.RECORD_AUDIO}, 1);
      return;
    }
    try {
      ChatService.start(this, ChatRow.with(s.chat()), id);
      places.toEnd();
    } catch (RuntimeException ex) {
      Toast.makeText(this, tr("Android didn't let the recording start: %1$s", String.valueOf(ex.getMessage())), Toast.LENGTH_LONG).show();
    }
  }

  @Override
  public void phoneSound(boolean on) {
    ChatService.phoneSound(this, on);
  }

  // ------------------------------------------------------------------ a bubble, the menu

  private void onBubble(Chat.Item i, View at) {
    ChatHub.Shown s = hub.of(id);
    if (s == null) return;
    PopupMenu m = new PopupMenu(this, at, i.who == Chat.Who.ME ? Gravity.END : Gravity.START);
    m.getMenu().add(0, 1, 0, tr("Copy"));
    if (!s.live() && !s.writing()) m.getMenu().add(0, 2, 1, tr("Edit"));
    if (i.who == Chat.Who.ASSISTANT && !i.open && !s.live()) m.getMenu().add(0, 3, 2, tr("Use as the text"));
    m.setOnMenuItemClickListener(
        x -> {
          if (x.getItemId() == 3) {
            hub.text(id, i.number, "", i.text, 0);
            places.toText();
          } else if (x.getItemId() == 1) {
            copied(i, i.text + (i.tr.isEmpty() ? "" : "\n" + i.tr));
          } else edit(i);
          return true;
        });
    m.show();
  }

  private void edit(Chat.Item i) {
    ask(tr("Edit"), i.text, t -> hub.edit(id, i.id, t));
  }

  private void ask(String title, String text, java.util.function.Consumer<String> then) {
    EditText t = ui.input(text, "", true);
    LinearLayout box = ui.vertical();
    box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0);
    box.addView(t);
    new AlertDialog.Builder(this)
        .setTitle(title)
        .setView(box)
        .setPositiveButton(tr("Save"), (d, w) -> {
          String now = t.getText().toString().trim();
          if (!now.isEmpty()) then.accept(now);
        })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }

  private void menu(View at) {
    ChatHub.Shown s = id.isEmpty() ? null : hub.of(id);
    if (s == null) return;
    PopupMenu m = new PopupMenu(this, at, Gravity.END);
    m.getMenu().add(0, 1, 0, tr("Share the text"));
    if (!s.live()) {
      int with = ChatRow.with(s.chat());
      if (with >= 0 && !Link.open(this, with).isEmpty()) m.getMenu().add(0, 2, 1, tr("Open %1$s's page", hub.name(with)));
      if (OldTranscripts.page(this, s.entry()) != null) m.getMenu().add(0, 5, 1, tr("The meeting's page"));
      if (SoundFile.kept(this, s.entry().recordingId())) m.getMenu().add(0, 6, 0, tr("Share the sound"));
      m.getMenu().add(0, 3, 2, tr("Sound, costs and log"));
      m.getMenu().add(0, 4, 3, tr("Delete"));
    }
    m.setOnMenuItemClickListener(
        x -> {
          switch (x.getItemId()) {
            case 1 -> startActivity(Intent.createChooser(new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, s.chat().text(hub::name)), null));
            case 2 -> page(ChatRow.with(s.chat()));
            case 3 -> startActivity(new Intent(this, MainActivity.class).putExtra("open", "details").putExtra("note", s.entry().recordingId()).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP));
            case 6 -> SoundFile.choose(this, id, () -> {});
            case 5 -> startActivity(new Intent(this, PageActivity.class).putExtra(PageActivity.NOTE, id));
            default -> delete();
          }
          return true;
        });
    m.show();
  }

  private void page(int assistant) {
    try {
      startActivity(Link.view(Link.open(this, assistant)));
    } catch (RuntimeException ex) {
      Toast.makeText(this, tr("No app opens web pages here."), Toast.LENGTH_LONG).show();
    }
  }

  private String title(String id) {
    ChatHub.Shown s = hub.of(id);
    return switch (s == null ? Chat.Kind.DICTATION : s.chat().kind()) {
      case DICTATION -> tr("Delete this dictation?");
      case CHAT -> tr("Delete this chat?");
      case CONVERSATION -> tr("Delete this conversation?");
    };
  }

  private void delete() {
    new AlertDialog.Builder(this)
        .setTitle(title(id))
        .setMessage(tr("Its text and its sound are deleted from this phone."))
        .setPositiveButton(
            tr("Delete"),
            (d, w) -> {
              try {
                hub.delete(id);
                finish();
              } catch (Exception ex) {
                Toast.makeText(this, DictationService.friendly(ex), Toast.LENGTH_LONG).show();
              }
            })
        .setNegativeButton(tr("Cancel"), null)
        .show();
  }
}
