package app.driftdictation;

/** The app's process: starts the network log before any activity, service or receiver runs. */
public final class App extends android.app.Application {
  /** How long an idle connection is kept for reuse (Android's default: 5 minutes). */
  static final String KEEP_ALIVE_MS = "30000";

  static {
    // A kept-alive connection the network forgot while idle (a router's or carrier's NAT) is
    // answered with a reset when the next request reuses it: the first request after a pause
    // failed within a round trip (OpenRouter). Android's connection pool reads this once, at
    // the process's first request, so it's set before any code here runs.
    System.setProperty("http.keepAliveDuration", KEEP_ALIVE_MS);
  }

  @Override
  public void onCreate() {
    super.onCreate();
    Cloud.init(this);
    Telemetry.install(this);
    NetState.install(this);
    // Notes not at their assistant yet, and failures not reported: a try soon, once there's a network.
    new Thread(
            () -> {
              I18n.init(this);
              CallLeftovers.adopt(this); // What a call left that the app was killed in.
              Link.started(this); // It tells that such a call is over.
              DictationService.settleNothing(this);
              ChatHub.get(this).recover();
              OldTranscripts.bring(this);
              Outbox.kick(this);
            },
            "outbox-start")
        .start();
  }
}
