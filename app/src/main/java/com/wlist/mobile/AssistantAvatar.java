package com.wlist.mobile;

import android.content.Context;
import android.graphics.Color;
import android.net.Uri;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.Collections;

/** Offline Live2D stage. No page navigation, network access or JavaScript/native bridge. */
public final class AssistantAvatar extends FrameLayout {
    private static final String ORIGIN = "wlist-assistant.local";
    private final WebView web;
    private String model = "rice";
    private boolean speaking;
    private boolean loaded;

    public AssistantAvatar(Context context) {
        super(context);
        setContentDescription("WList 守盘助手动态形象");
        web = new WebView(context);
        web.setBackgroundColor(Color.TRANSPARENT);
        web.setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setDomStorageEnabled(false);
        settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        settings.setMediaPlaybackRequiresUserGesture(true);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) { return true; }
            @Override public boolean shouldOverrideUrlLoading(WebView view, String url) { return true; }
            @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
                Uri uri = request.getUrl();
                String path = uri.getPath();
                if (!"https".equals(uri.getScheme()) || !ORIGIN.equals(uri.getHost()) || path == null ||
                        path.contains("..") || path.contains("\\") || !"GET".equals(request.getMethod())) return blocked();
                try {
                    InputStream stream = getContext().getAssets().open("assistant" + path);
                    String mime = path.endsWith(".html") ? "text/html" : path.endsWith(".js") ? "application/javascript" :
                            path.endsWith(".json") ? "application/json" : path.endsWith(".png") ? "image/png" :
                            path.endsWith(".svg") ? "image/svg+xml" : "application/octet-stream";
                    return new WebResourceResponse(mime, "UTF-8", 200, "OK",
                            Collections.singletonMap("Cache-Control", "public, max-age=86400"), stream);
                } catch (Exception missing) { return blocked(); }
            }
            @Override public void onPageFinished(WebView view, String url) {
                loaded = true; update();
            }
        });
        addView(web, new FrameLayout.LayoutParams(-1, -1));
        web.loadUrl("https://" + ORIGIN + "/index.html");
    }

    private WebResourceResponse blocked() {
        return new WebResourceResponse("text/plain", "UTF-8", 403, "Blocked", Collections.emptyMap(), new ByteArrayInputStream(new byte[0]));
    }
    public void setModel(String key) {
        if (!key.matches("shizuku|tororo|hijiki|rice|hiyori")) key = "rice";
        if (key.equals(model)) return;
        model = key; update();
    }
    public void setSpeaking(boolean value) { speaking = value; update(); }
    private void update() {
        if (loaded) web.evaluateJavascript("window.WlistPet && WlistPet.setState(" + JSONObject.quote(model) + "," + speaking + ")", null);
    }
    public void resume() { web.onResume(); }
    public void pause() { web.onPause(); }
    public void destroy() { loaded = false; removeView(web); web.stopLoading(); web.destroy(); }
}
