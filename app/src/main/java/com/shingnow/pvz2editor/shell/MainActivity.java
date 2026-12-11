package com.shingnow.pvz2editor.shell;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.DocumentsContract;
import android.provider.OpenableColumns;
import android.provider.Settings;
import android.view.View;
import android.view.Window;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.CookieManager;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URLEncoder;
import java.util.Locale;

public class MainActivity extends Activity {

    private static final int REQ_LEGACY_STORAGE = 1001;
    private static final int REQ_ALL_FILES_ACCESS = 1002;
    private static final int REQ_FILE_CHOOSER = 1003;

    private WebView webView;
    private ValueCallback<Uri[]> filePathCallback;
    private Intent pendingIntent;
    private boolean waitingAllFilesPermission = false;
    private long lastBackPressMs = 0L;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        webView = new WebView(this);
        setContentView(webView);
        configureWebView(webView);

        pendingIntent = getIntent();
        if (hasStoragePermission()) {
            startBridgeAndLoadIntent(pendingIntent);
            pendingIntent = null;
        } else {
            requestStoragePermission();
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (hasStoragePermission()) {
            startBridgeAndLoadIntent(intent);
        } else {
            pendingIntent = intent;
            requestStoragePermission();
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (waitingAllFilesPermission && hasStoragePermission()) {
            waitingAllFilesPermission = false;
            Intent intentToLoad = pendingIntent != null ? pendingIntent : getIntent();
            pendingIntent = null;
            startBridgeAndLoadIntent(intentToLoad);
        }
    }

    private void configureWebView(WebView wv) {
        WebSettings ws = wv.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setDatabaseEnabled(true);
        ws.setAllowFileAccess(true);
        ws.setAllowContentAccess(true);
        ws.setUseWideViewPort(true);
        ws.setLoadWithOverviewMode(true);
        ws.setBuiltInZoomControls(true);
        ws.setDisplayZoomControls(false);
        ws.setSupportZoom(true);
        String ua = ws.getUserAgentString();
        if (ua == null || !ua.contains("ShingForge")) {
            ws.setUserAgentString((ua == null ? "" : ua) + " ShingForge");
        }
        wv.addJavascriptInterface(new ShingForgeBridge(), "ShingForgeNative");
        CookieManager.getInstance().setAcceptCookie(true);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true);
        }

        wv.setWebViewClient(new WebViewClient());
        wv.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView webView, ValueCallback<Uri[]> callback,
                                             FileChooserParams fileChooserParams) {
                if (filePathCallback != null) {
                    filePathCallback.onReceiveValue(null);
                }
                filePathCallback = callback;
                try {
                    Intent chooser = fileChooserParams.createIntent();
                    startActivityForResult(chooser, REQ_FILE_CHOOSER);
                    return true;
                } catch (Exception e) {
                    filePathCallback = null;
                    return false;
                }
            }
        });
    }

    private boolean hasStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            return Environment.isExternalStorageManager();
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED;
        }
        return true;
    }

    private void requestStoragePermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            new AlertDialog.Builder(this)
                    .setTitle("需要文件访问权限")
                    .setMessage("为了直接读取手机上的编辑器 HTML 和关卡文件，并将导出的 .json / .rton 直接写入选定目录，请授予「所有文件访问权限」。")
                    .setCancelable(false)
                    .setPositiveButton("去授权", (d, w) -> {
                        waitingAllFilesPermission = true;
                        try {
                            Intent intent = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                            intent.setData(Uri.parse("package:" + getPackageName()));
                            startActivityForResult(intent, REQ_ALL_FILES_ACCESS);
                        } catch (Exception e) {
                            Intent intent = new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION);
                            startActivityForResult(intent, REQ_ALL_FILES_ACCESS);
                        }
                    })
                    .setNegativeButton("先尝试打开", (d, w) -> {
                        Intent intentToLoad = pendingIntent != null ? pendingIntent : getIntent();
                        pendingIntent = null;
                        startBridgeAndLoadIntent(intentToLoad);
                    })
                    .show();
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            requestPermissions(new String[]{
                    Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE
            }, REQ_LEGACY_STORAGE);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQ_LEGACY_STORAGE) {
            Intent intentToLoad = pendingIntent != null ? pendingIntent : getIntent();
            pendingIntent = null;
            startBridgeAndLoadIntent(intentToLoad);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_FILE_CHOOSER) {
            if (filePathCallback != null) {
                Uri[] result = WebChromeClient.FileChooserParams.parseResult(resultCode, data);
                filePathCallback.onReceiveValue(result);
                filePathCallback = null;
            }
            return;
        }
        if (requestCode == REQ_ALL_FILES_ACCESS) {
            waitingAllFilesPermission = false;
            Intent intentToLoad = pendingIntent != null ? pendingIntent : getIntent();
            pendingIntent = null;
            startBridgeAndLoadIntent(intentToLoad);
        }
    }

    private void startBridgeAndLoadIntent(Intent intent) {
        int port;
        try {
            port = LocalEditorServer.ensureStarted(this);
        } catch (IOException e) {
            Toast.makeText(this, "启动本地桥接服务失败：" + e.getMessage(), Toast.LENGTH_LONG).show();
            return;
        }

        String baseUrl = "http://127.0.0.1:" + port + "/?mt_bridge=1";
        String targetUrl = baseUrl;

        if (intent != null && Intent.ACTION_VIEW.equals(intent.getAction()) && intent.getData() != null) {
            Uri uri = intent.getData();
            String resolvedPath = resolveUriToReadablePath(uri);
            if (resolvedPath != null && !resolvedPath.isEmpty()) {
                String lower = resolvedPath.toLowerCase(Locale.ROOT);
                if (lower.endsWith(".html") || lower.endsWith(".htm")) {
                    LocalEditorServer.setHtmlPath(this, resolvedPath);
                    Toast.makeText(this, "已载入编辑器：" + new File(resolvedPath).getName(), Toast.LENGTH_SHORT).show();
                } else {
                    try {
                        targetUrl = baseUrl + "&open=" + URLEncoder.encode(resolvedPath, "UTF-8");
                    } catch (Exception ignored) {
                    }
                }
            }
        }

        webView.loadUrl(targetUrl);
    }

    private String resolveUriToReadablePath(Uri uri) {
        if (uri == null) return null;
        String scheme = uri.getScheme();
        if ("file".equalsIgnoreCase(scheme)) {
            return uri.getPath();
        }
        if (!"content".equalsIgnoreCase(scheme)) {
            return null;
        }

        // 1. Handle standard ExternalStorage DocumentsProvider (primary:...)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.KITKAT
                && DocumentsContract.isDocumentUri(this, uri)
                && "com.android.externalstorage.documents".equals(uri.getAuthority())) {
            String docId = DocumentsContract.getDocumentId(uri);
            String[] parts = docId.split(":", 2);
            if (parts.length == 2 && "primary".equalsIgnoreCase(parts[0])) {
                File candidate = new File(Environment.getExternalStorageDirectory(), parts[1]);
                if (candidate.isFile() && candidate.canRead()) {
                    return candidate.getAbsolutePath();
                }
            }
        }

        // 2. Handle MT Manager / FileProvider URIs exposing direct storage path segments
        String uriPath = uri.getPath();
        if (uriPath != null) {
            int storageIdx = uriPath.indexOf("/storage/");
            if (storageIdx >= 0) {
                File f = new File(uriPath.substring(storageIdx));
                if (f.isFile() && f.canRead()) {
                    return f.getAbsolutePath();
                }
            }
            String[] prefixes = {"/external_files/", "/sdcard/", "/root/"};
            for (String prefix : prefixes) {
                int idx = uriPath.indexOf(prefix);
                if (idx >= 0) {
                    String rel = uriPath.substring(idx + prefix.length());
                    File f = prefix.equals("/root/")
                            ? new File("/" + rel)
                            : new File(Environment.getExternalStorageDirectory(), rel);
                    if (f.isFile() && f.canRead()) {
                        return f.getAbsolutePath();
                    }
                }
            }
        }

        // 3. Query MediaStore _data column if available
        try (Cursor c = getContentResolver().query(uri, new String[]{"_data"}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int col = c.getColumnIndex("_data");
                if (col >= 0) {
                    String dataPath = c.getString(col);
                    if (dataPath != null && !dataPath.isEmpty()) {
                        File f = new File(dataPath);
                        if (f.isFile() && f.canRead()) {
                            return f.getAbsolutePath();
                        }
                    }
                }
            }
        } catch (Exception ignored) {
        }

        // 4. Fallback: stream content:// URI into app cache so LocalEditorServer can read it
        String displayName = queryDisplayName(uri);
        if (displayName == null || displayName.trim().isEmpty()) {
            displayName = "incoming_level.json";
        }
        displayName = displayName.replaceAll("[\\\\/:*?\"<>|]", "_");
        File incomingDir = new File(getCacheDir(), "incoming");
        if (!incomingDir.exists()) {
            //noinspection ResultOfMethodCallIgnored
            incomingDir.mkdirs();
        }
        File outFile = new File(incomingDir, displayName);
        try (InputStream is = getContentResolver().openInputStream(uri);
             FileOutputStream fos = new FileOutputStream(outFile)) {
            if (is == null) return null;
            byte[] buf = new byte[16384];
            int n;
            while ((n = is.read(buf)) != -1) {
                fos.write(buf, 0, n);
            }
            fos.flush();
            return outFile.getAbsolutePath();
        } catch (Exception e) {
            return null;
        }
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (idx >= 0) {
                    return c.getString(idx);
                }
            }
        } catch (Exception ignored) {
        }
        String last = uri.getLastPathSegment();
        if (last != null) {
            int slash = last.lastIndexOf('/');
            return slash >= 0 ? last.substring(slash + 1) : last;
        }
        return null;
    }

    @Override
    public void onBackPressed() {
        if (webView != null && webView.canGoBack()) {
            webView.goBack();
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastBackPressMs < 1800L) {
            super.onBackPressed();
        } else {
            lastBackPressMs = now;
            Toast.makeText(this, "再按一次退出编辑器", Toast.LENGTH_SHORT).show();
        }
    }

    private final class ShingForgeBridge {
        @JavascriptInterface
        public void setSystemBars(final boolean isDark, final String colorHex) {
            runOnUiThread(() -> {
                try {
                    Window window = getWindow();
                    if (window == null) return;
                    String fallback = isDark ? "#111b15" : "#f4f6f4";
                    int color;
                    try {
                        color = Color.parseColor(colorHex != null && !colorHex.trim().isEmpty() ? colorHex.trim() : fallback);
                    } catch (IllegalArgumentException ignored) {
                        color = Color.parseColor(fallback);
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS);
                        window.setStatusBarColor(color);
                        window.setNavigationBarColor(color);
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        WindowInsetsController ic = window.getInsetsController();
                        if (ic != null) {
                            int mask = WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
                                    | WindowInsetsController.APPEARANCE_LIGHT_NAVIGATION_BARS;
                            ic.setSystemBarsAppearance(isDark ? 0 : mask, mask);
                        }
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        View decor = window.getDecorView();
                        int flags = decor.getSystemUiVisibility();
                        if (isDark) {
                            flags &= ~View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                flags &= ~View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                            }
                        } else {
                            flags |= View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                                flags |= View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
                            }
                        }
                        decor.setSystemUiVisibility(flags);
                    }
                } catch (Exception ignored) {
                }
            });
        }
    }
}
