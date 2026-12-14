package com.anyes.valley;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.ContentValues;
import android.content.ContentResolver;
import android.provider.MediaStore;
import java.io.OutputStream;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.res.AssetManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Base64;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.ViewGroup;
import android.webkit.ConsoleMessage;
import android.webkit.JavascriptInterface;
import android.webkit.MimeTypeMap;
import android.webkit.RenderProcessGoneDetail;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;

import org.json.JSONObject;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

/** Local web game logic and DOM overlay for the native stereo renderer. */
public final class ValleyBridge {
    private static final String TAG = "ValleyBridge";
    private static final String HOST = "appassets.androidplatform.net";
    private static final String PAGE = "/game/adventure.html";
    private static final int WIDTH = 1152, HEIGHT = 1056;
    private static final int HUD_INTERVAL_MS = 66;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile Session active;

    private ValleyBridge() {}

    public static void start(Activity activity) {
        if (activity == null) return;
        MAIN.post(() -> {
            if (activity.isFinishing() || activity.isDestroyed()) return;
            if (active != null && active.activity == activity) return;
            closeSession();
            try {
                Session session = new Session(activity);
                active = session;
                session.open();
            } catch (RuntimeException failure) {
                Log.e(TAG, "Cannot start local game", failure);
                closeSession();
            }
        });
    }

    public static void stop() {
        MAIN.post(ValleyBridge::closeSession);
    }

    private static void closeSession() {
        Session old = active;
        active = null;
        if (old != null) old.close();
    }

    public static void input(String json) {
        Session session = active;
        if (session == null || json == null || json.length() > 65536) return;
        MAIN.post(() -> {
            if (active != session) return;
            String quoted = JSONObject.quote(json).replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
            session.web.evaluateJavascript("if(typeof window.xrInput==='function')window.xrInput(JSON.parse(" + quoted + "))", null);
        });
    }

    /** Android DOWN=0, UP=1, MOVE=2, CANCEL=3. Coordinates start at the top left of the HUD. */
    public static void pointer(int action, float x, float y) {
        Session session = active;
        if (session == null || action < 0 || action > 3 || !Float.isFinite(x) || !Float.isFinite(y)) return;
        MAIN.post(() -> {
            if (active != session) return;
            long now = SystemClock.uptimeMillis();
            if (action == MotionEvent.ACTION_DOWN) session.downTime = now;
            if (session.downTime < 0) return;
            MotionEvent event = MotionEvent.obtain(session.downTime, now, action,
                    Math.max(0, Math.min(WIDTH - 1, x)), Math.max(0, Math.min(HEIGHT - 1, y)), 0);
            event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            try {
                session.web.dispatchTouchEvent(event);
            } finally {
                event.recycle();
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) session.downTime = -1;
            }
        });
    }

    /** Valid until the next call. The producer writes into the other direct buffer. */
    public static ByteBuffer hud() {
        Session session = active;
        return session == null ? null : session.takeHud();
    }

    public static byte[] poll() {
        Session session = active;
        return session == null ? null : session.channel.take();
    }

    public static byte[] atlas() {
        Session session = active;
        return session == null ? null : session.channel.takeAtlas();
    }

    public static void atlasPoint(float x, float y) {
        Session session = active;
        if (session == null || !Float.isFinite(x) || !Float.isFinite(y)) return;
        MAIN.post(() -> {
            if (active != session) return;
            session.web.evaluateJavascript("window.xrAtlasPoint?.(" + x + "," + y + ")", null);
        });
    }

    public static void worldReady() {
        Session session = active;
        if (session != null) session.channel.confirmWorld();
    }

    public static boolean takePhotoRequest() {
        Session session = active;
        return session != null && session.channel.takePhotoRequest();
    }

    public static void photo(String dataURL) {
        Session session = active;
        if (session == null) return;
        int page = session.channel.finishPhoto();
        if (page < 0 || dataURL == null || dataURL.length() > 24 * 1024 * 1024) return;
        if (!(dataURL.startsWith("data:image/jpeg;base64,") || dataURL.startsWith("data:image/png;base64,")
                || dataURL.startsWith("data:image/webp;base64,"))) return;
        MAIN.post(() -> {
            if (active != session || !session.channel.isPage(page)) return;
            session.web.evaluateJavascript("if(typeof window.receiveEchoPhoto==='function')window.receiveEchoPhoto("
                    + JSONObject.quote(dataURL) + ")", null);
        });
    }

    /** The JS producer can retry an unaccepted packet without losing FIFO ordering. */
    public static final class Channel {
        private static final int MAX_PACKET = 16 * 1024 * 1024;
        private static final int MAX_BYTES = 48 * 1024 * 1024;
        private static final int MAX_COUNT = 64;
        private final ArrayDeque<byte[]> packets = new ArrayDeque<>();
        private int totalBytes;
        private boolean closed;
        private int page;
        private int photoInFlight = -1;
        private boolean wantsPhoto;
        private boolean sceneReady;
        private byte[] atlas;
        @JavascriptInterface public synchronized void atlasFrame(String encoded) {
            if (closed || encoded == null || encoded.length() > 2600000) return;
            if (encoded.isEmpty()) { atlas = new byte[] {0}; return; }
            try {
                byte[] png = Base64.decode(encoded, Base64.NO_WRAP);
                if (png.length > 24 && png[0] == (byte)137 && png[1] == 'P' && png[2] == 'N' && png[3] == 'G'
                    && ByteBuffer.wrap(png).getInt(16) == 680 && ByteBuffer.wrap(png).getInt(20) == 676) atlas = png;
            } catch (IllegalArgumentException ignore) { /* Reject malformed frames. */ }
        }
        private synchronized byte[] takeAtlas() {
            byte[] ret = atlas;
            atlas = null;
            return ret;
        }
        @JavascriptInterface public synchronized boolean worldReady() { return !closed && sceneReady; }
        private synchronized void confirmWorld() { if (!closed) sceneReady = true; }

        @JavascriptInterface public synchronized void documentStarted() {
            if (closed) return;
            atlas = new byte[] {0};
            page++;
            sceneReady = false;
            packets.clear();
            packets.add(new byte[4]);
            totalBytes = 4;
            wantsPhoto = false;
        }

        /** Explicit album export only, through scoped storage on Android 10+. */
        @JavascriptInterface public boolean exportPhoto(String url) {
            Session s = active;
            String prefix = "data:image/jpeg;base64,";
            if (s == null || s.channel != this || url == null || !url.startsWith(prefix)
                || url.length() > 12 * 1024 * 1024 || Build.VERSION.SDK_INT < 29) return false;
            ContentResolver resolver = s.activity.getContentResolver();
            Uri pending = null;
            try {
                byte[] data = Base64.decode(url.substring(prefix.length()), Base64.NO_WRAP);
                if (data.length < 4 || data[0] != (byte)255 || data[1] != (byte)216) return false;
                ContentValues values = new ContentValues();
                values.put(MediaStore.Images.Media.DISPLAY_NAME, "Valley-" + System.currentTimeMillis() + ".jpg");
                values.put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg");
                values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/EchoValleyXR");
                values.put(MediaStore.Images.Media.IS_PENDING, 1);
                pending = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values);
                if (pending == null) return false;
                try (OutputStream out = resolver.openOutputStream(pending)) {
                    if (out == null) throw new IOException("Cannot write photo");
                    out.write(data);
                }
                values.clear(); values.put(MediaStore.Images.Media.IS_PENDING, 0);
                if (resolver.update(pending,values,null,null) != 1) throw new IOException("Cannot publish local media row");
                return true;
            } catch (IOException | RuntimeException error) {
                if (pending != null) try { resolver.delete(pending,null,null); } catch (RuntimeException ignored) {}
                Log.w(TAG,"Album export failed",error);
                return false;
            }
        }

        @JavascriptInterface public synchronized void requestPhoto() {
            if (!closed) wantsPhoto = true;
        }

        private synchronized boolean takePhotoRequest() {
            if (closed || !wantsPhoto || photoInFlight >= 0) return false;
            photoInFlight = page;
            wantsPhoto = false;
            return true;
        }

        private synchronized int finishPhoto() {
            int received = photoInFlight;
            photoInFlight = -1;
            return received == page ? received : -1;
        }

        private synchronized boolean isPage(int expected) { return !closed && expected == page; }

        @JavascriptInterface public synchronized boolean send(String encoded) {
            if (closed || packets.size() >= MAX_COUNT || encoded == null || encoded.isEmpty()) return false;
            int n = encoded.length();
            if (n > ((MAX_PACKET + 2) / 3) * 4) return false;
            int estimate = n * 3 / 4;
            if (encoded.endsWith("==")) estimate -= 2;
            else if (encoded.endsWith("=")) estimate--;
            if (estimate <= 0 || estimate > MAX_PACKET || estimate > MAX_BYTES - totalBytes) return false;
            try {
                byte[] data = Base64.decode(encoded, Base64.NO_WRAP);
                if (data.length == 0 || data.length > MAX_PACKET || data.length > MAX_BYTES - totalBytes) return false;
                packets.addLast(data);
                totalBytes += data.length;
                return true;
            } catch (IllegalArgumentException invalid) {
                return false;
            }
        }

        // A synchronous bridge round trip used to poll twice per draw. Report
        // the new depth atomically, preserving the same byte and count limits.
        @JavascriptInterface public synchronized int submit(String encoded) {
            return send(encoded) ? packets.size() : -1;
        }

        @JavascriptInterface public synchronized int pending() { return packets.size(); }

        private synchronized byte[] take() {
            byte[] data = packets.pollFirst();
            if (data != null) totalBytes -= data.length;
            return data;
        }

        private synchronized void close() {
            closed = true;
            packets.clear();
            totalBytes = 0;
        }
    }

    /** An attached, laid-out WebView with no drawing or physical touch on the Unity window. */
    private static final class HudHost extends FrameLayout {
        HudHost(Activity activity) { super(activity); }
        @Override protected void dispatchDraw(Canvas screen) {}
        @Override public boolean dispatchTouchEvent(MotionEvent event) { return false; }
    }

    private static final class Session {
        final Activity activity;
        final Channel channel = new Channel();
        final HudHost host;
        final WebView web;
        Bitmap bitmap = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        Bitmap published = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
        boolean hasPublished;
        final Canvas canvas = new Canvas(bitmap);
        final boolean nativeRgba = hasPackedRgba(bitmap);
        final int[] argb = nativeRgba ? null : new int[WIDTH * HEIGHT];
        final Runnable capture = this::captureHud;
        long downTime = -1;
        private final ByteBuffer[] display = {ByteBuffer.allocateDirect(WIDTH*HEIGHT*4), ByteBuffer.allocateDirect(WIDTH*HEIGHT*4)};
        private int nextBuffer;
        private ByteBuffer lastHud;
        private boolean captureScheduled, closed;
        private long nextCapture;

        Session(Activity activity) {
            this.activity = activity;
            host = new HudHost(activity);
            web = new WebView(activity);
        }

        @SuppressLint("SetJavaScriptEnabled")
        void open() {
            WebSettings settings = web.getSettings();
            settings.setJavaScriptEnabled(true);
            settings.setDomStorageEnabled(true);
            settings.setMediaPlaybackRequiresUserGesture(false);
            settings.setAllowFileAccess(false);
            settings.setAllowContentAccess(false);
            settings.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
            settings.setOffscreenPreRaster(true);
            settings.setUseWideViewPort(true);
            settings.setSupportZoom(false);
            web.setBackgroundColor(Color.TRANSPARENT);
            web.setVerticalScrollBarEnabled(false);
            web.setHorizontalScrollBarEnabled(false);
            web.setOverScrollMode(WebView.OVER_SCROLL_NEVER);
            web.addJavascriptInterface(channel, "XR");
            web.setWebViewClient(new LocalAssets(activity.getAssets(), this));
            web.setWebChromeClient(new WebChromeClient() {
                @Override public boolean onConsoleMessage(ConsoleMessage message) {
                    String line = message.sourceId() + ":" + message.lineNumber() + " " + message.message();
                    if (line.length() > 1600) line = line.substring(0, 1600);
                    if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) Log.e(TAG, line);
                    else if (message.messageLevel() == ConsoleMessage.MessageLevel.WARNING) Log.w(TAG, line);
                    else Log.d(TAG, line);
                    return true;
                }
            });
            if ((activity.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0)
                WebView.setWebContentsDebuggingEnabled(true);
            PackageInfo provider = Build.VERSION.SDK_INT >= 26 ? WebView.getCurrentWebViewPackage() : null;
            Log.i(TAG, "WebView=" + (provider == null ? "unknown" : provider.versionName)
                    + " HUD=" + WIDTH + "x" + HEIGHT + " packedRGBA=" + nativeRgba);
            host.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            host.setImportantForAccessibility(WebView.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            host.addView(web, new FrameLayout.LayoutParams(WIDTH, HEIGHT));
            FrameLayout root = activity.findViewById(android.R.id.content);
            root.addView(host, 0, new FrameLayout.LayoutParams(WIDTH, HEIGHT));
            // A debug launch can go straight to the camp for matched camera tests.
            boolean camp = (activity.getApplicationInfo().flags & ApplicationInfo.FLAG_DEBUGGABLE) != 0
                    && activity.getIntent().getBooleanExtra("valley.camp", false);
            web.loadUrl("https://" + HOST + (camp ? PAGE : "/game/"));
        }

        synchronized ByteBuffer takeHud() {
            if (closed) return null;
            ByteBuffer result = lastHud;
            lastHud = null;
            if (!captureScheduled) {
                captureScheduled = true;
                MAIN.postAtTime(capture, Math.max(nextCapture, SystemClock.uptimeMillis()));
            }
            return result;
        }

        private void captureHud() {
            ByteBuffer bytes = null;
            try {
                if (active == this && web.getWidth() == WIDTH && web.getHeight() == HEIGHT) {
                    bitmap.eraseColor(Color.TRANSPARENT);
                    web.draw(canvas);
                    // Identical menus and idle HUDs need no allocation or GPU upload.
                    if (hasPublished && bitmap.sameAs(published)) return;
                    bytes=display[nextBuffer];
                    nextBuffer=1-nextBuffer;
                    bytes.clear();
                    if (nativeRgba) bitmap.copyPixelsToBuffer(bytes);
                    else {
                        bitmap.getPixels(argb, 0, WIDTH, 0, 0, WIDTH, HEIGHT);
                        for (int i = 0; i < argb.length; i++) {
                            int c = argb[i], a = c >>> 24;
                            bytes.put((byte) ((((c >>> 16) & 255) * a + 127) / 255));
                            bytes.put((byte) ((((c >>> 8) & 255) * a + 127) / 255));
                            bytes.put((byte) (((c & 255) * a + 127) / 255));
                            bytes.put((byte) a);
                        }
                    }
                    bytes.flip();
                    Bitmap reuse = published;
                    published = bitmap;
                    bitmap = reuse;
                    canvas.setBitmap(bitmap);
                    hasPublished = true;
                }
            } finally {
                synchronized (this) {
                    lastHud = bytes;
                    nextCapture = SystemClock.uptimeMillis() + HUD_INTERVAL_MS;
                    captureScheduled = false;
                }
            }
        }

        void close() {
            channel.close();
            synchronized (this) {
                closed = true;
                lastHud = null;
                MAIN.removeCallbacks(capture);
            }
            web.removeJavascriptInterface("XR");
            if (host.getParent() instanceof ViewGroup) ((ViewGroup) host.getParent()).removeView(host);
            host.removeView(web);
            web.destroy();
            bitmap.recycle();
            published.recycle();
        }
    }

    /** Check native byte order, premultiplication and scanline padding on this device. */
    private static boolean hasPackedRgba(Bitmap target) {
        if (target.getRowBytes() != WIDTH * 4 || !target.isPremultiplied()) return false;
        Bitmap probe = Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888);
        try {
            probe.eraseColor(0x80804020);
            ByteBuffer pixels = ByteBuffer.allocate(probe.getByteCount());
            probe.copyPixelsToBuffer(pixels);
            return pixels.get(0) == 64 && pixels.get(1) == 32 && pixels.get(2) == 16 && (pixels.get(3) & 255) == 128;
        } finally {
            probe.recycle();
        }
    }

    private static final class LocalAssets extends WebViewClient {
        final AssetManager assets;
        final Session session;
        LocalAssets(AssetManager assets, Session session) { this.assets = assets; this.session = session; }

        @Override public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
            return !isGame(request.getUrl());
        }
        @SuppressWarnings("deprecation")
        @Override public boolean shouldOverrideUrlLoading(WebView view, String url) {
            return !isGame(Uri.parse(url));
        }
        @Override public WebResourceResponse shouldInterceptRequest(WebView view, WebResourceRequest request) {
            return serve(request.getUrl(), request.getMethod());
        }
        @SuppressWarnings("deprecation")
        @Override public WebResourceResponse shouldInterceptRequest(WebView view, String url) {
            return serve(Uri.parse(url), "GET");
        }
        @Override public void onPageFinished(WebView view, String url) {
            Log.i(TAG, "Page finished " + Uri.parse(url).getPath());
        }
        @Override public void onPageStarted(WebView view, String url, Bitmap favicon) {
            synchronized (session) { session.lastHud = null; }
            session.hasPublished = false;
            session.downTime = -1;
        }
        @Override public boolean onRenderProcessGone(WebView view, RenderProcessGoneDetail detail) {
            Log.e(TAG, "Web renderer exited, crashed=" + detail.didCrash());
            if (active == session) closeSession();
            return true;
        }

        private static boolean isGame(Uri uri) {
            String path = uri.getPath();
            if (!"https".equals(uri.getScheme()) || !HOST.equals(uri.getAuthority()) || path == null
                    || !path.startsWith("/game/") || path.contains("\\") || path.indexOf(0) >= 0) return false;
            for (String component : path.split("/"))
                if (component.equals("..") || component.equals(".")) return false;
            return true;
        }

        private WebResourceResponse serve(Uri uri, String method) {
            if (!isGame(uri)) return error(403, "Forbidden");
            if (!"GET".equals(method) && !"HEAD".equals(method)) return error(405, "Method Not Allowed");
            String path = uri.getPath();
            if ("/game/".equals(path)) path = "/game/index.html";
            try {
                InputStream data = assets.open(path.substring(1), AssetManager.ACCESS_STREAMING);
                if ("HEAD".equals(method)) {
                    data.close();
                    data = new ByteArrayInputStream(new byte[0]);
                } else if (PAGE.equals(path) || "/game/index.html".equals(path)) {
                    data = withBootstrap(data, PAGE.equals(path));
                }
                String type = mime(path);
                boolean text = type.startsWith("text/") || type.equals("application/json") || type.equals("image/svg+xml");
                Map<String, String> headers = new HashMap<>();
                headers.put("Content-Security-Policy", CSP);
                headers.put("X-Content-Type-Options", "nosniff");
                headers.put("Cache-Control", "no-cache");
                return new WebResourceResponse(type, text ? "UTF-8" : null, 200, "OK", headers, data);
            } catch (IOException e) {
                Log.w(TAG, "Missing or unreadable APK asset " + path);
                return error(404, "Not Found");
            }
        }
    }

    private static final String CSP = "default-src 'self'; script-src 'self' blob: 'unsafe-inline' 'unsafe-eval'; "
            + "worker-src 'self' blob:; connect-src 'self' blob: data:; img-src 'self' data: blob:; "
            + "style-src 'self' 'unsafe-inline'; font-src 'self' data:; media-src 'self' data: blob:; "
            + "frame-src 'none'; object-src 'none'; base-uri 'self'; form-action 'none'";

    // Chromium can suspend compositor frames for a visible XR activity whose Android window is occluded.
    // Preserve native rAF timestamps when available and deliver a pending callback once via a timer otherwise.
    private static final String TRANSPARENT_WORLD = "<style>html,body,#stage{background:transparent!important}"
            + "#world{opacity:0!important}</style>";
    private static final String BOOTSTRAP = "<script>(()=>{window.XR.documentStarted();"
            + "const raf=window.requestAnimationFrame.bind(window),caf=window.cancelAnimationFrame.bind(window),"
            + "waiting=new Map();let sequence=0,drawingSince=-1;"
            + "window.requestAnimationFrame=cb=>{const id=++sequence;let native,timer;"
            + "const fire=t=>{if(!waiting.delete(id))return;clearTimeout(timer);caf(native);"
            + "const prev=drawingSince;drawingSince=performance.now();try{cb(t)}finally{drawingSince=prev}};"
            // Do not wait another whole refresh interval *after* finishing
            // animation and transport. Babylon still caps the requested rate.
            + "const delay=drawingSince<0?17:Math.max(1,Math.ceil(1000/60-(performance.now()-drawingSince)));"
            + "native=raf(fire);timer=setTimeout(()=>fire(performance.now()),delay);waiting.set(id,[native,timer]);return id};"
            + "window.cancelAnimationFrame=id=>{const p=waiting.get(id);if(p){waiting.delete(id);caf(p[0]);clearTimeout(p[1])}};"
            + "})();</script>";

    private static InputStream withBootstrap(InputStream data, boolean adventure) throws IOException {
        try (InputStream input = data; ByteArrayOutputStream output = new ByteArrayOutputStream()) {
            byte[] chunk = new byte[8192];
            int count;
            while ((count = input.read(chunk)) != -1) {
                if (output.size() + count > 1024 * 1024) throw new IOException("Entry HTML too large");
                output.write(chunk, 0, count);
            }
            String html = new String(output.toByteArray(), StandardCharsets.UTF_8)
                    .replace("width=1024,", "width=" + WIDTH + ",");
            int head = html.toLowerCase(Locale.ROOT).indexOf("<head>");
            int at = head < 0 ? 0 : head + "<head>".length();
            String inserted = (adventure ? TRANSPARENT_WORLD : "") + BOOTSTRAP;
            return new ByteArrayInputStream((html.substring(0, at) + inserted + html.substring(at)).getBytes(StandardCharsets.UTF_8));
        }
    }

    private static WebResourceResponse error(int status, String reason) {
        return new WebResourceResponse("text/plain", "UTF-8", status, reason, null, new ByteArrayInputStream(new byte[0]));
    }

    private static String mime(String path) {
        String ext = path.substring(path.lastIndexOf('.') + 1).toLowerCase(Locale.ROOT);
        switch (ext) {
            case "js": case "mjs": return "text/javascript";
            case "html": return "text/html";
            case "css": return "text/css";
            case "json": case "map": return "application/json";
            case "ogg": return "audio/ogg";
            case "wasm": return "application/wasm";
            case "glb": return "model/gltf-binary";
            case "gltf": return "model/gltf+json";
            case "webp": return "image/webp";
            case "svg": return "image/svg+xml";
            default:
                String type = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext);
                return type == null ? "application/octet-stream" : type;
        }
    }
}
