package app.driftdictation;

import static org.junit.Assert.*;

import java.util.List;
import org.json.JSONArray;
import org.junit.Test;

/** The text's own place: what Insert and Copy take, and what stays in the chat. */
public class TextPlaceTest {
  private static Chat.Item said(Chat c, Chat.Who who, int number, String text, int to, String request) {
    Chat.Item i = new Chat.Item();
    i.who = who;
    i.number = number;
    i.text = text;
    i.handedTo = to;
    i.request = request;
    return c.add(i);
  }

  private static Chat.Item me(Chat c, String text) {
    return said(c, Chat.Who.ME, 0, text, Chat.NOBODY, "");
  }

  private static Chat.Item made(Chat c, int from, String request, boolean insert, String title, String text) {
    Chat.Item i = said(c, Chat.Who.ASSISTANT, from, text, Chat.NOBODY, request);
    i.insert = insert;
    i.title = title;
    return i;
  }

  @Test
  public void whatYouSaidIsOneRunningText() {
    Chat c = new Chat();
    me(c, "I'll be late. ");
    me(c, "Order a coffee.");
    assertEquals("I'll be late. Order a coffee.", c.mine(Chat::english));
    assertEquals(1, c.sheet(Chat::english).items.size());
    assertFalse(c.talk());
    Chat.Item gap = new Chat.Item();
    gap.who = Chat.Who.GAP;
    gap.from = 5;
    gap.to = 900;
    c.add(gap);
    me(c, "Thanks.");
    assertEquals("What isn't written down yet keeps its place", 3, c.sheet(Chat::english).items.size());
    assertEquals("I'll be late. Order a coffee. Thanks.", c.mine(Chat::english));
  }

  @Test
  public void aStrayWordOfSomebodyElseDoesNotLabelIt() {
    Chat c = new Chat();
    me(c, "I will be ten minutes late today so please order a coffee for me and one of those things.");
    said(c, Chat.Who.OTHER, 2, "Yes.", Chat.NOBODY, "");
    assertFalse(c.mine(Chat::english).contains("Person 2"));
    said(c, Chat.Who.OTHER, 2, "All right, I will do that, see you in a moment then.", Chat.NOBODY, "");
    assertTrue(c.mine(Chat::english).contains("Person 2: "));
    assertTrue(c.talk());
  }

  @Test
  public void anotherTextNeverReplacesWhatWasSaid() {
    Chat c = new Chat();
    said(c, Chat.Who.ME, 0, "The tap drips, make it an email.", Chat.BUILT_IN, "a");
    made(c, Chat.BUILT_IN, "a", false, "", "It's an email now.");
    Chat.Item mail = made(c, Chat.BUILT_IN, "a", true, "Email", "Dear Mr. Weber, the tap drips.");
    assertEquals(List.of(mail), c.texts());
    assertEquals("The tap drips, make it an email.", c.mine(Chat::english));
    Chat.Item mine = c.text(Chat.YOU, "", "Dear Anna, the tap drips.", mail.id, 9);
    assertEquals(2, c.texts().size());
    assertEquals("Dear Mr. Weber, the tap drips.", mail.text);
    assertSame("A change goes on in your own version", mine, c.text(Chat.YOU, "", "Dear Anna, it drips.", mine.id, 10));
    assertEquals(2, c.texts().size());
    c.text(Chat.YOU, "", "Another", 0, 11);
    assertEquals("From another version it's another one", 3, c.texts().size());
    Chat again = Chat.from(c.json());
    assertEquals("Email", again.texts().get(0).title);
    assertEquals("Dear Anna, it drips.", again.texts().get(1).text);
  }

  @Test
  public void aChangeByHandAloneIsNoChat() {
    Chat c = new Chat();
    me(c, "Hello there");
    c.text(Chat.YOU, "", "Hello there!", 0, 1);
    assertFalse(c.talk());
    assertTrue(c.anyWords());
  }

  @Test
  public void theSentenceThatCameWithAText() {
    Chat c = new Chat();
    said(c, Chat.Who.ME, 0, "One", Chat.BUILT_IN, "a");
    Chat.Item talk = made(c, Chat.BUILT_IN, "a", false, "", "Done."), text = made(c, Chat.BUILT_IN, "a", true, "One", "One.");
    said(c, Chat.Who.ME, 0, "Shorter", Chat.BUILT_IN, "b");
    Chat.Item alone = made(c, Chat.BUILT_IN, "b", true, "Two", "1.");
    assertSame(talk, ChatPlaces.along(c, text));
    assertNull(ChatPlaces.along(c, alone));
    assertNull(ChatPlaces.along(c, null));
  }

  /** Whatever was said is on the sheet, or in a message with a copy button. */
  @Test
  public void aMessageToAnAssistantIsNoText() {
    Chat c = new Chat();
    me(c, "I'll be late.");
    assertTrue(c.own());
    assertEquals("Said to nobody: it's on the sheet", "", c.message(c.items.get(0), Chat::english));
    c = new Chat();
    Chat.Item one = said(c, Chat.Who.ME, 0, "How long do I boil", 0, "a"), two = said(c, Chat.Who.ME, 0, "eggs?", 0, "a");
    Chat.Item first = made(c, 0, "a", false, "", "Six minutes."), second = made(c, 0, "a", false, "", "Seven for large ones.");
    assertFalse(c.own());
    assertFalse(c.notMade());
    assertEquals("One button for the message, at its end", "", c.message(one, Chat::english));
    assertEquals("How long do I boil eggs?", c.message(two, Chat::english));
    assertEquals("", c.message(first, Chat::english));
    assertEquals("Six minutes.\n\nSeven for large ones.", c.message(second, Chat::english));
    Chat.Item news = made(c, 0, "", false, "", "By the way.");
    assertEquals("By the way.", c.message(news, Chat::english));
    // Let go, and dictated since: that is the text, not what the assistant was asked.
    me(c, "Dear Anna,");
    me(c, "see you at ten.");
    assertTrue(c.own());
    assertEquals("Dear Anna, see you at ten.", c.mine(Chat::english));
    assertEquals("Dear Anna, see you at ten.", c.sheet(Chat::english).items.get(0).text);
    assertEquals("How long do I boil eggs?", c.message(two, Chat::english));
  }

  @Test
  public void severalPeoplesMessageSaysWhoSaidWhat() {
    Chat c = new Chat();
    said(c, Chat.Who.ME, 0, "Shall we meet at ten?", 0, "a");
    Chat.Item last = said(c, Chat.Who.OTHER, 2, "Ten is fine for me, at the station.", 0, "a");
    assertEquals("Me: Shall we meet at ten?\n\nPerson 2: Ten is fine for me, at the station.", c.message(last, Chat::english));
    assertEquals("", c.message(c.items.get(0), Chat::english));
  }

  @Test
  public void theLineThatHandsOverTheSoundIsNoText() {
    Chat c = new Chat();
    said(c, Chat.Who.ME, 0, "Shall we meet at ten?", 0, "a");
    said(c, Chat.Who.OTHER, 2, "Ten is fine for me, at the station.", 0, "a");
    made(c, 0, "a", true, "", "See you at ten.");
    said(c, Chat.Who.ME, 0, "The sound of this recording (0:20)", 0, "b").sound = true;
    assertEquals("Me: Shall we meet at ten?\n\nPerson 2: Ten is fine for me, at the station.", c.mine(Chat::english));
  }

  @Test
  public void aTextTheBuiltInOneCouldNotMakeIsStillYours() {
    Chat c = new Chat();
    Chat.Item i = said(c, Chat.Who.ME, 0, "It drips.", Chat.BUILT_IN, "a");
    i.sent = Chat.Sent.THERE;
    assertFalse(c.notMade());
    i.sent = Chat.Sent.FAILED;
    assertTrue(c.notMade());
    assertEquals("It drips.", c.mine(Chat::english));
    i.handedTo = 0;
    assertFalse("A message to a connected one has its button and can be sent again", c.notMade());
  }

  @Test
  public void whatWasDictatedStaysTheTextWhenItIsGivenAway() {
    Chat c = new Chat();
    said(c, Chat.Who.ME, 0, "How long do I boil eggs?", 0, "a");
    made(c, 0, "a", false, "", "Six minutes.");
    Chat.Item i = me(c, "Dear Anna, see you at ten.");
    assertTrue(c.ownLast());
    i.dictated = "b";
    i.handedTo = Chat.BUILT_IN;
    i.request = "b";
    i.sent = Chat.Sent.THERE;
    c = Chat.from(c.json());
    assertTrue(c.given());
    assertFalse(c.ownLast());
    assertEquals("Not the question from before", "Dear Anna, see you at ten.", c.mine(Chat::english));
    c.items.get(2).handedTo = 0;
    assertFalse("A message to a connected one", c.given());
  }

  @Test
  public void theTextIsWhatWasGivenLastWithItsMissingStretch() {
    Chat c = new Chat();
    said(c, Chat.Who.ME, 0, "First email.", Chat.BUILT_IN, "a").dictated = "a";
    made(c, Chat.BUILT_IN, "a", true, "First", "The first email.");
    said(c, Chat.Who.ME, 0, "Start.", Chat.BUILT_IN, "b").dictated = "b";
    Chat.Item gap = said(c, Chat.Who.GAP, 0, "", Chat.NOBODY, "");
    gap.dictated = "b";
    said(c, Chat.Who.ME, 0, "End.", Chat.BUILT_IN, "b").dictated = "b";
    assertEquals("Start. End.", c.mine(Chat::english));
    assertEquals("The hole is shown", 3, c.sheet(Chat::english).items.size());
    gap.who = Chat.Who.ME;
    gap.text = "Middle.";
    assertFalse("Written down later it isn't a text of its own", c.own());
    assertEquals("Start. Middle. End.", c.mine(Chat::english));
  }

  @Test
  public void aStretchKeepsItsTextWhoeverGetsItFirst() {
    Chat c = new Chat();
    Chat.Item words = said(c, Chat.Who.ME, 0, "Start.", 0, "a"), gap = said(c, Chat.Who.GAP, 0, "", Chat.NOBODY, "");
    words.dictated = gap.dictated = "a";
    assertFalse("All of it went to a connected one", c.own());
    gap.who = Chat.Who.ME;
    gap.text = "Middle.";
    assertTrue("Nobody has that yet", c.own());
    assertEquals("Middle.", c.mine(Chat::english));
    gap.who = Chat.Who.GAP;
    gap.text = "";
    words.handedTo = Chat.BUILT_IN; // Then Clean up.
    words.request = "b";
    assertEquals("Start.", c.mine(Chat::english));
    assertEquals("The hole is shown", 2, c.sheet(Chat::english).items.size());
    gap.who = Chat.Who.ME;
    gap.text = "Middle.";
    assertEquals("Start. Middle.", c.mine(Chat::english));
  }

  @Test
  public void aFailedMessageIsTheTextWithoutWhatOthersWereAsked() {
    Chat c = new Chat();
    said(c, Chat.Who.ME, 0, "How long do I boil eggs?", 0, "a");
    made(c, 0, "a", false, "", "Six minutes.");
    said(c, Chat.Who.ME, 0, "Dear Anna.", Chat.BUILT_IN, "b").sent = Chat.Sent.FAILED;
    assertEquals("Dear Anna.", c.mine(Chat::english));
    c.items.get(0).dictated = "a"; // A text from before, which only got talk back.
    assertEquals("Dear Anna.", c.mine(Chat::english));
  }

  @Test
  public void aStrayWordDoesNotLabelAMessage() {
    Chat c = new Chat();
    said(c, Chat.Who.ME, 0, "Please order a coffee for me and one of those almond things.", 0, "a");
    said(c, Chat.Who.OTHER, 2, "Yes.", 0, "a");
    Chat.Item end = said(c, Chat.Who.ME, 0, "And hurry.", 0, "a");
    assertEquals("Please order a coffee for me and one of those almond things. Yes. And hurry.", c.message(end, Chat::english));
  }

  @Test
  public void aStretchForAnAssistantIsInTheChat() {
    Chat c = new Chat();
    Chat.Item gap = new Chat.Item();
    gap.who = Chat.Who.GAP;
    gap.handedTo = 0;
    gap.request = "a";
    c.add(gap);
    assertTrue(c.talk());
    assertEquals("", c.message(gap, Chat::english));
  }

  @Test
  public void itIsCalledWhatItIs() {
    Chat c = new Chat();
    assertEquals(Chat.Kind.DICTATION, c.kind());
    me(c, "I'll be late today.");
    c.text(Chat.YOU, "", "I'll be late.", 0, 1);
    assertEquals(Chat.Kind.DICTATION, c.kind());
    said(c, Chat.Who.OTHER, 2, "All right, I will do that, see you then.", Chat.NOBODY, "");
    assertEquals(Chat.Kind.CONVERSATION, c.kind());
    said(c, Chat.Who.ME, 0, "Sum it up.", 0, "a");
    assertEquals(Chat.Kind.CHAT, c.kind());
  }

  private static BuiltIn.Part part(String answer, int n) {
    return BuiltIn.parts(answer, "Here.").get(n);
  }

  @Test
  public void anAnswerIsTakenApart() {
    String a = "I cleaned it up.\n<insert title=\"Email to Mr. Weber\">\nDear Mr. Weber,\n\nit drips.\n</insert>";
    assertEquals(2, BuiltIn.parts(a, "Here.").size());
    assertEquals(new BuiltIn.Part(false, "", "I cleaned it up."), part(a, 0));
    assertEquals(new BuiltIn.Part(true, "Email to Mr. Weber", "Dear Mr. Weber,\n\nit drips."), part(a, 1));
    assertEquals("Only a text", new BuiltIn.Part(false, "", "Here."), part("<insert>It drips.</insert>", 0));
    assertEquals(List.of(new BuiltIn.Part(false, "", "Six minutes.")), BuiltIn.parts("Six minutes.", "Here."));
    assertEquals("Cut off, nothing is lost", "It dri", part("Done. <insert title=\"A\">It dri", 1).text());
    assertEquals("Two texts", 3, BuiltIn.parts("Both. <insert title=\"A\">a</insert> <insert title=\"B\">b</insert>", "Here.").size());
    assertEquals("A quote in the title", "b", part("X <INSERT title='A \"B\"'>b</INSERT>", 1).text());
    assertEquals(0, BuiltIn.parts("<insert title=\"A\"></insert>", "Here.").size());
  }

  @Test
  public void aTemplateThatWasNotCheckedIsSaidFirst() {
    List<BuiltIn.Part> p = BuiltIn.without(BuiltIn.parts("Shorter now. <insert title=\"Mail\">Hello</insert>", "Here."), "No template.");
    assertEquals(2, p.size());
    assertEquals("No template.\n\nShorter now.", p.get(0).text());
    assertEquals("Hello", p.get(1).text());
    assertEquals("No template.", BuiltIn.without(List.of(new BuiltIn.Part(true, "", "Hello")), "No template.").get(0).text());
  }

  @Test
  public void theModelSeesItsTextsAndYourChange() throws Exception {
    Chat c = new Chat();
    said(c, Chat.Who.ME, 0, "The tap drips.", Chat.BUILT_IN, "a");
    made(c, Chat.BUILT_IN, "a", false, "", "Done.");
    Chat.Item t = made(c, Chat.BUILT_IN, "a", true, "Email", "It drips.");
    c.text(Chat.YOU, "", "It drips a lot.", t.id, 1);
    said(c, Chat.Who.ME, 0, "Shorter.", Chat.BUILT_IN, "b");
    JSONArray m = BuiltIn.messages(c, "b", Chat::english, new JSONArray());
    assertEquals(3, m.length());
    assertEquals("Done.\n<insert title=\"Email\">It drips.</insert>", m.getJSONObject(1).getString("content"));
    assertTrue(m.getJSONObject(2).getString("content"), m.getJSONObject(2).getString("content").contains("It drips a lot."));
    assertTrue(m.getJSONObject(2).getString("content").endsWith("Shorter."));
  }
}
