package app.driftdictation;

/**
 * What waits for a call (a failure report to the chief, technical data for Desk, Send everything):
 * it goes once the call has been quiet for QUIET_MS, or, should it never be quiet (a TV), once it
 * waited its longest: then at the first moment no message or reply is on its way in the call, which
 * comes first. (Sound being written down doesn't hold it any more then: with a TV there's always some.)
 */
final class CallWait {
  private CallWait() {}

  /** The call counts as quiet: this long nobody talked, nothing played, was written down or sent. */
  static final long QUIET_MS = 3 * 60_000;

  /** The longest wait of what goes to the chief, and of technical data with a problem in it. */
  static final long CHIEF_MS = 30 * 60_000, PROBLEM_MS = 15 * 60_000;

  /** While something is going on in the call: looked at again this soon. */
  static final long AGAIN_MS = 60_000;

  /** Once it waited its longest and a message or a reply is on its way: the first moment after it. */
  static final long SOON_MS = 5_000;

  /**
   * How long it still waits: 0, it goes now. quiet: how long the call has been quiet; working:
   * something of it is being written down, sent, waited for or played; onItsWay: a message or a reply
   * is; waited: how long it has waited for this call already; longest: the longest it may
   * (Long.MAX_VALUE: only a quiet call will do).
   */
  static long ms(long quiet, boolean working, boolean onItsWay, long waited, long longest) {
    if (waited >= longest) return onItsWay ? SOON_MS : 0;
    if (working) return AGAIN_MS;
    if (quiet >= QUIET_MS) return 0;
    return Math.max(5_000, Math.min(QUIET_MS - Math.max(0, quiet), longest - Math.max(0, waited)));
  }
}
