package app.driftdictation;

import static app.driftdictation.FakeLink.until;
import static org.junit.Assert.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** What a review of the link broke once: a slow line, a disk that is full, hangs or lost its last file, odd orders. */
public class LinkBreakTest {
  private FakeLink server;
  private final List<String> heard = new CopyOnWriteArrayList<>();
  private final List<LinkClient> clients = new ArrayList<>();
  private volatile String disk = "";
  private volatile boolean noKeeping;
  private final List<Boolean> hard = new CopyOnWriteArrayList<>();
  private final List<String> saves = new CopyOnWriteArrayList<>();
  private volatile CountDownLatch hang;

  @Before
  public void start() throws Exception {
    LinkClient.AGAIN_MS = new long[] {0, 20, 40, 40, 40};
    LinkClient.ANSWER_MS = new long[] {1_000, 2_000, 4_000};
    LinkClient.GONE_MS = 60;
    LinkClient.FRESH_MS = 60_000;
    server = new FakeLink();
  }

  @After
  public void stop() throws Exception {
    if (hang != null) hang.countDown();
    for (LinkClient c : clients) c.stop();
    server.close();
    LinkClient.AGAIN_MS = new long[] {0, 1_000, 2_000, 5_000, 10_000};
    LinkClient.ANSWER_MS = new long[] {5_000, 10_000, 20_000};
    LinkClient.GONE_MS = 2_000;
    LinkClient.FRESH_MS = 15 * 60_000;
    LinkClient.AWAIT_MS = 10 * 60_000;
    LinkClient.KEEP_AGAIN_MS = 60_000;
  }

  private LinkClient client() throws IOException {
    LinkClient c =
        new LinkClient(LinkClient.Address.parse(server.link()), "android", "4.0.0", "Test phone",
            new LinkClient.Disk() {
              public String load() { return disk; }
              public void save(String state, boolean h) throws IOException {
                CountDownLatch l = hang;
                if (l != null) try { l.await(); } catch (InterruptedException ex) { throw new IOException(ex); }
                hard.add(h);
                saves.add(state);
                disk = state;
              }
            },
            new LinkClient.Listener() {
              public void meeting(String id, String why) {}

              public void page(String meeting, String html, String open) {}

              public boolean key(String k) { return true; }
              public void welcome(String name, String open, List<String> accepts) { heard.add("welcome"); }
              public void connection(boolean up, String why) { heard.add(up ? "back" : "gone " + why); }
              public void say(long n, String to, String call, String text, long at, boolean late) { heard.add((late ? "late " : "") + "say " + text); }
              public boolean insert(long n, String to, String title, String text, long at) {
                if (noKeeping) { heard.add("insert failed"); return false; }
                heard.add("insert " + text);
                return true;
              }
              public void done(String to) { heard.add("done " + to); }
              public void failed(String to, String why, boolean again) { heard.add("failed " + to); }
              public void state(String to, String what, String why) {}
              public void arrived(JSONObject said, long made) { heard.add("arrived " + said.optString("id")); }
              public boolean stays(JSONObject said, long made, String why) { heard.add("stays " + said.optString("text")); return !noKeeping; }
            },
            () -> System.nanoTime() / 1_000_000);
    clients.add(c);
    return c;
  }

  private static void said(LinkClient c, String id, String call, String text, boolean keep) throws IOException {
    c.said(id, call.isEmpty() ? "dictation" : "call", call, text, 5, List.of(), null, null, keep);
  }

  /** Slow line: a frame that takes longer than ANSWER_MS[0] to be read. The limit should grow, so it gets there. */
  @Test
  public void aSlowUploadGetsThereInTheEnd() throws Exception {
    server.cutBefore = f -> {
      if (f.optString("t").equals("report")) try { Thread.sleep(1_500); } catch (InterruptedException ex) { return false; }
      return false;
    };
    LinkClient c = client();
    c.report("report-0001", "big", null);
    Throwable failed = null;
    try { c.await("report-0001", 8_000, 8_000); } catch (Exception ex) { failed = ex; }
    assertNull("never confirmed", failed);
  }

  /** Same line, but your words wait behind that frame. */
  @Test
  public void yourWordsDontWaitBehindIt() throws Exception {
    server.cutBefore = f -> {
      if (f.optString("t").equals("data")) try { Thread.sleep(1_500); } catch (InterruptedException ex) { return false; }
      return false;
    };
    LinkClient c = client();
    c.data("data-000001", new JSONObject().put("events", new org.json.JSONArray()));
    new Thread(() -> { try { c.await("data-000001", 60_000, 60_000); } catch (Exception ignored) { } }).start();
    said(c, "msg-000001", "", "My words", true);
    long t = System.nanoTime();
    String out = "there";
    try { c.await("msg-000001", 8_000, 8_000); } catch (Exception ex) { out = String.valueOf(ex); }
    assertEquals("there", out);
  }

  /** Taken, cut before "got"; the answer is complete before it is sent again. Nothing is awaited then. */
  @Test
  public void doneBeforeGotLeavesNothingAwaited() throws Exception {
    LinkClient c = client();
    boolean[] cut = {false};
    server.onTaken = f -> { if (f.optString("t").equals("said")) server.item("done", f.optString("id"), null, null); };
    server.cutAfter = f -> { if (!cut[0] && f.optString("t").equals("said")) return cut[0] = true; return false; };
    said(c, "msg-000001", "", "Hello", true);
    c.await("msg-000001", 10_000, 10_000);
    until("done", () -> heard.contains("done msg-000001"));
    Thread.sleep(300);
    assertFalse("still awaits an answer that was there", c.awaits());
  }

  /** The same with "failed": what the app hears, in order. */
  @Test
  public void failedBeforeGot() throws Exception {
    LinkClient c = client();
    boolean[] cut = {false};
    server.onTaken = f -> { if (f.optString("t").equals("said")) server.item(FakeLink.json("t", "failed", "to", f.optString("id"), "why", "limit", "again", false)); };
    server.cutAfter = f -> { if (!cut[0] && f.optString("t").equals("said")) return cut[0] = true; return false; };
    said(c, "msg-000001", "", "Hello", true);
    try { c.await("msg-000001", 0, 1); } catch (LinkClient.Later later) { }
    until("arrived", () -> heard.contains("arrived msg-000001"));
    until("failed", () -> heard.contains("failed msg-000001"));
    assertTrue(heard.indexOf("arrived msg-000001") < heard.indexOf("failed msg-000001"));
  }

  /** A new call before the last one's end was told. */
  @Test
  public void callingAgainBeforeTheEndWasTold() throws Exception {
    LinkClient c = client();
    c.callStarted("call-A", 1);
    until("up", c::connected);
    server.until("call started");
    long n = server.item("say", null, "call-A", "Half heard answer");
    until("say", () -> heard.contains("say Half heard answer"));
    c.reading(n);
    c.callStarted("call-B", 2);
    String told = c.callEnded("call-A", 3, List.of(new LinkClient.Missed(n, "Half")));
    Thread.sleep(500);
    assertTrue("the end of call A was never told", server.taken("call").stream().anyMatch(f -> f.optString("call").equals("call-A") && f.optString("state").equals("ended")));
  }

  /** The disk doesn't answer (once): the screen and the voice must not stand still. */
  @Test
  public void aHangingDiskHoldsNobodyUp() throws Exception {
    LinkClient c = client();
    c.callStarted("call-A", 1);
    until("up", c::connected);
    Thread.sleep(200);
    hang = new CountDownLatch(1);
    new Thread(() -> { try { said(c, "msg-000001", "call-A", "Hello", true); } catch (IOException ignored) { } }).start();
    Thread.sleep(200);
    Thread ui = new Thread(() -> { c.gone(); c.reading(1); });
    ui.start();
    ui.join(3_000);
    boolean stuck = ui.isAlive();
    assertFalse(stuck);
  }

  /** Your words are saved safe from a power cut; what replaces that file a moment later should be too. */
  @Test
  public void yourWordsStaySafeFromAPowerCut() throws Exception {
    LinkClient c = client();
    c.hold("x", 0);
    until("up", c::connected);
    server.cutBefore = f -> { if (f.optString("t").equals("said")) try { Thread.sleep(700); } catch (InterruptedException ex) { return false; } return false; };
    hard.clear(); saves.clear();
    said(c, "msg-000001", "", "Hello", true);
    Thread.sleep(300);
    assertTrue("the last file on the disk isn't synced", hard.get(hard.size() - 1));
  }

  /** A state file that can't be read (as after a power cut). */
  @Test
  public void aBrokenStateFileIsGotOver() throws Exception {
    disk = "\0\0\0\0\0\0\0\0";
    LinkClient c = client();
    assertNotNull("told as lost", c.broken);
    c.hold("test", 0);
    until("connected", c::connected);
    assertNull("written anew", client().broken);
  }

  /** A text that can't be stored: messages and answers of a call still go. */
  @Test
  public void aTextThatCantBeStoredDoesntStopTheCall() throws Exception {
    noKeeping = true;
    LinkClient.AGAIN_MS = new long[] {0, 100, 200, 500, 1000};
    LinkClient c = client();
    c.callStarted("call-A", 1);
    server.until("call started");
    server.item("insert", null, null, "a text");
    until("tried", () -> heard.contains("insert failed"));
    server.item("say", null, "call-A", "An answer after it");
    until("the answer", () -> heard.contains("say An answer after it"));
    assertEquals("not dropped over it", 1, server.connections);
    // The app is stopped before it could be kept: it comes again, the answer doesn't.
    c.stop();
    noKeeping = false;
    LinkClient again = client();
    again.hold("look", 0);
    until("kept in the end", () -> heard.contains("insert a text"));
    until("nothing owed", () -> !again.awaits());
    assertEquals(1, heard.stream().filter("say An answer after it"::equals).count());
  }

  /** The same without a restart: tried again by itself. */
  @Test
  public void aTextIsTriedAgainOnceTheresRoom() throws Exception {
    noKeeping = true;
    LinkClient.KEEP_AGAIN_MS = 200;
    LinkClient c = client();
    c.hold("look", 0);
    until("up", c::connected);
    server.item("insert", null, null, "a text");
    until("tried", () -> heard.contains("insert failed"));
    noKeeping = false;
    until("kept", () -> heard.contains("insert a text"));
    until("nothing owed", () -> !c.awaits());
  }

  /** The link is replaced while an answer is awaited: told that none comes. */
  @Test
  public void aReplacedLinkSaysWhatWontBeAnswered() throws Exception {
    LinkClient c = client();
    said(c, "msg-000001", "", "Hello", true);
    c.await("msg-000001", 5_000, 5_000);
    assertTrue(c.awaits());
    assertTrue(c.giveUp("its link was changed", "its link was changed"));
    c.stop();
    Thread.sleep(200);
    assertTrue(heard.contains("failed msg-000001"));
  }

  /** Something small that never gets there doesn't ask for a connection every minute for ever. */
  @Test
  public void theEndOfACallSaysHowLongItWaits() throws Exception {
    LinkClient.FRESH_MS = 300;
    LinkClient c = client();
    c.callStarted("call-A", 1);
    server.until("call started");
    server.down = true;
    server.cut();
    c.callEnded("call-A", 2, List.of());
    c.release(LinkClient.CALL);
    Thread.sleep(500);
    assertTrue(c.pending());
    assertTrue("the outbox tries the rarer the longer it takes", c.waiting() >= 400);
  }

  /** News from while the line was gone, and you have said something since: it's marked, so it isn't read into your new turn. */
  @Test
  public void newsFromBeforeYourWaitingMessageIsLate() throws Exception {
    LinkClient c = client();
    c.callStarted("call-A", 1);
    server.until("call started");
    server.item("say", null, "call-A", "Live news");
    until("live", () -> heard.contains("say Live news"));
    server.down = true;
    server.cut();
    until("noticed", () -> !c.connected());
    server.item("say", null, "call-A", "Old news");
    said(c, "msg-000001", "call-A", "What about now?", true);
    server.down = false;
    until("came", () -> heard.contains("late say Old news"));
    server.until("said What about now?");
  }

  /** You have said nothing since: it plays, a short cut is no reason to lose it. */
  @Test
  public void newsFromAShortCutStillPlays() throws Exception {
    LinkClient c = client();
    c.callStarted("call-A", 1);
    server.until("call started");
    server.down = true;
    server.cut();
    server.item("say", null, "call-A", "News");
    server.down = false;
    until("came", () -> heard.contains("say News"));
  }

  /** A message from an earlier call that waited too long doesn't go out as a new call starts. */
  @Test
  public void anOldMessageDoesntGoWithTheNextCall() throws Exception {
    LinkClient.FRESH_MS = 200;
    server.down = true;
    LinkClient c = client();
    c.callStarted("call-A", 1);
    said(c, "msg-000001", "call-A", "Old words", true);
    try { c.await("msg-000001", 50, 50); } catch (LinkClient.Later expected) { }
    c.stop();
    Thread.sleep(300);
    server.down = false;
    LinkClient d = client();
    d.callStarted("call-B", 2);
    until("yours again", () -> heard.contains("stays Old words"));
    server.until("call ended"); server.until("call started");
    assertEquals(0, server.taken("said").size());
  }

  /** Dictation (not kept): taken, got lost, the try gives up; the answer is complete; then the outbox tries again. */
  @Test
  public void doneBeforeTheNextTryLeavesNothingAwaited() throws Exception {
    LinkClient c = client();
    boolean[] cut = {false};
    server.cutAfter = f -> { if (!cut[0] && f.optString("t").equals("said")) { server.down = true; return cut[0] = true; } return false; };
    said(c, "msg-000001", "", "Hello", false);
    try { c.await("msg-000001", 200, 5_000); fail(); } catch (LinkClient.Later ok) { }
    server.item("insert", "msg-000001", null, "The text");
    server.item("done", "msg-000001", null, null);
    server.down = false;
    c.hold("send", 5_000);
    until("done", () -> heard.contains("done msg-000001"));
    said(c, "msg-000001", "", "Hello", false);
    c.await("msg-000001", 5_000, 5_000);
    Thread.sleep(200);
    boolean awaits = c.awaits();
    c.giveUp("changed", "changed");
    assertFalse("awaits=" + awaits + " " + heard, awaits || heard.contains("failed msg-000001"));
  }

  /** A text that couldn't be kept, then the link is replaced: not let go in silence. */
  @Test
  public void anUnkeptTextIsntLetGoInSilence() throws Exception {
    noKeeping = true;
    LinkClient c = client();
    c.hold("x", 0); until("up", c::connected);
    server.item("insert", null, null, "a text");
    until("tried", () -> heard.contains("insert failed"));
    noKeeping = false;
    boolean gone = c.giveUp("changed", "changed");
    c.stop();
    assertTrue("giveUp=" + gone + " " + heard, !gone || heard.contains("insert a text"));
  }

  /** Something small left over for hours sets the pace for a message of a moment ago. */
  @Test
  public void aFreshMessageIsntTriedAtTheOldOnesPace() throws Exception {
    server.down = true;
    disk = "{\"box\":\"box-1\",\"after\":0,\"call\":\"\",\"frames\":[{\"f\":{\"t\":\"heard\",\"id\":\"heard-0001\",\"ns\":[1]},\"made\":" + (System.currentTimeMillis() - 5 * 3600_000L) + ",\"went\":false}]}";
    LinkClient c = client();
    said(c, "msg-000001", "call-A", "Now", true);
    long next = Math.max(60_000, Math.min(3600_000, c.waiting() / 4)); // Outbox.scheduleNext
    assertTrue("next try in " + next / 1000 + " s", next <= 5 * 60_000);
  }

  /** Don't send on a message that was taken without its "got". */
  @Test
  public void dontSendOnAMessageThatIsThere() throws Exception {
    LinkClient c = client();
    c.hold("x", 0); until("up", c::connected);
    server.cutAfter = f -> { if (f.optString("t").equals("said")) { server.down = true; return true; } return false; };
    said(c, "msg-000001", "call-A", "Hello", true);
    server.until("said Hello");
    try { c.await("msg-000001", 100, 1_000); fail(); } catch (LinkClient.Later ok) { }
    assertTrue(c.mayBeThere("msg-000001"));
    c.take("msg-000001");
    server.cutAfter = f -> false;
    server.down = false;
    server.item("done", "msg-000001", null, null);
    until("done", () -> heard.contains("done msg-000001"));
    assertTrue("nobody hears that it was there: " + heard, heard.contains("arrived msg-000001"));
  }

  /** Refused, and its note can't be written: tried again by itself, also when nothing needs the connection any more. */
  @Test
  public void aRefusedMessageBecomesANoteOnceTheresRoom() throws Exception {
    LinkClient.KEEP_AGAIN_MS = 200;
    noKeeping = true;
    server.refuse = f -> f.optString("t").equals("said") ? "no" : null;
    LinkClient c = client();
    said(c, "msg-000001", "", "Hello", true);
    c.leaveIt("msg-000001");
    until("asked", () -> heard.contains("stays Hello"));
    noKeeping = false;
    heard.clear();
    until("asked again", () -> heard.contains("stays Hello"));
    until("let go", () -> !c.has("msg-000001"));
  }
}
