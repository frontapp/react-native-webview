package com.reactnativecommunity.webview;

import android.annotation.SuppressLint;
import android.content.ClipDescription;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Process;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Base64OutputStream;
import android.view.ActionMode;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.View;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.core.view.inputmethod.EditorInfoCompat;
import androidx.core.view.inputmethod.InputConnectionCompat;
import androidx.core.view.inputmethod.InputContentInfoCompat;
import androidx.webkit.JavaScriptReplyProxy;
import androidx.webkit.WebMessageCompat;
import androidx.webkit.WebViewCompat;
import androidx.webkit.WebViewFeature;

import com.facebook.common.logging.FLog;
import com.facebook.react.bridge.Arguments;
import com.facebook.react.bridge.CatalystInstance;
import com.facebook.react.bridge.JavaScriptModule;
import com.facebook.react.bridge.LifecycleEventListener;
import com.facebook.react.bridge.ReactApplicationContext;
import com.facebook.react.bridge.WritableMap;
import com.facebook.react.bridge.WritableNativeArray;
import com.facebook.react.bridge.WritableNativeMap;
import com.facebook.react.uimanager.ThemedReactContext;
import com.facebook.react.uimanager.UIManagerHelper;
import com.facebook.react.uimanager.events.ContentSizeChangeEvent;
import com.facebook.react.uimanager.events.Event;
import com.facebook.react.uimanager.events.EventDispatcher;
import com.facebook.react.views.scroll.OnScrollDispatchHelper;
import com.facebook.react.views.scroll.ScrollEvent;
import com.facebook.react.views.scroll.ScrollEventType;
import com.reactnativecommunity.webview.events.TopCustomMenuSelectionEvent;
import com.reactnativecommunity.webview.events.TopKeyboardContentEvent;
import com.reactnativecommunity.webview.events.TopMessageEvent;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executor;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

public class RNCWebView extends WebView implements LifecycleEventListener {
    private static final long DEFAULT_KEYBOARD_CONTENT_MAX_BYTES = 25L * 1024 * 1024;
    private static final String KEYBOARD_CONTENT_ERROR_TOO_LARGE = "tooLarge";
    private static final String KEYBOARD_CONTENT_ERROR_READ_FAILED = "readFailed";
    private static final String KEYBOARD_CONTENT_ERROR_PERMISSION_DENIED = "permissionDenied";
    private static final String KEYBOARD_CONTENT_ERROR_UNSUPPORTED_TYPE = "unsupportedType";
    // Keep at most one read and two pending URI grants across WebViews.
    private static final Executor KEYBOARD_CONTENT_EXECUTOR = new ThreadPoolExecutor(
        1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(2));
    private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());
    private final AtomicReference<String[]> keyboardContentMimeTypes = new AtomicReference<>();
    private volatile long keyboardContentMaxBytes = DEFAULT_KEYBOARD_CONTENT_MAX_BYTES;

    protected @Nullable
    String injectedJS;
    protected @Nullable
    String injectedJSBeforeContentLoaded;
    protected static final String JAVASCRIPT_INTERFACE = "ReactNativeWebView";
    protected @Nullable
    RNCWebViewBridge fallbackBridge;
    protected @Nullable
    WebViewCompat.WebMessageListener bridgeListener = null;

    /**
     * android.webkit.WebChromeClient fundamentally does not support JS injection into frames other
     * than the main frame, so these two properties are mostly here just for parity with iOS & macOS.
     */
    protected boolean injectedJavaScriptForMainFrameOnly = true;
    protected boolean injectedJavaScriptBeforeContentLoadedForMainFrameOnly = true;

    protected boolean messagingEnabled = false;
    protected @Nullable
    String messagingModuleName;
    protected @Nullable
    RNCWebViewMessagingModule mMessagingJSModule;
    protected @Nullable
    RNCWebViewClient mRNCWebViewClient;
    protected boolean sendContentSizeChangeEvents = false;
    private OnScrollDispatchHelper mOnScrollDispatchHelper;
    protected boolean hasScrollEvent = false;
    protected boolean nestedScrollEnabled = false;
    protected ProgressChangedFilter progressChangedFilter;

    /**
     * WebView must be created with an context of the current activity
     * <p>
     * Activity Context is required for creation of dialogs internally by WebView
     * Reactive Native needed for access to ReactNative internal system functionality
     */
    public RNCWebView(ThemedReactContext reactContext) {
        super(reactContext);
        mMessagingJSModule = ((ThemedReactContext) this.getContext()).getReactApplicationContext().getJSModule(RNCWebViewMessagingModule.class);
        progressChangedFilter = new ProgressChangedFilter();
    }

    public void setIgnoreErrFailedForThisURL(String url) {
        mRNCWebViewClient.setIgnoreErrFailedForThisURL(url);
    }

    public void setBasicAuthCredential(RNCBasicAuthCredential credential) {
        mRNCWebViewClient.setBasicAuthCredential(credential);
    }

    public void setSendContentSizeChangeEvents(boolean sendContentSizeChangeEvents) {
        this.sendContentSizeChangeEvents = sendContentSizeChangeEvents;
    }

    public void setHasScrollEvent(boolean hasScrollEvent) {
        this.hasScrollEvent = hasScrollEvent;
    }

    public void setNestedScrollEnabled(boolean nestedScrollEnabled) {
        this.nestedScrollEnabled = nestedScrollEnabled;
    }

    public void setKeyboardContentMimeTypes(@Nullable String[] mimeTypes) {
        keyboardContentMimeTypes.set(mimeTypes);
    }

    /** Values that are not a positive number reset the cap to its 25 MB default. */
    public void setKeyboardContentMaxBytes(double maxBytes) {
        keyboardContentMaxBytes = maxBytes >= 1 && maxBytes < Long.MAX_VALUE
            ? (long) maxBytes
            : DEFAULT_KEYBOARD_CONTENT_MAX_BYTES;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        InputConnection inputConnection = super.onCreateInputConnection(outAttrs);
        AtomicReference<String[]> acceptedTypes = keyboardContentMimeTypes;
        String[] mimeTypes = acceptedTypes.get();
        if (inputConnection == null || mimeTypes == null || mimeTypes.length == 0) {
            return inputConnection;
        }

        EditorInfoCompat.setContentMimeTypes(outAttrs, mimeTypes);
        Context context = getContext().getApplicationContext();
        long maxBytes = keyboardContentMaxBytes;
        return InputConnectionCompat.createWrapper(inputConnection, outAttrs, (contentInfo, flags, opts) -> {
            String[] currentAcceptedTypes = acceptedTypes.get();
            Uri uri = contentInfo.getContentUri();
            // Consume rejected commits so the wrapped WebView cannot handle them a second time.
            if (!hasAcceptedMimeType(contentInfo.getDescription(), currentAcceptedTypes)) {
                postKeyboardContentError(KEYBOARD_CONTENT_ERROR_UNSUPPORTED_TYPE, "Unsupported keyboard content.", null, 0);
                return true;
            }
            if (!ContentResolver.SCHEME_CONTENT.equals(uri.getScheme()) || TextUtils.isEmpty(uri.getAuthority())) {
                postKeyboardPermissionDenied();
                return true;
            }

            boolean grantReadPermission = (flags & InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION) != 0;
            if (grantReadPermission) {
                try {
                    contentInfo.requestPermission();
                } catch (RuntimeException e) {
                    postKeyboardPermissionDenied();
                    return true;
                }
            }

            try {
                KEYBOARD_CONTENT_EXECUTOR.execute(() ->
                    readKeyboardContent(context, contentInfo, currentAcceptedTypes, maxBytes, grantReadPermission));
            } catch (RejectedExecutionException e) {
                if (grantReadPermission) {
                    releaseKeyboardPermission(contentInfo);
                }
                postKeyboardContentError(KEYBOARD_CONTENT_ERROR_READ_FAILED, "Too many pending keyboard images.", null, 0);
            }
            return true;
        });
    }

    private void postKeyboardPermissionDenied() {
        postKeyboardContentError(KEYBOARD_CONTENT_ERROR_PERMISSION_DENIED, "Could not obtain permission to read keyboard content.", null, 0);
    }

    private static void releaseKeyboardPermission(InputContentInfoCompat contentInfo) {
        try {
            contentInfo.releasePermission();
        } catch (RuntimeException e) {
            FLog.w("RNCWebView", "Could not release keyboard content permission.");
        }
    }

    /** Require a URI-specific grant, including for keyboards that pre-grant access on older Android versions. */
    private static boolean canReadKeyboardContent(Context context, Uri uri) {
        if (context.checkUriPermission(uri, Process.myPid(), Process.myUid(), Intent.FLAG_GRANT_READ_URI_PERMISSION)
                != PackageManager.PERMISSION_GRANTED) {
            return false;
        }
        ProviderInfo provider = context.getPackageManager().resolveContentProvider(uri.getAuthority(), 0);
        return provider != null && provider.applicationInfo.uid != Process.myUid();
    }

    private static boolean hasAcceptedMimeType(ClipDescription description, @Nullable String[] acceptedTypes) {
        for (int i = 0; i < description.getMimeTypeCount(); i++) {
            if (findAcceptedMimeType(description.getMimeType(i), acceptedTypes) != null) {
                return true;
            }
        }
        return false;
    }

    @Nullable
    private static String findAcceptedMimeType(@Nullable String mimeType, @Nullable String[] acceptedTypes) {
        if (mimeType == null || acceptedTypes == null) {
            return null;
        }

        for (String acceptedType : acceptedTypes) {
            if (ClipDescription.compareMimeTypes(mimeType, acceptedType)) {
                return mimeType;
            }
        }
        return null;
    }

    private void readKeyboardContent(Context context, InputContentInfoCompat contentInfo, @Nullable String[] acceptedTypes, long maxBytes, boolean releasePermission) {
        ByteArrayOutputStream dataUrl = new ByteArrayOutputStream();
        long size = 0;
        try {
            if (keyboardContentMimeTypes.get() != acceptedTypes) {
                return;
            }
            Uri uri = contentInfo.getContentUri();
            if (!canReadKeyboardContent(context, uri)) {
                postKeyboardPermissionDenied();
                return;
            }
            ContentResolver resolver = context.getContentResolver();
            // The keyboard declares the type in its description; trust the provider's type instead.
            String mimeType = findAcceptedMimeType(resolver.getType(uri), acceptedTypes);
            if (mimeType == null) {
                postKeyboardContentError(KEYBOARD_CONTENT_ERROR_UNSUPPORTED_TYPE, "Keyboard content is not of an accepted type.", null, 0);
                return;
            }

            dataUrl.write(("data:" + mimeType + ";base64,").getBytes(StandardCharsets.US_ASCII));
            try (InputStream input = resolver.openInputStream(uri);
                 Base64OutputStream output = new Base64OutputStream(dataUrl, Base64.NO_WRAP)) {
                if (input == null) {
                    throw new IOException("Content provider returned no stream.");
                }

                byte[] buffer = new byte[8192];
                int bytesRead;
                // Read at most one byte past the cap, which is enough to know the content is too large.
                while ((bytesRead = input.read(buffer, 0, (int) Math.min(buffer.length, maxBytes - size + 1))) != -1) {
                    size += bytesRead;
                    if (size > maxBytes) {
                        break;
                    }
                    output.write(buffer, 0, bytesRead);
                }
            }

            if (size > maxBytes) {
                postKeyboardContentError(KEYBOARD_CONTENT_ERROR_TOO_LARGE, "Keyboard content exceeds the " + maxBytes + " byte limit.", mimeType, size);
            } else {
                postKeyboardContentSuccess(dataUrl.toString(StandardCharsets.US_ASCII.name()), mimeType, size);
            }
        } catch (IOException | RuntimeException e) {
            postKeyboardContentError(KEYBOARD_CONTENT_ERROR_READ_FAILED, "Could not read keyboard content.", null, 0);
        } finally {
            if (releasePermission) {
                releaseKeyboardPermission(contentInfo);
            }
        }
    }

    private void postKeyboardContentSuccess(String dataUrl, String mimeType, long size) {
        WritableMap event = Arguments.createMap();
        event.putString("dataUrl", dataUrl);
        event.putString("mimeType", mimeType);
        event.putDouble("size", size);
        postKeyboardContentEvent(event);
    }

    /** `mimeType` and `size` are only known, and only sent, when the content is too large. */
    private void postKeyboardContentError(String errorCode, String error, @Nullable String mimeType, long size) {
        WritableMap event = Arguments.createMap();
        event.putString("errorCode", errorCode);
        event.putString("error", error);
        if (mimeType != null) {
            event.putString("mimeType", mimeType);
            event.putDouble("size", size);
        }
        postKeyboardContentEvent(event);
    }

    private void postKeyboardContentEvent(WritableMap event) {
        MAIN_HANDLER.post(() -> {
            int reactTag = RNCWebViewWrapper.getReactTagFromWebView(this);
            if (reactTag == View.NO_ID) {
                return;
            }

            ThemedReactContext reactContext = getThemedReactContext();
            EventDispatcher dispatcher = UIManagerHelper.getEventDispatcherForReactTag(reactContext, reactTag);
            if (dispatcher == null) {
                return;
            }

            dispatcher.dispatchEvent(new TopKeyboardContentEvent(UIManagerHelper.getSurfaceId(reactContext), reactTag, event));
        });
    }

    @Override
    public void onHostResume() {
        // do nothing
    }

    @Override
    public void onHostPause() {
        // do nothing
    }

    @Override
    public void onHostDestroy() {
        cleanupCallbacksAndDestroy();
    }

  float x1, x2, y1, y2, dx, dy;

    @Override
    public boolean onTouchEvent(MotionEvent event) {
        if (this.nestedScrollEnabled) {
            requestDisallowInterceptTouchEvent(true);
      return super.onTouchEvent(event);
    }
    switch (event.getAction()) {
      case (MotionEvent.ACTION_DOWN):
        x1 = event.getX();
        y1 = event.getY();
        break;

      case (MotionEvent.ACTION_MOVE):
        x2 = event.getX();
        y2 = event.getY();
        dx = x2 - x1;
        dy = y2 - y1;
        break;
        }

    final int eventPointerCount = event.getPointerCount();
    boolean isHorizontalPan = Math.abs(dx) > Math.abs(dy);
    requestDisallowInterceptTouchEvent(eventPointerCount == 2 || isHorizontalPan);
        return super.onTouchEvent(event);
    }

    @Override
    protected void onSizeChanged(int w, int h, int ow, int oh) {
        super.onSizeChanged(w, h, ow, oh);

        if (sendContentSizeChangeEvents) {
            dispatchEvent(
                    this,
                    new ContentSizeChangeEvent(
                            RNCWebViewWrapper.getReactTagFromWebView(this),
                            w,
                            h
                    )
            );
        }
    }

    protected @Nullable
    List<Map<String, String>> menuCustomItems;

    public void setMenuCustomItems(List<Map<String, String>> menuCustomItems) {
      this.menuCustomItems = menuCustomItems;
    }

    @Override
    public ActionMode startActionMode(ActionMode.Callback callback, int type) {
      if(menuCustomItems == null ){
        return super.startActionMode(callback, type);
      }

      return super.startActionMode(new ActionMode.Callback2() {
        @Override
        public boolean onCreateActionMode(ActionMode mode, Menu menu) {
          for (int i = 0; i < menuCustomItems.size(); i++) {
            menu.add(Menu.NONE, i, i, (menuCustomItems.get(i)).get("label"));
          }
          return true;
        }

        @Override
        public boolean onPrepareActionMode(ActionMode actionMode, Menu menu) {
          return false;
        }

        @Override
        public boolean onActionItemClicked(ActionMode mode, MenuItem item) {
          WritableMap wMap = Arguments.createMap();
          RNCWebView.this.evaluateJavascript(
            "(function(){return {selection: window.getSelection().toString()} })()",
            new ValueCallback<String>() {
              @Override
              public void onReceiveValue(String selectionJson) {
                Map<String, String> menuItemMap = menuCustomItems.get(item.getItemId());
                wMap.putString("label", menuItemMap.get("label"));
                wMap.putString("key", menuItemMap.get("key"));
                String selectionText = "";
                try {
                  selectionText = new JSONObject(selectionJson).getString("selection");
                } catch (JSONException ignored) {}
                wMap.putString("selectedText", selectionText);
                dispatchEvent(RNCWebView.this, new TopCustomMenuSelectionEvent(RNCWebViewWrapper.getReactTagFromWebView(RNCWebView.this), wMap));
                mode.finish();
              }
            }
          );
          return true;
        }

        @Override
        public void onDestroyActionMode(ActionMode mode) {
          mode = null;
        }

        @Override
        public void onGetContentRect (ActionMode mode,
                View view,
                Rect outRect){
            if (callback instanceof ActionMode.Callback2) {
                ((ActionMode.Callback2) callback).onGetContentRect(mode, view, outRect);
            } else {
                super.onGetContentRect(mode, view, outRect);
            }
          }
      }, type);
    }

    @Override
    public void setWebViewClient(WebViewClient client) {
        super.setWebViewClient(client);
        if (client instanceof RNCWebViewClient) {
            mRNCWebViewClient = (RNCWebViewClient) client;
            mRNCWebViewClient.setProgressChangedFilter(progressChangedFilter);
        }
    }

    WebChromeClient mWebChromeClient;
    @Override
    public void setWebChromeClient(WebChromeClient client) {
        this.mWebChromeClient = client;
        super.setWebChromeClient(client);
        if (client instanceof RNCWebChromeClient) {
            ((RNCWebChromeClient) client).setProgressChangedFilter(progressChangedFilter);
        }
    }

    public WebChromeClient getWebChromeClient() {
        return this.mWebChromeClient;
    }

    public @Nullable
    RNCWebViewClient getRNCWebViewClient() {
        return mRNCWebViewClient;
    }

    public boolean getMessagingEnabled() {
        return this.messagingEnabled;
    }

    protected void createRNCWebViewBridge(RNCWebView webView) {
        if (WebViewFeature.isFeatureSupported(WebViewFeature.WEB_MESSAGE_LISTENER)){
          if (this.bridgeListener == null) {
            this.bridgeListener = new WebViewCompat.WebMessageListener() {
              @Override
              public void onPostMessage(@NonNull WebView view, @NonNull WebMessageCompat message, @NonNull Uri sourceOrigin, boolean isMainFrame, @NonNull JavaScriptReplyProxy replyProxy) {
                RNCWebView.this.onMessage(message.getData(), sourceOrigin.toString());
              }
            };
            WebViewCompat.addWebMessageListener(
              webView,
              JAVASCRIPT_INTERFACE,
              Set.of("*"),
              this.bridgeListener
            );
          }
        } else {
          if (fallbackBridge == null) {
            fallbackBridge = new RNCWebViewBridge(webView);
            addJavascriptInterface(fallbackBridge, JAVASCRIPT_INTERFACE);
          }
        }
        injectJavascriptObject();
    }

    private void injectJavascriptObject() {
      if (getSettings().getJavaScriptEnabled()) {
        String js = "(function(){\n" +
          "    window." + JAVASCRIPT_INTERFACE + " = window." + JAVASCRIPT_INTERFACE + " || {};\n" +
          "    window." + JAVASCRIPT_INTERFACE + ".injectedObjectJson = function () { return " + (injectedJavaScriptObject == null ? null : ("`" + injectedJavaScriptObject + "`")) + "; };\n" +
          "})();";
        evaluateJavascriptWithFallback(js);
      }
    }

    @SuppressLint("AddJavascriptInterface")
    public void setMessagingEnabled(boolean enabled) {
        if (messagingEnabled == enabled) {
            return;
        }

        messagingEnabled = enabled;

        if (enabled) {
            createRNCWebViewBridge(this);
        }
    }

    protected void evaluateJavascriptWithFallback(String script) {
        evaluateJavascript(script, null);
    }

    public void callInjectedJavaScript() {
        if (getSettings().getJavaScriptEnabled() &&
                injectedJS != null &&
                !TextUtils.isEmpty(injectedJS)) {
            evaluateJavascriptWithFallback("(function() {\n" + injectedJS + ";\n})();");
            injectJavascriptObject(); // re-inject the Javascript object in case it has been overwritten.
        }
    }

    public void callInjectedJavaScriptBeforeContentLoaded() {
        if (getSettings().getJavaScriptEnabled() &&
                injectedJSBeforeContentLoaded != null &&
                !TextUtils.isEmpty(injectedJSBeforeContentLoaded)) {
            evaluateJavascriptWithFallback("(function() {\n" + injectedJSBeforeContentLoaded + ";\n})();");
            injectJavascriptObject();  // re-inject the Javascript object in case it has been overwritten.
        }
    }

    protected String injectedJavaScriptObject = null;

    public void setInjectedJavaScriptObject(String obj) {
      this.injectedJavaScriptObject = obj;
      injectJavascriptObject();
    }

    public void onMessage(String message, String sourceUrl) {
        ThemedReactContext reactContext = getThemedReactContext();
        RNCWebView mWebView = this;

        if (mRNCWebViewClient != null) {
            WebView webView = this;
            webView.post(new Runnable() {
                @Override
                public void run() {
                    if (mRNCWebViewClient == null) {
                        return;
                    }
                    WritableMap data = mRNCWebViewClient.createWebViewEvent(webView, sourceUrl);
                    data.putString("data", message);

                    if (mMessagingJSModule != null) {
                        dispatchDirectMessage(data);
                    } else {
                        dispatchEvent(webView, new TopMessageEvent(RNCWebViewWrapper.getReactTagFromWebView(webView), data));
                    }
                }
            });
        } else {
            WritableMap eventData = Arguments.createMap();
            eventData.putString("data", message);

            if (mMessagingJSModule != null) {
                dispatchDirectMessage(eventData);
            } else {
                dispatchEvent(this, new TopMessageEvent(RNCWebViewWrapper.getReactTagFromWebView(this), eventData));
            }
        }
    }

    protected void dispatchDirectMessage(WritableMap data) {
        WritableNativeMap event = new WritableNativeMap();
        event.putMap("nativeEvent", data);
        event.putString("messagingModuleName", messagingModuleName);

        mMessagingJSModule.onMessage(event);
    }

    protected boolean dispatchDirectShouldStartLoadWithRequest(WritableMap data) {
        WritableNativeMap event = new WritableNativeMap();
        event.putMap("nativeEvent", data);
        event.putString("messagingModuleName", messagingModuleName);

        mMessagingJSModule.onShouldStartLoadWithRequest(event);
        return true;
    }

    protected void onScrollChanged(int x, int y, int oldX, int oldY) {
        super.onScrollChanged(x, y, oldX, oldY);

        if (!hasScrollEvent) {
            return;
        }

        if (mOnScrollDispatchHelper == null) {
            mOnScrollDispatchHelper = new OnScrollDispatchHelper();
        }

        if (mOnScrollDispatchHelper.onScrollChanged(x, y)) {
            ScrollEvent event = ScrollEvent.obtain(
                    RNCWebViewWrapper.getReactTagFromWebView(this),
                    ScrollEventType.SCROLL,
                    x,
                    y,
                    mOnScrollDispatchHelper.getXFlingVelocity(),
                    mOnScrollDispatchHelper.getYFlingVelocity(),
                    this.computeHorizontalScrollRange(),
                    this.computeVerticalScrollRange(),
                    this.getWidth(),
                    this.getHeight());

            dispatchEvent(this, event);
        }
    }

    protected void dispatchEvent(WebView webView, Event event) {
        ThemedReactContext reactContext = getThemedReactContext();
        int reactTag = RNCWebViewWrapper.getReactTagFromWebView(webView);
        UIManagerHelper.getEventDispatcherForReactTag(reactContext, reactTag).dispatchEvent(event);
    }

    protected void cleanupCallbacksAndDestroy() {
        setWebViewClient(null);
        destroy();
    }

    @Override
    public void destroy() {
        keyboardContentMimeTypes.set(null);
        if (mWebChromeClient != null) {
            mWebChromeClient.onHideCustomView();
        }
        super.destroy();
    }

  public ThemedReactContext getThemedReactContext() {
    return (ThemedReactContext) this.getContext();
  }

  public ReactApplicationContext getReactApplicationContext() {
      return this.getThemedReactContext().getReactApplicationContext();
  }

  protected class RNCWebViewBridge {
        private String TAG = "RNCWebViewBridge";
        RNCWebView mWebView;

        RNCWebViewBridge(RNCWebView c) {
          mWebView = c;
        }

        /**
         * This method is called whenever JavaScript running within the web view calls:
         * - window[JAVASCRIPT_INTERFACE].postMessage
         */
        @JavascriptInterface
        public void postMessage(String message) {
            if (mWebView.getMessagingEnabled()) {
                // Post to main thread because `mWebView.getUrl()` requires to be executed on main.
                mWebView.post(() -> mWebView.onMessage(message, mWebView.getUrl()));
            } else {
                FLog.w(TAG, "ReactNativeWebView.postMessage method was called but messaging is disabled. Pass an onMessage handler to the WebView.");
            }
        }
    }


    protected static class ProgressChangedFilter {
        private boolean waitingForCommandLoadUrl = false;

        public void setWaitingForCommandLoadUrl(boolean isWaiting) {
            waitingForCommandLoadUrl = isWaiting;
        }

        public boolean isWaitingForCommandLoadUrl() {
            return waitingForCommandLoadUrl;
        }
    }
}