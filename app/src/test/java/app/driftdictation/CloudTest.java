package app.driftdictation;

import static org.junit.Assert.*;

import org.json.JSONObject;
import org.junit.Test;

/** Cloud mode without a phone: links, what the server's codes mean, and the beta's update list. */
public class CloudTest {
  @Test
  public void links() {
    assertEquals(new Cloud.Link("cloud.example.org", "abc-1", ""), Cloud.Link.parse(" dictate-delegate-beta://cloud?host=cloud.example.org&invite=abc-1 "));
    assertEquals(new Cloud.Link("cloud.example.org", "", "x_9"), Cloud.Link.parse("dictate-delegate-beta://cloud?host=Cloud.example.org&code=x_9"));
    assertEquals(new Cloud.Link("cloud.example.org", "abc", ""), Cloud.Link.parse("https://cloud.example.org/join#abc"));
    assertEquals(new Cloud.Link("cloud.example.org", "", "abc"), Cloud.Link.parse("https://cloud.example.org/signin#abc"));
    for (String no :
        new String[] {
          "", "abc", null, "https://cloud.example.org/join", "https://cloud.example.org/other#abc", "http://cloud.example.org/join#abc", "dictate-delegate-beta://cloud?host=a.org",
          "dictate-delegate-beta://cloud?host=a.org@evil.org&code=x", "dictate-delegate-beta://cloud?host=a.org/x&code=x", "dictate-delegate-beta://a.org/x#key", "dictate-delegate-beta://cloud?host=a.org&code=x&invite=y"
        }) assertNull(String.valueOf(no), Cloud.Link.parse(no));
    // Another app's scheme with "cloud" is an assistant's link with a key, not a sign-in.
    assertNotNull(LinkClient.Address.parse(BuildConfig.SCHEME + "://cloud.example.org/link#key"));
  }

  @Test
  public void onlyHttpsExceptToThisPhone() {
    assertEquals("https://a.org/v1/x", Cloud.url("a.org", "/v1/x", "http"));
    assertEquals("wss://a.org/v1/x", Cloud.url("a.org", "/v1/x", "ws"));
    assertEquals("ws://127.0.0.1:8801/v1/x", Cloud.url("127.0.0.1:8801", "/v1/x", "ws"));
    assertEquals("https://127.0.0.1.evil.org/", Cloud.url("127.0.0.1.evil.org", "/", "http"));
  }

  @Test
  public void codes() {
    assertEquals("no_credit", Cloud.codeOf("{\"error\":{\"code\":\"no_credit\",\"message\":\"x\"}}"));
    assertEquals("a service's own code is a number", "", Cloud.codeOf("{\"error\":{\"code\":402,\"message\":\"x\"}}"));
    assertEquals("", Cloud.codeOf("<html>"));
    for (String c : new String[] {"no_credit", "cloud_limit", "signed_out", "blocked", "not_allowed", "too_large"}) assertTrue(c, Cloud.fatal(c));
    for (String c : new String[] {"", "busy", "provider_down", "provider_refused"}) assertFalse(c, Cloud.fatal(c));
    for (String c : new String[] {"no_credit", "cloud_limit", "signed_out", "too_many_live", "provider_down"}) assertFalse("said in words, not as a code: " + c, Cloud.words(c, "").contains(c));
  }

  @Test
  public void updates() throws Exception {
    JSONObject list = new JSONObject("{\"android\":{\"version\":\"0.2.0\",\"url\":\"app-0.2.0.apk\",\"sha256\":\"" + "a".repeat(64) + "\"}}");
    Updates.Release r = Updates.betaRelease(list, "https://a.org/beta/latest.json");
    assertEquals("https://a.org/beta/app-0.2.0.apk", r.apkUrl());
    assertEquals("a".repeat(64), Updates.expectedSha("", r.apkName(), r.digest()));
    assertNull(Updates.betaRelease(new JSONObject("{\"mac\":{}}"), "https://a.org/beta/latest.json"));
    list.getJSONObject("android").put("url", "https://evil.org/x.apk");
    assertThrows(java.io.IOException.class, () -> Updates.betaRelease(list, "https://a.org/beta/latest.json"));
  }
}
