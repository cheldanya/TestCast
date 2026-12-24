package io.github.cheldanya.testcast.dial;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.util.Log;
import android.view.Window;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.PermissionRequest;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceError;
import android.webkit.ConsoleMessage;

import androidx.webkit.ProxyConfig;
import androidx.webkit.ProxyController;
import androidx.webkit.WebViewFeature;

import io.github.cheldanya.testcast.runtime.ReceiverSettings;

import java.util.Locale;
import java.util.concurrent.Executor;

/**
 * YouTube DIAL receiver surface. Like the reference implementation, it loads
 * youtube.com/tv in an embedded TV WebView and forwards both DIAL payload parts.
 */
public final class YouTubeDialActivity extends Activity {
    public static final String EXTRA_PAYLOAD = "YOUTUBE_DIAL_PAYLOAD";
    public static final String EXTRA_ADDITIONAL_DATA_URL =
            "YOUTUBE_DIAL_ADDITIONAL_DATA_URL";

    private static final String TAG = "TestCast/YouTubeDIAL";
    private static volatile YouTubeDialActivity current;

    private WebView webView;
    private String lastLoadedUrl = "";

    public static boolean isRunning() {
        YouTubeDialActivity activity = current;
        return activity != null && !activity.isFinishing();
    }

    public static void startOrUpdate(Context context, String payload,
                                     String additionalDataUrl) {
        String safePayload = payload == null ? "" : payload;
        String safeAdditional = additionalDataUrl == null ? "" : additionalDataUrl;
        YouTubeDialActivity existing = current;
        if (existing != null && !existing.isFinishing()) {
            existing.runOnUiThread(() ->
                    existing.applyProxyThen(() ->
                            existing.loadDialArguments(safePayload, safeAdditional)));
            return;
        }

        Intent intent = new Intent(context, YouTubeDialActivity.class)
                .putExtra(EXTRA_PAYLOAD, safePayload)
                .putExtra(EXTRA_ADDITIONAL_DATA_URL, safeAdditional)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP
                        | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        context.getApplicationContext().startActivity(intent);
    }

    public static void stopCurrent() {
        YouTubeDialActivity activity = current;
        if (activity != null) {
            activity.runOnUiThread(activity::finish);
        }
    }

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        current = this;
        setVolumeControlStream(android.media.AudioManager.STREAM_MUSIC);
        Window window = getWindow();
        window.requestFeature(Window.FEATURE_NO_TITLE);
        window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN
                | WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED);
        window.setBackgroundDrawableResource(android.R.color.black);

        webView = new WebView(this);
        webView.setBackgroundColor(Color.BLACK);
        webView.setFocusable(true);
        webView.setFocusableInTouchMode(true);
        configureWebView();
        setContentView(webView);
        applyProxyThen(() -> loadDialArguments(getIntent()));
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyProxyThen(() -> loadDialArguments(intent));
    }

    private void configureWebView() {
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setDatabaseEnabled(true);
        settings.setAllowFileAccess(false);
        settings.setAllowContentAccess(false);
        settings.setJavaScriptCanOpenWindowsAutomatically(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_DEFAULT);
        // The TV page is desktop-sized; make WebView use the real display viewport
        // rather than its legacy 980 CSS-pixel layout viewport.
        settings.setUseWideViewPort(true);
        settings.setLoadWithOverviewMode(true);
        settings.setSupportZoom(false);
        settings.setBuiltInZoomControls(false);
        settings.setDisplayZoomControls(false);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_ALWAYS_ALLOW);
        }
        // Identify the embedded receiver as Android TV, not a Samsung/Tizen TV.
        // The old Tizen UA caused services to classify this separate DIAL surface
        // as a Samsung television even though the receiver is TestCast.
        settings.setUserAgentString(
                "Mozilla/5.0 (Linux; Android 14; Android TV) "
                + "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36");

        CookieManager cookies = CookieManager.getInstance();
        cookies.setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            cookies.setAcceptThirdPartyCookies(webView, true);
        }

        webView.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url,
                                      android.graphics.Bitmap favicon) {
                Log.i(TAG, "YouTube TV page started: " + safeUrl(url));
            }

            @Override
            public void onPageFinished(WebView view, String url) {
                Log.i(TAG, "YouTube TV page finished: " + safeUrl(url));
                CookieManager cookies = CookieManager.getInstance();
                cookies.flush();
                String youtubeCookies = cookies.getCookie("https://www.youtube.com");
                Log.i(TAG, "YouTube WebView cookie store flushed (session data is not cleared); "
                        + "cookieState=" + (youtubeCookies == null ? "empty"
                        : "present, chars=" + youtubeCookies.length()));
                applyVideoFit(view);
            }

            @Override
            public void onReceivedError(WebView view, int errorCode,
                                        String description, String failingUrl) {
                Log.e(TAG, "YouTube TV WebView error " + errorCode + ": "
                        + description + " at " + safeUrl(failingUrl));
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request,
                                        WebResourceError error) {
                if (request != null && request.isForMainFrame() && error != null) {
                    Log.e(TAG, "YouTube TV main-frame error " + error.getErrorCode()
                            + ": " + error.getDescription() + " at "
                            + safeUrl(request.getUrl().toString()));
                }
            }

            @Override
            public void onReceivedHttpError(WebView view, WebResourceRequest request,
                                            android.webkit.WebResourceResponse response) {
                if (request != null && response != null) {
                    Log.w(TAG, "YouTube TV HTTP " + response.getStatusCode()
                            + (request.isForMainFrame() ? " main-frame " : " resource ")
                            + safeUrl(request.getUrl().toString()));
                }
            }
        });
        webView.setWebChromeClient(new WebChromeClient() {
            @Override
            public void onPermissionRequest(PermissionRequest request) {
                for (String resource : request.getResources()) {
                    if (PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID.equals(resource)) {
                        request.grant(new String[]{
                                PermissionRequest.RESOURCE_PROTECTED_MEDIA_ID
                        });
                        return;
                    }
                }
                request.deny();
            }

            @Override
            public boolean onConsoleMessage(ConsoleMessage message) {
                if (message != null) {
                    Log.w(TAG, "YouTube TV JS " + message.messageLevel() + ": "
                            + message.message() + " (" + message.sourceId() + ":"
                            + message.lineNumber() + ")");
                }
                return true;
            }

            @Override
            public void onCloseWindow(WebView window) {
                finish();
            }
        });
    }

    /**
     * Keep the HTML5 video inside the physical WebView viewport. Some TV page
     * layouts assign a video element a desktop-sized box and clip its top-left
     * corner on non-1080p displays; contain + viewport bounds preserve the
     * source aspect ratio without cropping.
     */
    private void applyVideoFit(WebView view) {
        String script = "(function(){"
                + "var id='testcast-video-fit';"
                + "var style=document.getElementById(id);"
                + "if(!style){style=document.createElement('style');style.id=id;"
                + "document.documentElement.appendChild(style);}"
                + "style.textContent='video{object-fit:contain!important;"
                + "object-position:center center!important;max-width:100vw!important;"
                + "max-height:100vh!important;}';"
                + "function fit(){var videos=document.querySelectorAll('video');"
                + "for(var i=0;i<videos.length;i++){var v=videos[i];"
                + "v.style.setProperty('object-fit','contain','important');"
                + "v.style.setProperty('object-position','center center','important');"
                + "v.style.setProperty('max-width','100vw','important');"
                + "v.style.setProperty('max-height','100vh','important');}}"
                + "fit();"
                + "if(!window.__testcastVideoFitObserver && document.documentElement){"
                + "window.__testcastVideoFitObserver=new MutationObserver(fit);"
                + "window.__testcastVideoFitObserver.observe(document.documentElement,"
                + "{childList:true,subtree:true,attributes:true,attributeFilter:['style','class']});}"
                + "if(!window.__testcastVideoFitEvents){window.__testcastVideoFitEvents=true;"
                + "['resize','orientationchange','fullscreenchange'].forEach(function(e){"
                + "window.addEventListener(e,fit,true);});"
                + "document.addEventListener('loadedmetadata',fit,true);"
                + "document.addEventListener('seeked',fit,true);"
                + "document.addEventListener('playing',fit,true);}"
                + "var report=function(){var out={viewport:[innerWidth,innerHeight],"
                + "screen:[screen.width,screen.height],dpr:devicePixelRatio,videos:[]};"
                + "var list=document.querySelectorAll('video');"
                + "for(var i=0;i<list.length;i++){var r=list[i].getBoundingClientRect();"
                + "var ancestors=[],node=list[i];"
                + "for(var depth=0;node&&depth<5;depth++,node=node.parentElement){"
                + "var a=node.getBoundingClientRect(),cs=getComputedStyle(node);"
                + "ancestors.push({tag:node.tagName,id:node.id||'',"
                + "rect:[Math.round(a.x),Math.round(a.y),Math.round(a.width),Math.round(a.height)],"
                + "width:cs.width,height:cs.height,overflow:cs.overflow,position:cs.position});}"
                + "out.videos.push({intrinsic:[list[i].videoWidth,list[i].videoHeight],"
                + "rect:[Math.round(r.x),Math.round(r.y),Math.round(r.width),Math.round(r.height)],"
                + "fit:getComputedStyle(list[i]).objectFit,ancestors:ancestors});}"
                + "console.log('TestCast DIAL_VIDEO_GEOMETRY '+JSON.stringify(out));};"
                + "setTimeout(report,1000);setTimeout(report,4000);return 'installed';})()";
        view.evaluateJavascript(script,
                result -> Log.i(TAG, "YouTube video fit hook: " + result));
    }

    private void applyProxyThen(Runnable continuation) {
        ReceiverSettings settings = new ReceiverSettings(getApplicationContext());
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) {
            Log.w(TAG, "WebView proxy override unsupported by installed WebView provider");
            continuation.run();
            return;
        }
        Executor mainExecutor = command -> new android.os.Handler(
                android.os.Looper.getMainLooper()).post(command);
        try {
            ProxyController controller = ProxyController.getInstance();
            if (settings.isSocksProxyEnabled()) {
                String rule = "socks://" + settings.getSocksProxyHost()
                        + ":" + settings.getSocksProxyPort();
                ProxyConfig config = new ProxyConfig.Builder().addProxyRule(rule).build();
                controller.setProxyOverride(config, mainExecutor, () -> {
                    Log.i(TAG, "WebView SOCKS5 proxy active at "
                            + settings.getSocksProxyHost() + ":" + settings.getSocksProxyPort());
                    continuation.run();
                });
            } else {
                controller.clearProxyOverride(mainExecutor, () -> {
                    Log.i(TAG, "WebView proxy override cleared");
                    continuation.run();
                });
            }
        } catch (RuntimeException error) {
            Log.e(TAG, "Could not apply WebView proxy", error);
            continuation.run();
        }
    }

    public static void refreshProxyAndReload() {
        YouTubeDialActivity activity = current;
        if (activity == null || activity.isFinishing()) return;
        activity.runOnUiThread(() -> activity.applyProxyThen(() -> {
            if (activity.webView != null) activity.webView.reload();
        }));
    }

    private void loadDialArguments(Intent intent) {
        if (intent == null) return;
        loadDialArguments(intent.getStringExtra(EXTRA_PAYLOAD),
                intent.getStringExtra(EXTRA_ADDITIONAL_DATA_URL));
    }

    private void loadDialArguments(String payload, String additionalDataUrl) {
        if (webView == null) return;
        StringBuilder url = new StringBuilder("https://www.youtube.com/tv");
        String first = stripLeadingSeparators(payload);
        String second = stripLeadingSeparators(additionalDataUrl);
        if (!first.isEmpty() || !second.isEmpty()) {
            url.append('?');
            if (!first.isEmpty()) url.append(first);
            if (!first.isEmpty() && !second.isEmpty()) url.append('&');
            if (!second.isEmpty()) url.append(second);
        }

        String target = url.toString();
        if (target.equalsIgnoreCase(lastLoadedUrl)) return;
        lastLoadedUrl = target;
        Log.i(TAG, "Loading DIAL TV URL: " + safeUrl(target));
        webView.loadUrl(target);
    }

    private static String stripLeadingSeparators(String value) {
        if (value == null) return "";
        String result = value.trim();
        while (result.startsWith("?") || result.startsWith("&")) {
            result = result.substring(1);
        }
        return result;
    }

    private static String safeUrl(String value) {
        if (value == null) return "";
        try {
            java.net.URI uri = java.net.URI.create(value);
            String query = uri.getRawQuery();
            return uri.getScheme() + "://" + uri.getHost()
                    + (query == null ? "" : "?<redacted>");
        } catch (RuntimeException error) {
            return value.toLowerCase(Locale.US).startsWith("https://")
                    ? "https://youtube.com/tv?<query>" : "<invalid-url>";
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (webView != null) webView.onResume();
    }

    @Override
    protected void onPause() {
        if (webView != null) webView.onPause();
        CookieManager.getInstance().flush();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        CookieManager.getInstance().flush();
        if (webView != null) {
            webView.stopLoading();
            webView.loadUrl("about:blank");
            webView.removeAllViews();
            webView.destroy();
            webView = null;
        }
        if (current == this) current = null;
        super.onDestroy();
    }
}
