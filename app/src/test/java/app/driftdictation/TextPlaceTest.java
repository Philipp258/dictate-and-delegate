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
