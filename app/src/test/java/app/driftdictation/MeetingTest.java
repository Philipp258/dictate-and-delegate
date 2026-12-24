package app.driftdictation;

import static app.driftdictation.FakeLink.until;
import static org.junit.Assert.*;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Meeting mode: what goes to the assistant and when, what becomes of a part that didn't get there, and
 * the page that comes back. The real connection against the small service.
 */
public class MeetingTest {
  private static final String ID = "20261208-140000";

  @Rule public TemporaryFolder folder = new TemporaryFolder();
  private FakeLink server;
  private LinkClient client;
  private Meeting.Feed feed;
  private LiveTranscript.Store store;
  private LiveTranscript.Transcript t;
  private volatile String disk = "", host = "one.example";
  private volatile boolean takes = true, full;
  private volatile long now = at(0);
  private final Map<String, String> pages = new LinkedHashMap<>();
  private final List<String> problems = new CopyOnWriteArrayList<>(), shown = new CopyOnWriteArrayList<>();

  private static long at(int min) {
    return java.time.LocalDateTime.of(2026, 12, 8, 14, min).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli();
  }

  @Before
  public void start() throws Exception {
    LinkClient.AGAIN_MS = new long[] {0, 20, 40, 40, 40};
    LinkClient.GONE_MS = 60;
    server = new FakeLink();
    store = new LiveTranscript.Store(folder.newFolder());
    t = new LiveTranscript.Transcript(ID, at(0));
    open();
  }

  @After
  public void stop() throws Exception {
    client.stop();
    server.close();
    LinkClient.AGAIN_MS = new long[] {0, 1_000, 2_000, 5_000, 10_000};
    LinkClient.GONE_MS = 2_000;
    assertEquals(List.of(), server.wrong);
  }

  /** The app as it starts. */
  private void open() throws IOException {
    feed =
        new Meeting.Feed(
            new Meeting.Ends() {
              public String name(int assistant) {
                return "Ada";
              }

              public String host(int assistant) {
                return host;
              }

              public boolean takesMeetings(int assistant) {
                return takes;
              }

              public void send(int assistant, JSONObject frame) throws IOException {
                if (full) throw new IOException("no space left");
                client.meeting(frame);
                client.hold("meeting", 60_000);
              }

              public String page(int assistant, String file) throws IOException {
                try {
                  return client.download(file, Meeting.PAGE_MAX);
                } catch (LinkClient.FileRefused no) {
                  if (no.status == 404) return null;
                  throw no;
                }
              }

              public boolean going(int assistant, String meeting) {
                return client.going(meeting);
              }

              public String trouble(int assistant) {
                return client.gone() ? client.why() : "";
              }
            },
            new Meeting.Store() {
              public LiveTranscript.Transcript load(String id) throws IOException {
                return t != null && t.id.equals(id) ? t : store.load(id);
              }

              public void save(LiveTranscript.Transcript x) {
                if (full) return; // Told by the app.
                try {
                  store.save(x);
                } catch (IOException ex) {
                  throw new AssertionError(ex);
                }
              }

              public void page(String id, String html) throws IOException {
                if (full) throw new IOException("no space left");
                pages.put(id, html);
              }
            },
            line -> {},
            () -> now,
            () -> {},
            problems::add);
    client =
        new LinkClient(
            LinkClient.Address.parse(server.link()), "android", "4.0.0", "Test phone",
            new LinkClient.Disk() {
              public String load() {
                return disk;
              }

              public void save(String state, boolean hard) {
                disk = state;
              }
            },
            new LinkClient.Listener() {
              public boolean key(String key) {
                return true;
              }

              public void welcome(String name, String open, List<String> accepts) {}

              public void connection(boolean up, String why) {}

              public void say(long n, String to, String call, String text, long at, boolean late) {}

              public boolean insert(long n, String to, String title, String text, long at) {
                return true;
              }

              public void done(String to) {}

              public void failed(String to, String why, boolean again) {
                feed.lost(to, why);
              }

              public void state(String to, String what, String why) {
                if (what.equals("delivered")) feed.goesOn(to);
              }

              public void arrived(JSONObject said, long made) {}

              public boolean stays(JSONObject said, long made, String why) {
                return true;
              }

              public void meeting(String id, String why) {
                if (why == null) feed.arrived(id);
                else feed.lost(id, why);
              }

              public void page(String meeting, String file, String open) {
                shown.add(feed.page(meeting, file, open));
              }
            },
            () -> System.nanoTime() / 1_000_000);
  }

  private void say(String speaker, String text, int min) {
    t.add(new LiveTranscript.Turn(speaker, text, at(min)));
  }

  private void follow() throws IOException {
    feed.follow(t, 0);
    server.until("meeting started");
  }

  private void arrived() {
    until("everything there", () -> !client.going(t.meeting.id));
  }

  private List<String> parts() {
    List<String> out = new ArrayList<>();
    for (String s : server.story()) if (s.startsWith("part ")) out.add(s);
    return out;
  }

  private int files;

  /** A page comes (html null: its file is gone already), and is known here. */
  private void page(String meeting, String html, String open) {
    int before = shown.size();
    server.page(meeting, "page-" + ++files, html, open);
    until("the news of the page", () -> shown.size() > before);
  }

  private void failed(int part, String why) {
    server.item(FakeLink.json("t", "failed", "to", server.taken("transcript").get(part).optString("id"), "why", why, "again", true));
  }

  @Test
  public void followingStartsNowAndWhatIsNewGoesEveryThreeMinutes() throws Exception {
    say("A", "Before you let it follow.", 0);
    follow();
    JSONObject start = server.taken("meeting").get(0);
    assertEquals("Meeting, Tue 8 Dec, 14:00", start.optString("title"));
    assertTrue("nobody's name is made up", start.isNull("user"));
    assertEquals(ID, Meeting.transcriptOf(start.optString("meeting")));
    now = at(4);
    assertFalse("nothing was said since", feed.due(t));
    say("A", "Let us plan the release.", 4);
    say("B", "Friday works.", 5);
    assertTrue(feed.due(t));
    feed.send(ID, false, null);
    server.until("part 1: Speaker A, 14:04: Let us plan the release.\n\nSpeaker B, 14:05: Friday works.");
    say("A", "Good.", 6);
    now = at(6);
    assertFalse("not three minutes yet", feed.due(t));
    now = at(7);
    assertTrue(feed.due(t));
  }

  @Test
  public void sendNowTakesTheWordsStillBeingSpokenAndGoesAlsoWithNothingNew() throws Exception {
    follow();
    say("A", "Who can do it?", 1);
    now = at(2);
    feed.send(ID, true, new LiveTranscript.Partial("1:1", "B", "can you look up the"));
    feed.send(ID, true, null);
    arrived();
    assertEquals(List.of("part 1 now: Speaker A, 14:01: Who can do it?\n\nSpeaker B, 14:02 (still speaking): can you look up the", "part 2 now: "), parts());
  }

  @Test
  public void aPartThatDidNotReachTheAssistantGoesAgainWithTheNextAndNothingElseTwice() throws Exception {
    follow();
    say("A", "One.", 1);
    feed.send(ID, true, null);
    say("A", "Two.", 2);
    feed.send(ID, false, null);
    arrived();
    failed(0, "the agent is away.");
    until("the failure shown", () -> !feed.error(ID).isEmpty());
    assertEquals("Something went wrong with the last part for Ada: the agent is away. It goes again with the next one.", feed.error(ID));
    now = at(4);
    assertTrue(feed.due(t));
    say("B", "Three.", 4);
    feed.send(ID, false, null);
    server.until("part 3 now: Speaker A, 14:01: One.\n\nSpeaker B, 14:04: Three.");
    until("the failure is over", () -> feed.error(ID).isEmpty());
    now = at(8);
    assertFalse(feed.due(t));
  }

  @Test
  public void aRefusedPartIsShownAndGoesWithTheEnd() throws Exception {
    follow();
    server.refuse = f -> f.optString("t").equals("transcript") ? "not like this" : null;
    say("A", "One.", 1);
    feed.send(ID, false, null);
    until("shown", () -> feed.error(ID).contains("with the last part for Ada: not like this"));
    server.refuse = f -> null;
    feed.end(ID);
    server.until("meeting ended");
    assertEquals(List.of("meeting started", "part 2: Speaker A, 14:01: One.", "meeting ended"), server.story());
  }

  @Test
  public void withoutAConnectionThePartsWaitInOrderAndTheScreenSaysSo() throws Exception {
    follow();
    server.down = true;
    server.cut();
    say("A", "One.", 1);
    feed.send(ID, false, null);
    say("A", "Two.", 2);
    feed.send(ID, false, null);
    until("why it waits", () -> !feed.trouble(t.meeting).isEmpty());
    assertTrue(feed.sending(t.meeting));
    server.down = false;
    arrived();
    assertEquals(List.of("part 1: Speaker A, 14:01: One.", "part 2: Speaker A, 14:02: Two."), parts());
  }

  @Test
  public void theEndGoesOnceAfterTheRest() throws Exception {
    follow();
    say("A", "Last words.", 1);
    feed.end(ID);
    feed.end(ID);
    server.until("meeting ended");
    assertEquals(List.of("meeting started", "part 1: Speaker A, 14:01: Last words.", "meeting ended"), server.story());
    assertFalse(Meeting.followed(t));
    assertThrows(IOException.class, () -> feed.send(ID, true, null));
  }

  @Test
  public void aLastPartThatDidNotGetThereIsToldAndCanBeSentAgain() throws Exception {
    follow();
    say("A", "Last words.", 1);
    feed.end(ID);
    arrived();
    t = null; // Over: only the file is left.
    failed(0, "the agent is away");
    until("the notice", () -> !problems.isEmpty());
    assertEquals("Ada couldn't finish the meeting: the agent is away.", problems.get(0));
    assertEquals("the agent is away", store.load(ID).meeting.again);
    feed.again(ID);
    until("again", () -> server.taken("meeting").size() == 3);
    assertEquals(List.of("meeting started", "part 1: Speaker A, 14:01: Last words.", "meeting ended", "part 2: Speaker A, 14:01: Last words.", "meeting ended"), server.story());
    assertEquals("", store.load(ID).meeting.again);
    assertEquals("", feed.error(ID));
  }

  @Test
  public void theEndOfAMeetingTheAppWasStoppedInGoesAtTheNextStart() throws Exception {
    follow();
    server.down = true;
    server.cut();
    say("A", "On its way when it stopped.", 1);
    feed.send(ID, false, null);
    say("B", "Written down only.", 2);
    store.save(t);
    client.stop();
    t = null;
    server.down = false;
    open();
    feed.end(ID);
    server.until("meeting ended");
    assertEquals(List.of("meeting started", "part 1: Speaker A, 14:01: On its way when it stopped.", "part 2: Speaker B, 14:02: Written down only.", "meeting ended"), server.story());
  }

  @Test
  public void thePageIsFetchedAndItsAddressKeptOnlyIfItIsHttps() throws Exception {
    follow();
    String meeting = t.meeting.id;
    assertFalse(feed.fetches(ID, false));
    page(meeting, "<h1>Release</h1>", "https://pages.example/1");
    assertTrue(feed.fetches(ID, true));
    assertTrue(feed.fetch(ID));
    assertFalse(feed.fetches(ID, false));
    assertEquals("<h1>Release</h1>", pages.get(ID));
    assertEquals("https://pages.example/1", store.load(ID).meeting.open);
    page(meeting, "<h1>Two</h1>", "file:///etc/hosts");
    assertTrue(feed.fetch(ID));
    assertEquals("", store.load(ID).meeting.open);
    page(meeting, "x".repeat(Meeting.PAGE_MAX + 1), null);
    assertFalse(feed.fetch(ID));
    assertFalse("it isn't tried again", feed.fetches(ID, false));
    assertTrue(feed.error(ID).contains("larger than 2 MB"));
    // Of another meeting, a deleted transcript, or a name that is a path: nothing happens.
    for (String id : new String[] {ID + "-manother0000000x", "20200101-000000-mabcdefghijkmnop", "../../evil"}) page(id, "<p>", null);
    assertFalse(feed.fetches(ID, false));
    page(meeting, "<h1>Three</h1>", null);
    assertTrue(feed.fetch(ID));
    assertEquals("", feed.error(ID));
    assertEquals(Map.of(ID, "<h1>Three</h1>"), pages);
  }

  @Test
  public void aPageThatCannotBeFetchedIsTriedAgainAndShownIfItStaysSo() throws Exception {
    follow();
    page(t.meeting.id, "<p>1", null);
    server.fileStatus = 500;
    assertFalse(feed.fetch(ID));
    assertFalse("not at once", feed.fetches(ID, true));
    assertTrue(feed.fetches(ID, false));
    assertEquals("it may just be the line", "", feed.error(ID));
    now += 2_000;
    assertTrue(feed.fetches(ID, true));
    feed.fetch(ID);
    now += 5_000;
    feed.fetch(ID);
    assertEquals("The new meeting page couldn't be fetched: HTTP 500. It is tried again by itself.", feed.error(ID));
    feed.hurry(); // The connection came back.
    assertTrue(feed.fetches(ID, true));
    server.fileStatus = 0;
    assertTrue(feed.fetch(ID));
    assertEquals("", feed.error(ID));
    assertEquals(Map.of(ID, "<p>1"), pages);
  }

  @Test
  public void aPageThatIsGoneMeansANewerOneIsComing() throws Exception {
    follow();
    page(t.meeting.id, null, null);
    assertFalse(feed.fetch(ID));
    assertFalse(feed.fetches(ID, false));
    assertEquals("", feed.error(ID));
    page(t.meeting.id, "<p>2", null);
    assertTrue(feed.fetch(ID));
  }

  @Test
  public void aPageNotFetchedYetIsFetchedAfterARestartAndOneThatCannotBeStoredAgainLater() throws Exception {
    follow();
    page(t.meeting.id, "<p>1", null);
    client.stop();
    t = null;
    open();
    assertTrue(feed.fetches(ID, true));
    full = true;
    assertFalse(feed.fetch(ID));
    assertEquals("A new meeting page came, but it couldn't be saved: no space left. It is tried again by itself.", feed.error(ID));
    assertTrue(feed.fetches(ID, false));
    full = false;
    now += 5_000;
    assertTrue(feed.fetch(ID));
    assertEquals("", feed.error(ID));
    assertEquals(Map.of(ID, "<p>1"), pages);
  }

  @Test
  public void aPageWhoseNewsCannotBeNotedOnAFullDiskIsFetchedOnceThereIsRoomAndOnlyOnce() throws Exception {
    follow();
    store.save(t);
    t = null; // A past meeting, read from its file each time.
    String meeting = store.load(ID).meeting.id;
    full = true;
    page(meeting, "<p>1", "https://pages.example/1");
    assertFalse(feed.fetch(ID));
    assertTrue(feed.error(ID).contains("couldn't be saved"));
    full = false;
    now += 2_000;
    assertTrue(feed.fetches(ID, true));
    assertTrue(feed.fetch(ID));
    assertEquals(Map.of(ID, "<p>1"), pages);
    assertEquals("https://pages.example/1", store.load(ID).meeting.open);
    assertFalse(feed.fetches(ID, false));
  }

  @Test
  public void aDeletedTranscriptIsNotBroughtBackByItsPage() throws Exception {
    follow();
    store.save(t);
    t = null;
    page(store.load(ID).meeting.id, "<p>1", null);
    Thread fetch = new Thread(() -> feed.fetch(ID));
    feed.delete(ID, () -> {
      fetch.start(); // While it's being deleted.
      store.remove(ID);
    });
    fetch.join(20_000);
    assertFalse(feed.fetches(ID, false));
    assertFalse(store.exists(ID));
    assertEquals(Map.of(), pages);
  }

  @Test
  public void aPageOfTheLinkBeforeIsNotAskedForAtTheNewOne() throws Exception {
    follow();
    page(t.meeting.id, "<p>1", null);
    host = "one.example#2";
    assertFalse(feed.fetch(ID));
    assertFalse(feed.fetches(ID, false));
    assertEquals(Map.of(), pages);
  }

  @Test
  public void followedAgainWhatDidNotGetThereGoesWithTheFirstPartAlsoIfItIsKnownOnlyLater() throws Exception {
    follow();
    say("A", "One.", 1);
    feed.send(ID, false, null);
    say("A", "Two.", 2);
    feed.send(ID, false, null);
    arrived();
    failed(0, "away");
    until("the first failed", () -> !feed.error(ID).isEmpty());
    feed.end(ID); // Its words went again with the end's part; the second fails only later.
    arrived();
    String first = t.meeting.id;
    feed.follow(t, 0);
    until("begun again", () -> server.taken("meeting").size() == 3);
    assertNotEquals(first, t.meeting.id);
    failed(1, "it stopped");
    until("known", () -> feed.error(ID).contains("with the last part for Ada: it stopped"));
    now = at(6);
    assertTrue(feed.due(t));
    feed.send(ID, false, null);
    arrived();
    assertEquals("part 1: Speaker A, 14:02: Two.", parts().get(3));
    // The end of the earlier one fails: it isn't this one's.
    server.item(FakeLink.json("t", "failed", "to", server.taken("meeting").get(1).optString("id"), "why", "too late", "again", true));
    server.item(FakeLink.json("t", "failed", "to", server.taken("transcript").get(3).optString("id"), "why", "this one", "again", true));
    until("the later one shown", () -> feed.error(ID).contains("this one"));
    assertEquals("", t.meeting.again);
    assertEquals(List.of(), problems);
  }

  @Test
  public void sendAgainOnAFullDiskLeavesTheMeetingUnfinishedToTryOnceMore() throws Exception {
    follow();
    say("A", "Last words.", 1);
    feed.end(ID);
    arrived();
    failed(0, "away");
    until("the notice", () -> !problems.isEmpty());
    t = null; // Only the file is left.
    full = true;
    assertThrows(IOException.class, () -> feed.again(ID));
    assertFalse(Meeting.followed(store.load(ID)));
    assertEquals("away", store.load(ID).meeting.again);
    full = false;
    feed.again(ID);
    until("again", () -> server.taken("meeting").size() == 3);
    assertEquals("part 2: Speaker A, 14:01: Last words.", parts().get(1));
    assertEquals("", feed.error(ID));
  }

  @Test
  public void aPageIsKeptToItself() {
    String own = "<!--><script>first()</script>-->" + "<!-- x -->".repeat(50) + "<html><head><title>T</title>", page = Meeting.alone(own);
    assertTrue("nothing of the page comes before it", page.startsWith("<!DOCTYPE html><meta http-equiv=\"Content-Security-Policy\" content=\"default-src 'none'"));
    assertTrue(page.endsWith(own));
    assertTrue(Meeting.alone("<p>a<LINK rel=dns-prefetch href=//x.example><linker><iframe/srcdoc=x>").endsWith("<p>a<x-LINK rel=dns-prefetch href=//x.example><linker><x-iframe/srcdoc=x>"));
  }

  @Test
  public void aPageWithScriptsIsKnownAsOne() {
    for (String with : new String[] {"<script>x()</script>", "<SCRIPT src=x>", "<body onload=\"x()\">", "<p class='a'onclick = x()>", "<a href=\"javascript:x()\">"}) assertTrue(with, Meeting.scripted("<h1>T</h1>" + with));
    for (String without : new String[] {"<p>On Monday: one = two", "<p>&lt;script&gt;", "<a href=\"https://x.example/on=1\">on</a>".replace("/on=", "/an="), "<style>p{}</style>"}) assertFalse(without, Meeting.scripted(without));
  }

  @Test
  public void nobodyFollowsWhereNoMeetingsAreTaken() {
    takes = false;
    assertEquals("Ada doesn't take meetings.", assertThrows(IOException.class, () -> feed.follow(t, 0)).getMessage());
    assertNull(t.meeting);
  }

  @Test
  public void aChangedLinkEndsItAndSaysSo() throws Exception {
    follow();
    say("A", "One.", 1);
    host = "two.example";
    assertThrows(IOException.class, () -> feed.send(ID, true, null));
    assertFalse(Meeting.followed(t));
    assertTrue(feed.error(ID).startsWith("The link was changed"));
  }

  @Test
  public void theMeetingIsKeptWithItsTranscriptAndOneOfAnOlderAppShowsItsPageOnly() throws Exception {
    LiveTranscript.Transcript second = new LiveTranscript.Transcript(ID + "-2", at(0));
    t = second; // Started within the same second as another.
    follow();
    say("A", "One.", 1);
    feed.send(t.id, true, null);
    Meeting.Kept k = store.load(second.id).meeting;
    assertEquals(second.id, Meeting.transcriptOf(k.id));
    assertEquals(t.meeting.json().toString(), k.json().toString());
    Meeting.Kept old = Meeting.Kept.from(new JSONObject("{\"threadId\":\"x\",\"sent\":3,\"artifact\":\"https://pages.example/old\"}"));
    assertFalse(old.followed());
    assertEquals("https://pages.example/old", old.open);
  }

  @Test
  public void anAssistantThatGoesOnAfterAllTakesTheFailureAway() throws Exception {
    follow();
    say("A", "One.", 1);
    feed.send(ID, true, null);
    arrived();
    failed(0, "it stopped");
    until("shown", () -> !feed.error(ID).isEmpty());
    server.state(server.taken("transcript").get(0).optString("id"), "delivered", null);
    until("over", () -> feed.error(ID).isEmpty());
    now = at(4);
    assertFalse("nothing is sent twice", feed.due(t));
  }

  @Test
  public void anEndTheAssistantDidNotFinishIsToldAgainAlone() throws Exception {
    follow();
    say("A", "One.", 1);
    feed.end(ID);
    arrived();
    server.item(FakeLink.json("t", "failed", "to", server.taken("meeting").get(1).optString("id"), "why", "it stopped", "again", true));
    until("the notice", () -> !problems.isEmpty());
    feed.again(ID);
    until("again", () -> server.taken("meeting").size() == 3);
    assertEquals(1, parts().size());
  }

  @Test
  public void whatStoppedForOneReasonIsOverWithItAndAnotherPartStillGoes() throws Exception {
    follow();
    say("A", "One.", 1);
    feed.send(ID, false, null);
    say("A", "Two.", 2);
    feed.end(ID);
    arrived();
    String end = server.taken("meeting").get(1).optString("id");
    failed(0, "never got there");
    failed(1, "it stopped");
    server.item(FakeLink.json("t", "failed", "to", end, "why", "it stopped", "again", true));
    until("all told", () -> t.meeting.again.equals("it stopped"));
    until("two reasons, two notices", () -> problems.size() == 2);
    server.state(end, "delivered", null);
    until("the first is left", () -> t.meeting.again.equals("never got there"));
    assertEquals("Ada couldn't finish the meeting: never got there.", feed.error(ID));
    feed.again(ID);
    until("again", () -> server.taken("meeting").size() == 3);
    assertEquals("only what is missing", "part 3: Speaker A, 14:01: One.", parts().get(2));
  }

  @Test
  public void aSendNowWithNothingNewThatWasLostGoesAgainAsOne() throws Exception {
    follow();
    feed.send(ID, true, null);
    arrived();
    failed(0, "away");
    until("shown", () -> !feed.error(ID).isEmpty());
    now = at(4);
    assertTrue(feed.due(t));
    feed.send(ID, false, null);
    arrived();
    assertEquals(List.of("part 1 now: ", "part 2 now: "), parts());
  }
}
