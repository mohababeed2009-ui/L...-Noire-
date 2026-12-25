package com.konta.lanoirelauncher;

import android.app.ActivityManager;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.opengl.EGL14;
import android.opengl.EGLConfig;
import android.opengl.EGLContext;
import android.opengl.EGLDisplay;
import android.opengl.EGLSurface;
import android.opengl.GLES20;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import androidx.activity.result.ActivityResultLauncher;
import androidx.activity.result.contract.ActivityResultContracts;
import androidx.appcompat.app.AppCompatActivity;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public class MainActivity extends AppCompatActivity {
    private static final String PREFS = "noire_profile";
    private static final String KEY_LOGS = "compatibility_logs";
    private WebView webView;
    private ActivityResultLauncher<Intent> gamePicker;
    private ActivityResultLauncher<String> profileSaver;
    private JSONObject cachedDeviceInfo;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().setStatusBarColor(0xFF101114);
        getWindow().setNavigationBarColor(0xFF101114);

        gamePicker = registerForActivityResult(new ActivityResultContracts.StartActivityForResult(), result -> {
            if (result.getResultCode() != RESULT_OK || result.getData() == null) return;
            Uri uri = result.getData().getData();
            if (uri == null) return;
            String name = queryDisplayName(uri);
            String ext = extensionOf(name);
            if (!"xex".equals(ext) && !"iso".equals(ext)) {
                Toast.makeText(this, "يسمح باختيار ملف XEX أو ISO فقط", Toast.LENGTH_LONG).show();
                return;
            }
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {
                // Some document providers do not grant persistable permissions.
            }
            getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                    .putString("game_uri", uri.toString())
                    .putString("game_name", name)
                    .putString("game_format", ext.toUpperCase(Locale.ROOT))
                    .apply();
            sendPickedFileToPage(name, ext.toUpperCase(Locale.ROOT), uri.toString());
        });

        profileSaver = registerForActivityResult(new ActivityResultContracts.CreateDocument("application/json"), uri -> {
            if (uri == null) return;
            String json = getSharedPreferences(PREFS, MODE_PRIVATE).getString("pending_export", "{}");
            try (OutputStream stream = getContentResolver().openOutputStream(uri)) {
                if (stream == null) throw new IllegalStateException("تعذر فتح ملف التصدير");
                stream.write(json.getBytes(StandardCharsets.UTF_8));
                Toast.makeText(this, "تم تصدير البروفايل JSON", Toast.LENGTH_LONG).show();
            } catch (Exception e) {
                Toast.makeText(this, "فشل تصدير البروفايل", Toast.LENGTH_LONG).show();
            }
        });

        webView = new WebView(this);
        setContentView(webView);
        WebSettings settings = webView.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setDomStorageEnabled(true);
        settings.setAllowFileAccess(true);
        settings.setAllowContentAccess(false);
        webView.addJavascriptInterface(new AppBridge(), "AndroidApp");
        webView.setWebViewClient(new WebViewClient() {
            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return !"file".equalsIgnoreCase(request.getUrl().getScheme());
            }
        });
        webView.loadUrl("file:///android_asset/index.html");
    }

    private void sendPickedFileToPage(String name, String format, String uri) {
        try {
            JSONObject file = new JSONObject().put("name", name).put("format", format).put("uri", uri);
            webView.evaluateJavascript("window.setGameFile(" + JSONObject.quote(file.toString()) + ")", null);
        } catch (JSONException ignored) { }
    }

    private String queryDisplayName(Uri uri) {
        String name = uri.getLastPathSegment() == null ? "game-file" : uri.getLastPathSegment();
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0 && cursor.getString(index) != null) name = cursor.getString(index);
            }
        } catch (Exception ignored) { }
        return name;
    }

    private String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private JSONObject detectDevice() {
        if (cachedDeviceInfo != null) return cachedDeviceInfo;
        JSONObject info = new JSONObject();
        String soc = Build.VERSION.SDK_INT >= 31 ? Build.SOC_MODEL : "";
        if (soc == null || soc.trim().isEmpty()) soc = Build.HARDWARE;
        String manufacturer = Build.MANUFACTURER == null ? "unknown" : Build.MANUFACTURER;
        String model = Build.MODEL == null ? "unknown" : Build.MODEL;
        String hardware = Build.HARDWARE == null ? "unknown" : Build.HARDWARE;
        String board = Build.BOARD == null ? "unknown" : Build.BOARD;
        String gpu = queryGpuRenderer();
        String gpuVendor = queryGpuVendor();
        String glVersion = queryGlVersion();
        long ramBytes = 0L;
        try {
            ActivityManager manager = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo memory = new ActivityManager.MemoryInfo();
            if (manager != null) { manager.getMemoryInfo(memory); ramBytes = memory.totalMem; }
        } catch (Exception ignored) { }
        double ramGb = ramBytes / (1024.0 * 1024.0 * 1024.0);
        String identity = (soc + " " + manufacturer + " " + model + " " + hardware + " " + board + " " + gpu + " " + gpuVendor).toLowerCase(Locale.ROOT);
        String tier = classifyTier(identity, ramGb);
        String memoryMode = "low".equals(tier) ? "Conservative" : ("high".equals(tier) ? "Performance" : "Balanced");
        String defaultResolution = "low".equals(tier) ? (ramGb <= 4.5 ? "360p" : "540p") : ("high".equals(tier) ? "720p" : (ramGb >= 8.0 ? "720p" : "540p"));
        String defaultFps = "high".equals(tier) ? "60" : "30";
        String drawDistance = "low".equals(tier) ? "low" : ("high".equals(tier) ? "high" : "medium");
        JSONArray drivers = driverRecommendations(identity, gpu);
        String primaryDriver = drivers.optString(0, "System Driver");
        try {
            info.put("soc", soc);
            info.put("manufacturer", manufacturer);
            info.put("model", model);
            info.put("hardware", hardware);
            info.put("board", board);
            info.put("gpuRenderer", gpu);
            info.put("gpuVendor", gpuVendor);
            info.put("glVersion", glVersion);
            info.put("ramGB", Math.round(ramGb * 10.0) / 10.0);
            info.put("ramNote", "Android totalMem؛ الذاكرة الافتراضية/الإضافية التي يعلنها بعض المصنعين غير محسوبة كذاكرة فعلية");
            info.put("androidVersion", Build.VERSION.RELEASE == null ? "unknown" : Build.VERSION.RELEASE);
            info.put("androidSdk", Build.VERSION.SDK_INT);
            info.put("primaryAbi", Build.SUPPORTED_ABIS.length == 0 ? "unknown" : Build.SUPPORTED_ABIS[0]);
            info.put("tier", tier);
            info.put("memoryMode", memoryMode);
            info.put("defaultResolution", defaultResolution);
            info.put("defaultFps", defaultFps);
            info.put("defaultShadows", !"low".equals(tier));
            info.put("defaultDrawDistance", drawDistance);
            info.put("recommendedDriver", primaryDriver);
            info.put("driverOptions", drivers);
        } catch (JSONException ignored) { }
        cachedDeviceInfo = info;
        return info;
    }

    private String classifyTier(String identity, double ramGb) {
        boolean weakGpu = identity.matches(".*(mali[- ]?4|mali[- ]?5|adreno ?[34][0-9]{2}|powervr.*(g62|g63|sgx)).*");
        boolean listedLowSoc = identity.matches(".*(helio ?g ?(80|85|88|99))(\\D|$).*");
        if (ramGb > 0 && ramGb <= 6.0 || listedLowSoc || weakGpu) return "low";
        boolean highSoc = identity.matches(".*(dimensity ?(8300|8350|9200|9300|9400|9500)|mt6897|mt6899|snapdragon ?8( gen ?[1-9]|[0-9]{2,3})|sm8[0-9]{3}).*");
        boolean highGpu = identity.matches(".*(mali[- ]?g?6[0-9]{2}|adreno ?7[0-9]{2}|adreno ?8[0-9]{2}).*");
        if (ramGb >= 8.0 && (highSoc || highGpu)) return "high";
        return "mid";
    }

    private JSONArray driverRecommendations(String identity, String gpu) {
        JSONArray options = new JSONArray();
        String all = (identity + " " + gpu).toLowerCase(Locale.ROOT);
        if (all.contains("mali") || all.contains("mediatek") || all.contains("mtk") || all.contains("helio") || all.contains("dimensity")) {
            options.put("System Mali Driver (system + Mali compatibility profile)");
            options.put("Vulkan Fallback");
            options.put("OpenGL ES 3.2");
        } else if (all.contains("adreno") || all.contains("qualcomm") || all.contains("snapdragon") || all.matches(".*\\bsm[0-9]{4}\\b.*")) {
            options.put("System Adreno Driver / Turnip (only if compatible)");
            options.put("Vulkan Fallback");
            options.put("OpenGL ES 3.2");
        } else {
            options.put("System Driver");
            options.put("OpenGL ES 3.2");
            options.put("Custom / External Driver (if provided and compatible)");
        }
        return options;
    }

    private String queryGpuRenderer() { return queryEglString(GLES20.GL_RENDERER); }
    private String queryGpuVendor() { return queryEglString(GLES20.GL_VENDOR); }
    private String queryGlVersion() { return queryEglString(GLES20.GL_VERSION); }

    private String queryEglString(int key) {
        EGLDisplay display = EGL14.EGL_NO_DISPLAY;
        EGLContext context = EGL14.EGL_NO_CONTEXT;
        EGLSurface surface = EGL14.EGL_NO_SURFACE;
        try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY);
            if (display == EGL14.EGL_NO_DISPLAY) return "unknown";
            int[] version = new int[2];
            if (!EGL14.eglInitialize(display, version, 0, version, 1)) return "unknown";
            int[] configAttrs = {EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8,
                    EGL14.EGL_RENDERABLE_TYPE, 4, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE};
            EGLConfig[] configs = new EGLConfig[1];
            int[] count = new int[1];
            if (!EGL14.eglChooseConfig(display, configAttrs, 0, configs, 0, 1, count, 0) || count[0] == 0) return "unknown";
            int[] surfaceAttrs = {EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE};
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], surfaceAttrs, 0);
            int[] contextAttrs = {EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE};
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT, contextAttrs, 0);
            if (surface == EGL14.EGL_NO_SURFACE || context == EGL14.EGL_NO_CONTEXT) return "unknown";
            if (!EGL14.eglMakeCurrent(display, surface, surface, context)) return "unknown";
            String value = GLES20.glGetString(key);
            return value == null || value.trim().isEmpty() ? "unknown" : value;
        } catch (Exception | LinkageError ignored) {
            return "unknown";
        } finally {
            try {
                if (display != EGL14.EGL_NO_DISPLAY) {
                    EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT);
                    if (surface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, surface);
                    if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context);
                    EGL14.eglTerminate(display);
                }
            } catch (Exception ignored) { }
        }
    }

    private void applyAutomaticDefaults(android.content.SharedPreferences prefs, JSONObject device) {
        String fingerprint = device.optString("manufacturer") + "/" + device.optString("model") + "/" + device.optString("soc") + "/" + device.optString("gpuRenderer") + "/" + device.optString("ramGB");
        if (fingerprint.equals(prefs.getString("device_fingerprint", ""))) return;
        String tier = device.optString("tier", "mid");
        android.content.SharedPreferences.Editor edit = prefs.edit().putString("device_fingerprint", fingerprint)
                .putString("device_tier", tier)
                .putString("memory_mode", device.optString("memoryMode", "Balanced"))
                .putString("resolution", device.optString("defaultResolution", "540p"))
                .putString("fps", device.optString("defaultFps", "30"))
                .putString("draw_distance", device.optString("defaultDrawDistance", "medium"))
                .putBoolean("shadows", device.optBoolean("defaultShadows", false))
                .putString("driver_profile", device.optString("recommendedDriver", "System Driver"));
        edit.apply();
    }

    private void addCompatibilityLog(String message) {
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        JSONArray logs;
        try { logs = new JSONArray(prefs.getString(KEY_LOGS, "[]")); }
        catch (JSONException e) { logs = new JSONArray(); }
        logs.put(System.currentTimeMillis() + " — " + message);
        while (logs.length() > 30) logs.remove(0);
        prefs.edit().putString(KEY_LOGS, logs.toString()).apply();
    }

    private void applySafeMode(String reason) {
        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        prefs.edit().putBoolean("safe_mode", true)
                .putString("resolution", "360p")
                .putString("fps", "30")
                .putBoolean("shadows", false)
                .putString("draw_distance", "low")
                .putString("driver_profile", "OpenGL ES 3.2 (safe profile)")
                .putString("memory_mode", "Conservative")
                .apply();
        addCompatibilityLog("Universal Safe Mode enabled: " + reason);
        if (webView != null) webView.post(() -> webView.evaluateJavascript("window.onSafeModeApplied && window.onSafeModeApplied(" + JSONObject.quote(reason) + ")", null));
    }

    private void sendPickedFileToPage(String name, String format, String uri) {
        try {
            JSONObject file = new JSONObject().put("name", name).put("format", format).put("uri", uri);
            webView.evaluateJavascript("window.setGameFile(" + JSONObject.quote(file.toString()) + ")", null);
        } catch (JSONException ignored) { }
    }

    private String queryDisplayName(Uri uri) {
        String name = uri.getLastPathSegment() == null ? "game-file" : uri.getLastPathSegment();
        try (Cursor cursor = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0 && cursor.getString(index) != null) name = cursor.getString(index);
            }
        } catch (Exception ignored) { }
        return name;
    }

    private String extensionOf(String name) {
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    private class AppBridge {
        @JavascriptInterface
        public String getProfile() {
            android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            JSONObject device = detectDevice();
            applyAutomaticDefaults(prefs, device);
            prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            JSONObject data = new JSONObject();
            try {
                data.put("gameName", prefs.getString("game_name", ""));
                data.put("gameFormat", prefs.getString("game_format", ""));
                data.put("gameUri", prefs.getString("game_uri", ""));
                data.put("resolution", prefs.getString("resolution", device.optString("defaultResolution", "540p")));
                data.put("fps", prefs.getString("fps", device.optString("defaultFps", "30")));
                data.put("aspect", prefs.getString("aspect", "16:9"));
                data.put("tier", prefs.getString("device_tier", device.optString("tier", "mid")));
                data.put("memoryMode", prefs.getString("memory_mode", device.optString("memoryMode", "Balanced")));
                data.put("driverProfile", prefs.getString("driver_profile", device.optString("recommendedDriver", "System Driver")));
                data.put("drawDistance", prefs.getString("draw_distance", device.optString("defaultDrawDistance", "medium")));
                data.put("shadows", prefs.getBoolean("shadows", device.optBoolean("defaultShadows", false)));
                data.put("safeMode", prefs.getBoolean("safe_mode", false));
                data.put("device", device);
                data.put("driverOptions", device.optJSONArray("driverOptions"));
                data.put("compatibilityLogs", new JSONArray(prefs.getString(KEY_LOGS, "[]")));
                data.put("engineIntegrated", false);
            } catch (JSONException ignored) { }
            return data.toString();
        }

        @JavascriptInterface
        public void saveProfile(String json) {
            try {
                JSONObject data = new JSONObject(json);
                android.content.SharedPreferences.Editor editor = getSharedPreferences(PREFS, MODE_PRIVATE).edit();
                putIfPresent(editor, data, "resolution");
                putIfPresent(editor, data, "fps");
                putIfPresent(editor, data, "aspect");
                putIfPresent(editor, data, "memoryMode");
                putIfPresent(editor, data, "driverProfile");
                putIfPresent(editor, data, "drawDistance");
                if (data.has("shadows")) editor.putBoolean("shadows", data.optBoolean("shadows"));
                editor.apply();
            } catch (JSONException ignored) { }
        }

        @JavascriptInterface
        public void chooseGame() {
            runOnUiThread(() -> {
                Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
                intent.addCategory(Intent.CATEGORY_OPENABLE);
                intent.setType("*/*");
                intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
                gamePicker.launch(intent);
            });
        }

        @JavascriptInterface
        public void activateSafeMode(String reason) {
            String logReason = reason == null || reason.trim().isEmpty() ? "manual activation" : reason;
            applySafeMode(logReason);
        }

        @JavascriptInterface
        public void exportProfile(String json) {
            getSharedPreferences(PREFS, MODE_PRIVATE).edit().putString("pending_export", json).apply();
            runOnUiThread(() -> profileSaver.launch("noire-profile.json"));
        }
    }

    private void putIfPresent(android.content.SharedPreferences.Editor editor, JSONObject data, String key) {
        if (data.has(key)) editor.putString(key, data.optString(key, ""));
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) webView.goBack();
        else super.onBackPressed();
    }
}
