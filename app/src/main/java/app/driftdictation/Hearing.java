package app.driftdictation;

/** The live service, as SpeechLine is. Times are ms of the sound given to it. */
interface Hearing {
  void start();

  void audio(byte[] pcm, int length);

  /** Asked for something else from now on (Parts.hearing's want). */
  void renew();

  void finish();

  void drain();

  void resume();

  void networkChanged();

  void close();

  SpeechLine.State state();

  long written();

  long length();
}
