package app.driftdictation;

import static app.driftdictation.I18n.tr;

import android.app.Activity;
import android.os.Bundle;
import android.view.WindowInsets;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.LinearLayout;
import java.io.File;

/** The page an assistant kept for a meeting (before 5.0): read from this phone, without scripts and without the network. */
public final class PageActivity extends Activity {
  static final String NOTE = "note";

  @Override
  public void onCreate(Bundle state) {
    super.onCreate(state);
    Ui.theme(this);
    I18n.init(this);
    Ui ui = new Ui(this);
    LinearLayout root = ui.vertical();
    root.setBackgroundColor(Ui.BG);
    root.setOnApplyWindowInsetsListener(
        (v, insets) -> {
          var i = insets.getInsets(WindowInsets.Type.systemBars());
          v.setPadding(i.left, i.top, i.right, i.bottom);
          return insets;
        });
    LinearLayout head = ui.horizontal();
    head.setPadding(ui.dp(16), 0, ui.dp(16), 0);
    head.addView(ui.back(tr("Back"), v -> finish()));
    root.addView(head);
    setContentView(root);
    try {
      File page = OldTranscripts.page(this, DictationService.load(this, String.valueOf(getIntent().getStringExtra(NOTE))));
      if (page == null) throw new java.io.IOException(tr("it can't be read"));
      WebView web = new WebView(this);
      WebSettings s = web.getSettings();
      // No scripts: one could send what was said out over WebRTC, which nothing else in a WebView stops.
      s.setJavaScriptEnabled(false);
      s.setAllowFileAccess(false);
      s.setAllowContentAccess(false);
      s.setBlockNetworkLoads(true);
      s.setDomStorageEnabled(false);
      web.setWebViewClient(
          new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
              return true; // Its links lead nowhere from here: an address can carry what was said.
            }

            @Override
            public boolean onRenderProcessGone(WebView view, android.webkit.RenderProcessGoneDetail detail) {
              finish();
              return true;
            }
          });
      root.addView(web, new LinearLayout.LayoutParams(-1, 0, 1));
      web.loadDataWithBaseURL(null, OldTranscripts.alone(OldTranscripts.read(page)), "text/html", "utf-8", null);
    } catch (Exception ex) { // No WebView on this phone, or it is switched off.
      LinearLayout box = ui.vertical();
      box.setPadding(ui.dp(20), ui.dp(12), ui.dp(20), 0);
      box.addView(ui.text(tr("The meeting page can't be shown on this phone: %1$s", String.valueOf(ex.getMessage())), 15, Ui.WARN));
      root.addView(box);
    }
  }
}
