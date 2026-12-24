package app.driftdictation;

import static app.driftdictation.FakeLink.until;
import static org.junit.Assert.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The link against a server that is cut, dead or refusing at every moment (docs/PRINCIPLES.md, invariants 1, 7 and 14). */
public class LinkClientTest {
  private FakeLink server;
  private final List<String> heard = new CopyOnWriteArrayList<>();
  private final List<LinkClient> clients = new ArrayList<>();
  private volatile String disk = "";
  private volatile boolean diskFull, noKeeping;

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
    for (LinkClient c : clients) c.stop();
    server.close();
    LinkClient.AGAIN_MS = new long[] {0, 1_000, 2_000, 5_000, 10_000};
    LinkClient.ANSWER_MS = new long[] {5_000, 10_000, 20_000};
    LinkClient.GONE_MS = 2_000;
    LinkClient.FRESH_MS = 15 * 60_000;
    assertEquals(List.of(), server.wrong);
  }

  /** The app as it starts: from what's on the disk. */
  private LinkClient client() throws IOException {
    LinkClient c =
        new LinkClient(
            LinkClient.Address.parse(server.link()), "android", "4.0.0", "Test phone",
            new LinkClient.Disk() {
              public String load() {
                return disk;
              }

              public void save(String state, boolean hard) throws IOException {
                if (diskFull) throw new IOException("no space");
                disk = state;
              }
            },
            new LinkClient.Listener() {
              public boolean key(String key) {
                heard.add("key " + key);
                return keyStored;
              }

              public void welcome(String name, String open, List<String> accepts) {
                heard.add("welcome " + name + " " + open + " " + accepts);
              }

              public void connection(boolean up, String why) {
                heard.add(up ? "back" : "gone");
              }

              public void say(long n, String to, String call, String text, long at, boolean late) {
                heard.add("say " + text);
              }

              public boolean insert(long n, String to, String title, String text, long at) {
                if (noKeeping) return false;
                heard.add("insert " + title + ": " + text);
                return true;
              }

              public void done(String to) {
                heard.add("done " + to);
              }

              public void failed(String to, String why, boolean again) {
                heard.add("failed " + to + ": " + why);
              }

              public void state(String to, String what, String why) {
                heard.add("state " + what);
              }

              public void arrived(JSONObject said, long made) {
                heard.add("arrived " + said.optString("text"));
              }

              public boolean stays(JSONObject said, long made, String why) {
                heard.add("stays " + said.optString("text") + ": " + why);
                return !noKeeping;
              }

              public void meeting(String id, String why) {
                heard.add(why == null ? "there " + id : "not there " + id + ": " + why);
              }

              public void page(String meeting, String file, String open) {
                heard.add("page of " + meeting + ": " + file + " " + open);
              }
            },
            () -> System.nanoTime() / 1_000_000);
    clients.add(c);
    return c;
  }

  private static void said(LinkClient c, String id, String call, String text, LinkClient.Missed... missed) throws IOException {
    c.said(id, call.isEmpty() ? "dictation" : "call", call, text, 5, List.of(missed), null, null, true);
  }

  /** "2 Two is, 3 null": the items a frame says weren't heard to the end. */
  private static String missed(JSONObject frame) throws Exception {
    List<String> out = new ArrayList<>();
    JSONArray m = frame.optJSONArray("missed");
    for (int i = 0; m != null && i < m.length(); i++) out.add(m.getJSONObject(i).getLong("n") + " " + (m.getJSONObject(i).isNull("upTo") ? "null" : "'" + m.getJSONObject(i).getString("upTo") + "'"));
    return String.join(", ", out);
  }

  private long count(String what) {
    return heard.stream().filter(what::equals).count();
  }

  @Test
  public void aLinkIsReadAsItIsPasted() {
    LinkClient.Address a = LinkClient.Address.parse(" https://Example.org/ada/#k-1_x \n");
    assertEquals("wss://Example.org/ada/v1/ws", a.socket());
    assertEquals("https://Example.org/ada/v1/files/f1", a.file("f1"));
    assertEquals("k-1_x", a.key());
    assertEquals("https://example.org", LinkClient.Address.parse("dictate-delegate://example.org/#abc").base());
    assertNull(LinkClient.Address.parse("https://example.org/"));
    assertNull(LinkClient.Address.parse("https://example.org/#"));
    assertNull(LinkClient.Address.parse("example.org#abc"));
    assertFalse(LinkClient.Address.parse("http://example.org/#abc").safe());
    assertTrue(LinkClient.Address.parse("http://127.0.0.1:9/#abc").safe());
    assertFalse("a name that only starts like this device", LinkClient.Address.parse("http://127.0.0.1.example.org/#abc").safe());
    assertNull("a login in the address hides the host", LinkClient.Address.parse("https://example.org@evil.example/#abc"));
  }

  @Test
  public void aCallFromStartToEnd() throws Exception {
    LinkClient c = client();
    c.callStarted("call-0001", 1);
    said(c, "said-0001", "call-0001", "Hello");
    server.until("said Hello");
    long one = server.item("say", "said-0001", "call-0001", "One."), two = server.item("say", "said-0001", "call-0001", "Two is longer."), three = server.item("say", null, "call-0001", "News.");
    server.item("done", "said-0001", null, null);
    until("done", () -> heard.contains("done said-0001"));
    c.reading(one);
    c.heard(one);
    c.reading(two);
    said(c, "said-0002", "call-0001", "Wait", new LinkClient.Missed(two, "Two is"));
    c.callEnded("call-0001", 9, List.of());
    c.release(LinkClient.CALL);
    server.until("call ended");
    assertEquals(List.of("call started", "said Hello", "heard [1]", "said Wait", "call ended"), server.story());
    assertEquals("2 'Two is'", missed(server.taken("said").get(1)));
    JSONObject end = server.taken("call").get(1);
    assertEquals(9, end.getLong("at"));
    assertEquals("each item is told of once", three + " ''", missed(end));
    assertEquals(List.of("welcome Ada https://example.org/chat [files, report, data, meeting]", "say One.", "say Two is longer.", "say News.", "done said-0001"), heard.stream().filter(h -> !h.startsWith("arrived")).toList());
  }

  /** Cut at every frame, before it is taken and after it is but before "got": each goes once, in order. */
  @Test
  public void cutAtEveryFrameNothingIsLostOrTwice() throws Exception {
    for (int at = 0; at < 6; at++)
      for (boolean before : new boolean[] {true, false}) {
        if (at > 0 || !before) {
          server.close();
          server = new FakeLink();
        }
        disk = "";
        heard.clear();
        AtomicInteger seen = new AtomicInteger();
        int cut = at;
        java.util.function.Predicate<JSONObject> now = f -> seen.getAndIncrement() == cut;
        if (before) server.cutBefore = now;
        else server.cutAfter = now;
        server.onTaken = f -> {
          if (!f.optString("t").equals("said")) return;
          server.item("say", f.optString("id"), "call-0001", "Re " + f.optString("text"));
          server.item("done", f.optString("id"), null, null);
        };
        LinkClient c = client();
        c.callStarted("call-0001", 1);
        said(c, "said-0001", "call-0001", "A");
        said(c, "said-0002", "call-0001", "B");
        until("both answers, cut " + before + " " + at + ": " + heard, () -> count("say Re A") == 1 && count("say Re B") == 1 && count("done said-0002") == 1);
        c.callEnded("call-0001", 2, List.of());
        c.release(LinkClient.CALL);
        server.until("call ended");
        assertEquals("cut " + before + " " + at, List.of("call started", "said A", "said B", "call ended"), server.story());
        assertEquals(1, count("say Re A"));
        assertEquals(1, count("say Re B"));
        assertEquals("1 '', 3 ''", missed(server.taken("call").get(1)));
        c.stop();
        assertEquals(List.of(), server.wrong);
      }
  }

  /** The line dies again just as it is back: that doesn't take the long wait for a connection to open. */
  @Test
  public void aConnectionThatOpensAndIsNeverWelcomedIsGivenUpSoon() throws Exception {
    server.mute = true;
    LinkClient c = client();
    c.callStarted("call-0001", 1);
    said(c, "said-0001", "call-0001", "Hello");
    Thread.sleep(500); // Long enough to be open, its hello lost.
    server.mute = false;
    c.await("said-0001", 8_000, 8_000); // Opening one may take 15 s.
    assertEquals(List.of("call started", "said Hello"), server.story());
  }

  @Test
  public void aServerThatPlaysDeadIsNoticedAndTheMessageGoesOnTheNextConnection() throws Exception {
    LinkClient c = client();
    c.callStarted("call-0001", 1);
    server.until("call started");
    server.mute = true;
    said(c, "said-0001", "call-0001", "Hello");
    until("noticed", () -> !c.connected());
    server.mute = false;
    c.await("said-0001", 10_000, 10_000);
    assertEquals(List.of("call started", "said Hello"), server.story());
  }

  @Test
  public void aConnectionThatDiesAfterItAnsweredAPingIsNoticedToo() throws Exception {
    LinkClient.PING_MS = 50;
    try {
      LinkClient c = client();
      c.hold("test", 0);
      until("up", c::connected);
      Thread.sleep(200); // Only pings and their answers.
      server.mute = true;
      until("noticed", () -> !c.connected());
    } finally {
      LinkClient.PING_MS = 20_000;
    }
  }

  @Test
  public void anotherNetworkConnectsAnewAtOnce() throws Exception {
    LinkClient.AGAIN_MS = new long[] {0, 60_000};
    LinkClient.GONE_MS = 3_000;
    LinkClient c = client();
    c.hold("test", 0);
    until("up", c::connected);
    c.networkChanged();
    until("again", () -> server.connections == 2 && c.connected());
    assertEquals("a short drop isn't worth a word", 0, count("gone"));
  }

  @Test
  public void theAppStoppedInACallSendsWhatItHadAndThatItsOver() throws Exception {
    LinkClient c = client();
    c.callStarted("call-0001", 1);
    said(c, "said-0001", "call-0001", "Hello");
    c.await("said-0001", 5_000, 5_000);
    long one = server.item("say", "said-0001", "call-0001", "One."), two = server.item("say", "said-0001", "call-0001", "Two.");
    until("both", () -> heard.contains("say Two."));
    c.reading(one);
    until("noted", () -> disk.contains("\"upTo\":null"));
    server.down = true;
    server.cut();
    said(c, "said-0002", "call-0001", "Not there yet");
    c.stop(); // Killed: the rest is what's on the disk.
    server.down = false;
    LinkClient again = client();
    again.callLost();
    server.until("call ended");
    assertEquals(List.of("call started", "said Hello", "said Not there yet", "call ended"), server.story());
    JSONObject end = server.taken("call").get(1);
    assertTrue(end.isNull("at"));
    assertEquals("how far the one being read came isn't known", one + " null, " + two + " ''", missed(end));
    assertEquals("nothing comes twice after a restart", 1, count("say Two."));
  }

  @Test
  public void aCallThatNeverReachedAnyoneIsNotTold() throws Exception {
    server.down = true;
    LinkClient c = client();
    c.callStarted("call-0001", 1);
    until("gone", () -> heard.contains("gone"));
    assertEquals("", c.callEnded("call-0001", 2, List.of()));
    c.release(LinkClient.CALL);
    assertFalse(c.pending());
  }

  @Test
  public void withoutAConnectionItWaitsAndGoesByItself() throws Exception {
    server.down = true;
    LinkClient c = client();
    c.callStarted("call-0001", 1);
    said(c, "said-0001", "call-0001", "Hello");
    assertThrows(LinkClient.Later.class, () -> c.await("said-0001", 50, 10_000));
    until("said why", () -> c.gone() && !c.why().isEmpty());
    server.down = false;
    until("arrived", () -> heard.contains("arrived Hello"));
    until("back", () -> heard.contains("back"));
    assertEquals(List.of("call started", "said Hello"), server.story());
  }

  @Test
  public void aRefusedMessageIsBackInYourHandsWithWhatItToldOf() throws Exception {
    LinkClient c = client();
    c.callStarted("call-0001", 1);
    server.until("call started");
    long n = server.item("say", null, "call-0001", "News.");
    until("news", () -> heard.contains("say News."));
    server.refuse = f -> f.optString("t").equals("said") ? "the disk is full" : null;
    said(c, "said-0001", "call-0001", "Hello", new LinkClient.Missed(n, ""));
    LinkClient.Refused no = assertThrows(LinkClient.Refused.class, () -> c.await("said-0001", 5_000, 5_000));
    assertEquals("the disk is full", no.getMessage());
    c.back("said-0001");
    server.refuse = f -> null;
    said(c, "said-0002", "call-0001", "Hello again", new LinkClient.Missed(n, ""));
    server.until("said Hello again");
    assertEquals(1, server.taken("said").get(0).getJSONArray("missed").length());
    assertEquals("nobody made a note of words the call still has", 0, heard.stream().filter(h -> h.startsWith("stays")).count());
  }

  /** Kept first, sent a moment later: it was there before anyone waited for it. */
  @Test
  public void thereBeforeAnyoneWaitedItIsSentOnceAndNobodyWaits() throws Exception {
    LinkClient c = client();
    c.callStarted("call-0001", 1);
    said(c, "said-0001", "call-0001", "Hello");
    until("got", () -> !disk.contains("Hello"));
    c.said("said-0001", "call", "call-0001", "Hello", 5, List.of(), null, null, false);
    long before = System.nanoTime();
    c.await("said-0001", 5_000, 5_000);
    assertTrue("no wait", System.nanoTime() - before < 1_000_000_000L);
    assertEquals(1, server.frames.stream().filter(f -> f.optString("t").equals("said")).count());
    assertEquals("whoever sent it tells of it", 0, count("arrived Hello"));
  }

  /** The refusal came before anyone waited for the outcome: it's no "sent". */
  @Test
  public void aRefusalNobodyWaitedForYetIsStillTold() throws Exception {
    server.refuse = f -> "no";
    LinkClient c = client();
    said(c, "said-0001", "", "Kept");
    c.said("said-0002", "dictation", "", "Not kept", 5, List.of(), null, null, false);
    c.report("report-01", "It broke", null);
    until("all refused", () -> server.frames.stream().anyMatch(f -> f.optString("t").equals("report")));
    Thread.sleep(200);
    for (String id : new String[] {"said-0001", "said-0002", "report-01"}) assertThrows(id, LinkClient.Refused.class, () -> c.await(id, 1_000, 1_000));
  }

  @Test
  public void refusedWithNobodyWaitingBecomesANoteAndStaysUntilThatIsStored() throws Exception {
    server.refuse = f -> f.optString("t").equals("said") ? "no" : null;
    noKeeping = true;
    LinkClient c = client();
    said(c, "said-0001", "", "Hello");
    c.leaveIt("said-0001");
    until("asked to keep it", () -> heard.contains("stays Hello: no"));
    assertTrue("still there when it couldn't be kept", disk.contains("said-0001"));
    noKeeping = false;
    assertTrue(c.giveUp("the link was forgotten", "no answer comes"));
    assertFalse(disk.contains("said-0001"));
  }

  @Test
  public void tooOldToGoByItself() throws Exception {
    LinkClient.FRESH_MS = 100;
    server.down = true;
    LinkClient c = client();
    c.callStarted("call-0001", 1);
    said(c, "said-0001", "call-0001", "Hello");
    c.leaveIt("said-0001"); // Nobody waits for it any more.
    Thread.sleep(200);
    assertEquals("not while the call is on", 0, heard.stream().filter(h -> h.startsWith("stays")).count());
    c.callEnded("call-0001", 2, List.of());
    c.release(LinkClient.CALL);
    until("a note", () -> heard.contains("stays Hello: "));
    server.down = false;
    c.flush(5_000);
    server.until("call ended");
    assertEquals(List.of("call started", "call ended"), server.story());
  }

  @Test
  public void aKeyThatIsNoLongerAcceptedIsTriedOnInACallAndSaysWhy() throws Exception {
    server.key = "another";
    LinkClient c = client0("https".isEmpty() ? "" : server.link().replace("another", "old"));
    c.callStarted("call-0001", 1);
    until("why", () -> c.block() == LinkClient.Block.KEY);
    server.key = "old";
    server.until("call started");
  }

  private LinkClient client0(String link) throws IOException {
    String key = server.key;
    server.key = LinkClient.Address.parse(link).key();
    LinkClient c = client();
    server.key = key;
    return c;
  }

  @Test
  public void anotherVersionSaysItsReason() throws Exception {
    server.refuseVersion = true;
    LinkClient c = client();
    c.hold("test", 0);
    until("why", () -> c.block() == LinkClient.Block.VERSION);
    assertEquals("it speaks version 2", c.why());
  }

  @Test
  public void takenOverByAnotherDeviceItWaitsUntilYouDoSomething() throws Exception {
    LinkClient c = client();
    c.hold("test", 0);
    until("up", c::connected);
    server.replace();
    until("replaced", () -> c.block() == LinkClient.Block.REPLACED);
    Thread.sleep(300);
    assertEquals(1, server.connections);
    said(c, "said-0001", "", "Hello");
    server.until("said Hello");
  }

  @Test
  public void anotherMailboxNeverBringsTheOldAnswers() throws Exception {
    LinkClient c = client();
    said(c, "said-0001", "", "Hello");
    c.await("said-0001", 5_000, 5_000);
    assertTrue(c.awaits());
    server.item("insert", null, null, "old");
    until("old", () -> heard.contains("insert : old"));
    server.box = "box-2";
    server.item("say", null, null, "from before");
    until("read", () -> heard.contains("say from before"));
    server.cut();
    until("said so", () -> heard.stream().anyMatch(h -> h.startsWith("failed said-0001")));
    until("over", () -> !c.awaits());
    assertEquals(1, count("say from before"));
  }

  @Test
  public void aFullDiskIsSaidAndTheMessageCanGoWithoutIt() throws Exception {
    LinkClient c = client();
    c.hold("test", 0);
    until("up", c::connected);
    diskFull = true;
    assertThrows(IOException.class, () -> said(c, "said-0001", "", "Hello"));
    c.said("said-0001", "dictation", "", "Hello", 5, List.of(), null, null, false);
    c.await("said-0001", 5_000, 5_000);
    assertEquals(List.of("said Hello"), server.story());
  }

  @Test
  public void nobodyNeedsItAndItCloses() throws Exception {
    LinkClient c = client();
    said(c, "said-0001", "", "Hello");
    server.until("said Hello");
    until("held for the answer", () -> c.awaits());
    assertTrue(server.connected());
    server.item(new JSONObject().put("t", "insert").put("to", "said-0001").put("title", "Title").put("text", "Text"));
    server.item("done", "said-0001", null, null);
    until("closed", () -> !c.connected());
    assertFalse("closing it is no failure", c.gone());
    assertTrue(heard.contains("insert Title: Text"));
  }

  @Test
  public void aTextThatCouldntBeStoredComesAgainOnTheNextConnection() throws Exception {
    noKeeping = true;
    LinkClient c = client();
    c.hold("test", 0);
    until("up", c::connected);
    server.item("insert", null, null, "Text");
    until("asked", () -> c.awaits());
    noKeeping = false;
    server.cut(); // On the next connection, if not sooner.
    until("stored", () -> heard.contains("insert : Text"));
    Thread.sleep(100);
    assertEquals(1, count("insert : Text"));
  }

  @Test
  public void reportsAndDataAndFiles() throws Exception {
    LinkClient c = client();
    c.upload("file-0001", new byte[] {1, 2, 3}, "image/jpeg");
    assertArrayEquals(new byte[] {1, 2, 3}, server.files.get("file-0001"));
    c.report("report-01", "It broke", new JSONArray().put(new JSONObject().put("file", "file-0001").put("name", "a.jpg").put("type", "image/jpeg")));
    c.data("data-0001", new JSONObject().put("v", 1).put("events", new JSONArray().put(new JSONObject().put("kind", "alive"))));
    c.await("data-0001", 5_000, 5_000);
    assertEquals(List.of("report", "data"), server.story());
    server.key = "taken back";
    LinkClient.FileRefused no = assertThrows(LinkClient.FileRefused.class, () -> c.upload("file-0002", new byte[1], "image/jpeg"));
    assertEquals(401, no.status);
  }

  private static void part(LinkClient c, int n) throws IOException {
    c.meeting(FakeLink.json("t", "transcript", "id", "part-000" + n, "meeting", "meeting-1", "part", n, "text", "Words " + n, "now", false, "at", 5));
  }

  @Test
  public void aMeetingCutAtEveryMomentArrivesInOrderOnceAlsoAfterARestart() throws Exception {
    List<String> kinds = List.of("meeting started", "part 1: Words 1", "part 2: Words 2", "meeting ended");
    for (boolean before : new boolean[] {true, false})
      for (int at = 0; at < 4; at++) {
        server.taken.clear();
        heard.clear();
        disk = "";
        int[] left = {at + 1};
        java.util.function.Predicate<JSONObject> cut = f -> !f.optString("meeting").isEmpty() && --left[0] == 0;
        server.cutBefore = before ? cut : f -> false;
        server.cutAfter = before ? f -> false : cut;
        LinkClient c = client();
        c.meeting(FakeLink.json("t", "meeting", "id", "start-001", "meeting", "meeting-1", "state", "started", "at", 1, "title", "Meeting", "user", JSONObject.NULL));
        part(c, 1);
        if (at == 2) { // The app is stopped here and started again.
          c.stop();
          c = client();
        }
        part(c, 2);
        c.meeting(FakeLink.json("t", "meeting", "id", "end-00001", "meeting", "meeting-1", "state", "ended", "at", 9));
        c.hold("meeting", 20_000);
        LinkClient l = c;
        until("all of it, cut " + before + " " + at + ": " + server.story(), () -> !l.going("meeting-1") && count("there end-00001") == 1);
        assertEquals("cut " + before + " " + at, kinds, server.story());
        assertEquals("told once", 1, count("there part-0002"));
        server.page("meeting-1", "page-0001", "<p>", "https://example.org/p");
        until("the page", () -> count("page of meeting-1: page-0001 https://example.org/p") == 1);
        c.stop();
      }
  }

  @Test
  public void aRefusedPartIsToldAndDoesNotGoByItself() throws Exception {
    server.refuse = f -> f.optString("t").equals("transcript") ? "not now" : null;
    server.refuseAgain = true;
    LinkClient c = client();
    part(c, 1);
    until("told", () -> count("not there part-0001: not now") == 1);
    assertFalse(c.going("meeting-1"));
  }

  @Test
  public void aFileIsFetchedBesideTheConnectionWithTheSameKey() throws Exception {
    server.files.put("page-0001", "<p>ä".getBytes(java.nio.charset.StandardCharsets.UTF_8));
    LinkClient c = client();
    assertEquals("<p>ä", c.download("page-0001", 100));
    assertEquals("just over what is taken", 3, c.download("page-0001", 2).length());
    assertEquals(404, assertThrows(LinkClient.FileRefused.class, () -> c.download("page-0002", 100)).status);
    assertThrows(IOException.class, () -> c.download("../v1/ws", 100));
    assertEquals("no connection was needed", 0, server.connections);
  }

  @Test
  public void aPartThatCannotBeStoredIsNotTakenForSent() throws Exception {
    server.down = true;
    LinkClient c = client();
    diskFull = true;
    assertThrows(IOException.class, () -> part(c, 1));
    assertFalse(c.going("meeting-1"));
  }

  @Test
  public void aLinkGivenUpTellsWhatOfAMeetingDidNotGo() throws Exception {
    server.down = true;
    LinkClient c = client();
    part(c, 1);
    assertTrue(c.giveUp("changed", "no answer"));
    assertEquals(1, count("not there part-0001: changed"));
  }

  @Test
  public void anAssistantThatPausesIsWaitedForAlsoAcrossARestart() throws Exception {
    LinkClient c = client();
    said(c, "said-0001", "", "Hello");
    c.hold("test", 0);
    until("there", () -> c.awaits());
    server.state("said-0001", "delivered", null);
    server.state("said-0001", "waiting", "usage limit until 15:00");
    until("it waits", () -> "usage limit until 15:00".equals(c.waits("said-0001")));
    until("written down", () -> disk.contains("usage limit"));
    c.stop();
    LinkClient d = client();
    assertEquals("usage limit until 15:00", d.waits("said-0001"));
    d.hold("test", 0);
    until("connected", d::connected);
    server.state("said-0001", "delivered", null);
    until("it goes on", () -> d.waits("said-0001") == null);
    server.state("said-0001", "waiting", null);
    until("waits again", () -> "".equals(d.waits("said-0001")));
    server.item("done", "said-0001", null, "");
    until("answered", () -> count("done said-0001") == 1 && !d.awaits());
    assertNull(d.waits("said-0001"));
  }

  @Test
  public void aMessageRefusedForNowGoesAgainWithItsIdOnTheSameConnection() throws Exception {
    server.refuse = f -> f.optString("t").equals("said") ? "busy" : null;
    server.refuseAgain = true;
    LinkClient c = client();
    for (boolean keep : new boolean[] {true, false}) {
      String id = "said-000" + keep;
      c.hold("test", 0);
      c.said(id, "dictation", "", "Hello", 5, List.of(), null, null, keep);
      assertThrows(LinkClient.Refused.class, () -> c.await(id, 5_000, 5_000));
      c.back(id);
      java.util.function.Function<JSONObject, String> busy = server.refuse;
      server.refuse = f -> null;
      c.said(id, "dictation", "", "Hello", 5, List.of(), null, null, keep);
      c.await(id, 5_000, 5_000);
      server.refuse = busy;
    }
    assertEquals(2, server.taken("said").size());
    assertEquals(1, server.connections);
  }

  private boolean keyStored = true;

  @Test
  public void anInvitationsNewKeyIsStoredFirstAndUsedFromTheNextConnectionOn() throws Exception {
    server.newKey = "the-new-one";
    LinkClient c = client();
    c.hold("test", 0);
    until("connected", c::connected);
    assertEquals("key the-new-one", heard.get(0));
    assertEquals("not used yet", FakeLink.KEY, server.key);
    server.cut();
    until("again", () -> server.connections == 2 && c.connected());
    assertEquals("the-new-one", server.key);
    assertEquals(1, heard.stream().filter(h -> h.startsWith("key")).count());
  }

  @Test
  public void aNewKeyThatCantBeStoredLeavesTheInvitationInUse() throws Exception {
    server.newKey = "the-new-one";
    keyStored = false;
    LinkClient c = client();
    c.hold("test", 0);
    until("connected", c::connected);
    server.cut();
    until("again", () -> server.connections == 2 && c.connected());
    assertEquals(FakeLink.KEY, server.key);
    assertEquals("offered again", 2, heard.stream().filter(h -> h.startsWith("key")).count());
  }

  @Test
  public void anInvitationUsedElsewhereIsNotAccepted() throws Exception {
    LinkClient c = client();
    server.key = "taken-by-another";
    c.hold("test", 0);
    until("why", () -> c.block() == LinkClient.Block.KEY);
  }
}
