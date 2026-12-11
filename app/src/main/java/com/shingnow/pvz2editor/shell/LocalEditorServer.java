package com.shingnow.pvz2editor.shell;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;

/**
 * Lightweight 127.0.0.1 HTTP server on a fixed preferred port (18520..18529)
 * so WebView localStorage persists across launches, serving the user's local
 * PVZ2 Level Editor HTML and providing direct phone storage read/write endpoints.
 */
public final class LocalEditorServer {
    public static final String PREFS_NAME = "pvz2_shell_prefs";
    public static final String PREF_HTML_PATH = "editor_html_path";
    public static final String PREF_EXPORT_DIR = "export_dir";
    public static final String DEFAULT_EXPORT_DIR = "/storage/emulated/0/Download/PVZ2";

    private static final int PREFERRED_PORT_START = 18520;
    private static final int PREFERRED_PORT_END = 18529;
    private static final int MAX_BODY_BYTES = 64 * 1024 * 1024;
    private static final Object LOCK = new Object();

    private static ServerSocket serverSocket;
    private static Thread acceptThread;
    private static volatile Context appContext;

    private LocalEditorServer() {}

    public static int ensureStarted(Context context) throws IOException {
        synchronized (LOCK) {
            if (context != null) {
                appContext = context.getApplicationContext();
            }
            if (serverSocket != null && !serverSocket.isClosed()) {
                return serverSocket.getLocalPort();
            }
            ServerSocket ss = bindPreferredSocket();
            serverSocket = ss;
            Thread t = new Thread(() -> acceptLoop(ss), "pvz2-shell-http");
            t.setDaemon(true);
            t.start();
            acceptThread = t;
            return ss.getLocalPort();
        }
    }

    private static ServerSocket bindPreferredSocket() throws IOException {
        InetAddress loopback = InetAddress.getByName("127.0.0.1");
        for (int port = PREFERRED_PORT_START; port <= PREFERRED_PORT_END; port++) {
            try {
                return new ServerSocket(port, 50, loopback);
            } catch (IOException ignored) {
            }
        }
        return new ServerSocket(0, 50, loopback);
    }

    public static void stop() {
        synchronized (LOCK) {
            if (serverSocket != null) {
                try {
                    serverSocket.close();
                } catch (IOException ignored) {
                }
                serverSocket = null;
            }
            acceptThread = null;
        }
    }

    public static int getPort() {
        synchronized (LOCK) {
            return (serverSocket != null && !serverSocket.isClosed()) ? serverSocket.getLocalPort() : -1;
        }
    }

    public static String getHtmlPath(Context context) {
        SharedPreferences prefs = getPrefs(context);
        if (prefs == null) return "";
        String val = prefs.getString(PREF_HTML_PATH, "");
        return val == null ? "" : val.trim();
    }

    public static void setHtmlPath(Context context, String path) {
        SharedPreferences prefs = getPrefs(context);
        if (prefs != null) {
            prefs.edit().putString(PREF_HTML_PATH, path == null ? "" : path.trim()).apply();
        }
    }

    public static String getExportDir(Context context) {
        SharedPreferences prefs = getPrefs(context);
        if (prefs == null) return DEFAULT_EXPORT_DIR;
        String val = prefs.getString(PREF_EXPORT_DIR, DEFAULT_EXPORT_DIR);
        return (val == null || val.trim().isEmpty()) ? DEFAULT_EXPORT_DIR : val.trim();
    }

    public static void setExportDir(Context context, String dirPath) {
        SharedPreferences prefs = getPrefs(context);
        if (prefs != null) {
            String clean = dirPath == null ? "" : dirPath.trim();
            if (clean.isEmpty()) {
                prefs.edit().remove(PREF_EXPORT_DIR).apply();
            } else {
                prefs.edit().putString(PREF_EXPORT_DIR, clean).apply();
            }
        }
    }

    private static SharedPreferences getPrefs(Context context) {
        Context ctx = context != null ? context.getApplicationContext() : appContext;
        if (ctx == null) return null;
        return ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static void acceptLoop(ServerSocket ss) {
        while (!ss.isClosed()) {
            try {
                final Socket client = ss.accept();
                Thread worker = new Thread(() -> handleClient(client), "pvz2-shell-req");
                worker.setDaemon(true);
                worker.start();
            } catch (IOException e) {
                if (ss.isClosed()) {
                    break;
                }
            }
        }
    }

    private static void handleClient(Socket client) {
        try (Socket sock = client) {
            sock.setSoTimeout(30000);
            InputStream in = sock.getInputStream();
            OutputStream out = sock.getOutputStream();

            HttpRequest req = readHttpRequest(in);
            if (req == null) {
                return;
            }

            if ("OPTIONS".equalsIgnoreCase(req.method)) {
                writeHeaders(out, 204, "No Content", "text/plain; charset=utf-8", 0);
                out.flush();
                return;
            }

            String path = req.path;
            if ("GET".equalsIgnoreCase(req.method) && ("/".equals(path) || "/index.html".equals(path))) {
                serveEditorHtml(out);
                return;
            }

            if ("GET".equalsIgnoreCase(req.method) && "/api/ping".equals(path)) {
                writeJson(out, 200, "OK",
                        "{\"ok\":true,\"port\":" + getPort() + ",\"app\":\"pvz2-editor-shell\"}");
                return;
            }

            if ("GET".equalsIgnoreCase(req.method) && "/api/config".equals(path)) {
                writeConfigJson(out);
                return;
            }

            if ("POST".equalsIgnoreCase(req.method) && "/api/config".equals(path)) {
                handleUpdateConfig(req, out);
                return;
            }

            if ("GET".equalsIgnoreCase(req.method) && "/api/list".equals(path)) {
                handleListFiles(req, out);
                return;
            }

            if ("GET".equalsIgnoreCase(req.method) && "/api/read".equals(path)) {
                handleReadFile(req, out);
                return;
            }

            if ("POST".equalsIgnoreCase(req.method) && "/api/save".equals(path)) {
                handleSaveFile(req, out);
                return;
            }

            writeJson(out, 404, "Not Found", "{\"ok\":false,\"error\":\"Not found\"}");
        } catch (IOException ignored) {
        }
    }

    private static void writeConfigJson(OutputStream out) throws IOException {
        String htmlPath = getHtmlPath(appContext);
        String exportDir = getExportDir(appContext);
        String json = "{\"ok\":true,\"htmlPath\":\"" + escapeJson(htmlPath)
                + "\",\"exportDir\":\"" + escapeJson(exportDir)
                + "\",\"defaultExportDir\":\"" + escapeJson(DEFAULT_EXPORT_DIR) + "\"}";
        writeJson(out, 200, "OK", json);
    }

    private static void handleUpdateConfig(HttpRequest req, OutputStream out) throws IOException {
        String resetExport = extractQueryParam(req.query, "resetExportDir");
        if ("1".equals(resetExport) || "true".equalsIgnoreCase(resetExport)) {
            setExportDir(appContext, "");
        } else {
            String exportDir = extractQueryParam(req.query, "exportDir");
            if (exportDir != null && !exportDir.trim().isEmpty()) {
                File dir = new File(exportDir.trim());
                if (!dir.exists() && !dir.mkdirs()) {
                    writeJson(out, 400, "Bad Request",
                            "{\"ok\":false,\"error\":\"Cannot access directory: " + escapeJson(exportDir) + "\"}");
                    return;
                }
                if (!dir.isDirectory()) {
                    writeJson(out, 400, "Bad Request",
                            "{\"ok\":false,\"error\":\"Not a directory: " + escapeJson(exportDir) + "\"}");
                    return;
                }
                setExportDir(appContext, dir.getAbsolutePath());
            }
        }

        String htmlPath = extractQueryParam(req.query, "htmlPath");
        if (htmlPath != null && !htmlPath.trim().isEmpty()) {
            File f = new File(htmlPath.trim());
            if (!f.isFile() || !f.canRead()) {
                writeJson(out, 404, "Not Found",
                        "{\"ok\":false,\"error\":\"HTML file not found: " + escapeJson(htmlPath) + "\"}");
                return;
            }
            setHtmlPath(appContext, f.getAbsolutePath());
        }

        writeConfigJson(out);
    }

    private static void serveEditorHtml(OutputStream out) throws IOException {
        String htmlPath = getHtmlPath(appContext);
        File file = htmlPath.isEmpty() ? null : new File(htmlPath);
        if (file == null || !file.isFile() || !file.canRead()) {
            String pickerHtml = buildSetupHtmlPage(htmlPath);
            byte[] bytes = pickerHtml.getBytes(StandardCharsets.UTF_8);
            writeHeaders(out, 200, "OK", "text/html; charset=utf-8", bytes.length);
            out.write(bytes);
            out.flush();
            return;
        }

        long len = file.length();
        writeHeaders(out, 200, "OK", "text/html; charset=utf-8", len);
        try (InputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        out.flush();
    }

    private static void handleSaveFile(HttpRequest req, OutputStream out) throws IOException {
        String rawName = extractQueryParam(req.query, "name");
        String safeName = sanitizeFilename(rawName);
        String reqDir = extractQueryParam(req.query, "dir");
        String exportDirPath = (reqDir != null && !reqDir.trim().isEmpty())
                ? reqDir.trim()
                : getExportDir(appContext);

        File dir = new File(exportDirPath);
        if (!dir.exists() && !dir.mkdirs()) {
            writeJson(out, 500, "Internal Server Error",
                    "{\"ok\":false,\"error\":\"Cannot create directory: " + escapeJson(exportDirPath) + "\"}");
            return;
        }
        File target = new File(dir, safeName);
        try (FileOutputStream fos = new FileOutputStream(target)) {
            fos.write(req.body);
            fos.flush();
        } catch (IOException e) {
            writeJson(out, 500, "Internal Server Error",
                    "{\"ok\":false,\"error\":\"" + escapeJson(String.valueOf(e.getMessage())) + "\"}");
            return;
        }
        writeJson(out, 200, "OK",
                "{\"ok\":true,\"path\":\"" + escapeJson(target.getAbsolutePath()) + "\"}");
    }

    private static void handleListFiles(HttpRequest req, OutputStream out) throws IOException {
        String exportDirPath = getExportDir(appContext);
        String reqDir = extractQueryParam(req.query, "dir");
        String mode = extractQueryParam(req.query, "mode");
        if (mode == null || mode.trim().isEmpty()) {
            mode = "level";
        } else {
            mode = mode.trim().toLowerCase(Locale.ROOT);
        }

        File dirFile = (reqDir != null && !reqDir.trim().isEmpty()) ? new File(reqDir.trim()) : null;
        if (dirFile == null || !dirFile.isDirectory()) {
            File exp = new File(exportDirPath);
            if (exp.isDirectory()) {
                dirFile = exp;
            } else {
                File dl = new File("/storage/emulated/0/Download");
                dirFile = dl.isDirectory() ? dl : new File("/storage/emulated/0");
            }
        }
        if (!dirFile.isDirectory()) {
            writeJson(out, 404, "Not Found",
                    "{\"ok\":false,\"error\":\"Directory not found: " + escapeJson(dirFile.getAbsolutePath()) + "\"}");
            return;
        }

        File[] rawList = dirFile.listFiles();
        StringBuilder entriesJson = new StringBuilder("[");
        if (rawList != null) {
            Arrays.sort(rawList, (a, b) -> {
                if (a.isDirectory() != b.isDirectory()) {
                    return a.isDirectory() ? -1 : 1;
                }
                return a.getName().compareToIgnoreCase(b.getName());
            });
            boolean first = true;
            for (File f : rawList) {
                boolean isDir = f.isDirectory();
                if (!isDir) {
                    if ("dir".equals(mode)) {
                        continue;
                    }
                    String lower = f.getName().toLowerCase(Locale.ROOT);
                    if ("html".equals(mode)) {
                        if (!lower.endsWith(".html") && !lower.endsWith(".htm")) {
                            continue;
                        }
                    } else {
                        if (!lower.endsWith(".json") && !lower.endsWith(".rton")) {
                            continue;
                        }
                    }
                }
                if (!f.canRead()) {
                    continue;
                }
                if (!first) entriesJson.append(',');
                first = false;
                entriesJson.append("{\"name\":\"").append(escapeJson(f.getName()))
                        .append("\",\"path\":\"").append(escapeJson(f.getAbsolutePath()))
                        .append("\",\"isDir\":").append(isDir)
                        .append(",\"size\":").append(isDir ? 0L : f.length())
                        .append('}');
            }
        }
        entriesJson.append(']');

        String parent = dirFile.getParent();
        String json = "{\"ok\":true,\"dir\":\"" + escapeJson(dirFile.getAbsolutePath())
                + "\",\"parent\":\"" + escapeJson(parent == null ? "" : parent)
                + "\",\"exportDir\":\"" + escapeJson(exportDirPath)
                + "\",\"entries\":" + entriesJson + "}";
        writeJson(out, 200, "OK", json);
    }

    private static void handleReadFile(HttpRequest req, OutputStream out) throws IOException {
        String filePath = extractQueryParam(req.query, "path");
        if (filePath == null || filePath.trim().isEmpty()) {
            writeJson(out, 400, "Bad Request", "{\"ok\":false,\"error\":\"Missing path\"}");
            return;
        }
        File file = new File(filePath.trim());
        if (!file.isFile() || !file.canRead()) {
            writeJson(out, 404, "Not Found",
                    "{\"ok\":false,\"error\":\"File not found: " + escapeJson(file.getAbsolutePath()) + "\"}");
            return;
        }
        long len = file.length();
        if (len > MAX_BODY_BYTES) {
            writeJson(out, 413, "Payload Too Large", "{\"ok\":false,\"error\":\"File exceeds 64MB limit\"}");
            return;
        }
        writeHeaders(out, 200, "OK", "application/octet-stream", len);
        try (InputStream fis = new FileInputStream(file)) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = fis.read(buf)) != -1) {
                out.write(buf, 0, n);
            }
        }
        out.flush();
    }

    private static HttpRequest readHttpRequest(InputStream in) throws IOException {
        ByteArrayOutputStream headerBuf = new ByteArrayOutputStream(1024);
        byte[] tmp = new byte[4096];
        int headerEnd = -1;
        byte[] rawSoFar = null;

        while (headerBuf.size() < 65536) {
            int n = in.read(tmp);
            if (n == -1) {
                return null;
            }
            headerBuf.write(tmp, 0, n);
            rawSoFar = headerBuf.toByteArray();
            headerEnd = indexOfHeaderEnd(rawSoFar);
            if (headerEnd != -1) {
                break;
            }
        }
        if (headerEnd == -1 || rawSoFar == null) {
            return null;
        }

        String headerStr = new String(rawSoFar, 0, headerEnd, StandardCharsets.ISO_8859_1);
        String[] lines = headerStr.split("\r\n");
        if (lines.length == 0) {
            return null;
        }
        String[] reqLine = lines[0].split(" ");
        if (reqLine.length < 2) {
            return null;
        }

        String method = reqLine[0].trim();
        String target = reqLine[1].trim();
        String path = target;
        String query = "";
        int qIdx = target.indexOf('?');
        if (qIdx >= 0) {
            path = target.substring(0, qIdx);
            query = target.substring(qIdx + 1);
        }

        int contentLength = 0;
        for (int i = 1; i < lines.length; i++) {
            int colon = lines[i].indexOf(':');
            if (colon > 0) {
                String k = lines[i].substring(0, colon).trim().toLowerCase(Locale.ROOT);
                if ("content-length".equals(k)) {
                    try {
                        contentLength = Integer.parseInt(lines[i].substring(colon + 1).trim());
                    } catch (NumberFormatException ignored) {
                    }
                }
            }
        }

        if (contentLength < 0 || contentLength > MAX_BODY_BYTES) {
            throw new IOException("Invalid Content-Length: " + contentLength);
        }

        int bodyStart = headerEnd + 4;
        int alreadyRead = rawSoFar.length - bodyStart;
        byte[] body = new byte[contentLength];
        int copied = Math.min(Math.max(alreadyRead, 0), contentLength);
        if (copied > 0) {
            System.arraycopy(rawSoFar, bodyStart, body, 0, copied);
        }
        int offset = copied;
        while (offset < contentLength) {
            int n = in.read(body, offset, contentLength - offset);
            if (n == -1) {
                throw new IOException("Unexpected EOF reading request body");
            }
            offset += n;
        }
        return new HttpRequest(method, path, query, body);
    }

    private static int indexOfHeaderEnd(byte[] buf) {
        for (int i = 0; i <= buf.length - 4; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                return i;
            }
        }
        return -1;
    }

    private static String extractQueryParam(String query, String key) {
        if (query == null || query.isEmpty()) return null;
        String[] pairs = query.split("&");
        for (String pair : pairs) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                String k = URLDecoder.decode(pair.substring(0, eq), "UTF-8");
                if (key.equals(k)) {
                    return URLDecoder.decode(pair.substring(eq + 1), "UTF-8");
                }
            } catch (Exception ignored) {
            }
        }
        return null;
    }

    private static String sanitizeFilename(String raw) {
        if (raw == null) return "export.bin";
        String s = raw.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) {
            s = s.substring(slash + 1);
        }
        s = s.replace("..", "").replaceAll("[\\x00-\\x1F:*?\"<>|]", "_").trim();
        if (s.isEmpty() || ".".equals(s)) {
            return "export.bin";
        }
        return s;
    }

    private static void writeHeaders(OutputStream out, int code, String reason, String contentType, long len) throws IOException {
        StringBuilder sb = new StringBuilder();
        sb.append("HTTP/1.1 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append("Content-Type: ").append(contentType).append("\r\n");
        sb.append("Content-Length: ").append(len).append("\r\n");
        sb.append("Cache-Control: no-store\r\n");
        sb.append("Access-Control-Allow-Origin: *\r\n");
        sb.append("Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n");
        sb.append("Access-Control-Allow-Headers: Content-Type\r\n");
        sb.append("Connection: close\r\n\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.ISO_8859_1));
    }

    private static void writeJson(OutputStream out, int code, String reason, String json) throws IOException {
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        writeHeaders(out, code, reason, "application/json; charset=utf-8", bytes.length);
        out.write(bytes);
        out.flush();
    }

    private static String escapeJson(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            switch (c) {
                case '\\' -> sb.append("\\\\");
                case '"' -> sb.append("\\\"");
                case '\r' -> sb.append("\\r");
                case '\n' -> sb.append("\\n");
                case '\t' -> sb.append("\\t");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String escapeHtml(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;")
                .replace("<", "&lt;")
                .replace(">", "&gt;")
                .replace("\"", "&quot;");
    }

    private static String buildSetupHtmlPage(String currentHtmlPath) {
        String tip = (currentHtmlPath == null || currentHtmlPath.isEmpty())
                ? "首次使用请选择手机中的 <code>PVZ2关卡编辑器 vX.Y.Z.html</code>，或在 MT 管理器中直接点击该 HTML 并选择本应用打开。"
                : "未找到已保存的 HTML 文件：<code>" + escapeHtml(currentHtmlPath) + "</code>，请重新选择：";
        return "<!doctype html><html><head><meta charset='utf-8'>"
                + "<meta name='viewport' content='width=device-width,initial-scale=1'>"
                + "<title>选择 PVZ2 关卡编辑器 HTML</title>"
                + "<style>"
                + "body{margin:0;padding:16px;font-family:sans-serif;background:#111b15;color:#e5efe8;line-height:1.5;}"
                + ".card{max-width:560px;margin:0 auto;background:#18261e;border-radius:16px;padding:16px;}"
                + "h2{margin:0 0 8px;font-size:18px;color:#86efac;}"
                + "p{margin:0 0 12px;font-size:13px;color:#b8cabf;}"
                + "code{background:#22342a;padding:2px 6px;border-radius:6px;word-break:break-all;}"
                + ".bar{display:flex;gap:8px;flex-wrap:wrap;margin-bottom:10px;}"
                + ".btn{border:none;border-radius:999px;padding:7px 12px;background:#24382d;color:#e5efe8;font-size:12.5px;cursor:pointer;}"
                + ".path{font-family:monospace;font-size:11.5px;background:#0e1712;padding:7px 10px;border-radius:8px;color:#9eb5a6;word-break:break-all;margin-bottom:10px;}"
                + ".list{display:flex;flex-direction:column;gap:6px;max-height:58vh;overflow-y:auto;}"
                + ".row{display:flex;justify-content:space-between;align-items:center;gap:8px;width:100%;text-align:left;border:none;border-radius:10px;padding:10px 12px;background:#203127;color:#e5efe8;font-size:13px;cursor:pointer;}"
                + ".row.dir{color:#86efac;font-weight:600;}"
                + ".meta{font-family:monospace;font-size:11px;color:#9eb5a6;flex-shrink:0;}"
                + ".empty{padding:24px 8px;text-align:center;color:#9eb5a6;font-size:13px;}"
                + "</style></head><body><div class='card'>"
                + "<h2>绑定 PVZ2 关卡编辑器</h2>"
                + "<p>" + tip + "</p>"
                + "<div class='bar'>"
                + "<button class='btn' id='btnUp'>上级目录</button>"
                + "<button class='btn' id='btnDl'>Download</button>"
                + "<button class='btn' id='btnRoot'>手机根目录</button>"
                + "</div>"
                + "<div class='path' id='curPath'>/storage/emulated/0/Download</div>"
                + "<div class='list' id='list'><div class='empty'>读取中...</div></div>"
                + "</div><script>"
                + "let curDir='/storage/emulated/0/Download',parentDir='';"
                + "async function loadDir(d){"
                + "const list=document.getElementById('list');"
                + "list.innerHTML='<div class=\"empty\">读取目录中...</div>';"
                + "try{const r=await fetch('/api/list?mode=html&dir='+encodeURIComponent(d));"
                + "const data=await r.json();"
                + "if(!data.ok)throw new Error(data.error||'读取失败');"
                + "curDir=data.dir;parentDir=data.parent||'';"
                + "document.getElementById('curPath').textContent=curDir;"
                + "document.getElementById('btnUp').disabled=!parentDir;"
                + "const entries=data.entries||[];"
                + "if(!entries.length){list.innerHTML='<div class=\"empty\">当前目录没有子文件夹或 .html 文件</div>';return;}"
                + "list.innerHTML='';"
                + "for(const item of entries){"
                + "const b=document.createElement('button');b.type='button';b.className='row'+(item.isDir?' dir':'');"
                + "const n=document.createElement('span');n.textContent=item.isDir?('📁 '+item.name):item.name;"
                + "const m=document.createElement('span');m.className='meta';m.textContent=item.isDir?'>':Math.round((item.size||0)/1024)+' KB';"
                + "b.appendChild(n);b.appendChild(m);"
                + "b.onclick=async()=>{"
                + "if(item.isDir){loadDir(item.path);return;}"
                + "const sr=await fetch('/api/config?htmlPath='+encodeURIComponent(item.path),{method:'POST'});"
                + "const sd=await sr.json();"
                + "if(sd.ok){location.replace('/'+(location.search||'?mt_bridge=1'));}else{alert(sd.error||'设置失败');}"
                + "};list.appendChild(b);}"
                + "}catch(e){list.innerHTML='<div class=\"empty\">'+e.message+'（若刚授予权限请刷新重试）</div>';}}"
                + "document.getElementById('btnUp').onclick=()=>{if(parentDir)loadDir(parentDir);};"
                + "document.getElementById('btnDl').onclick=()=>loadDir('/storage/emulated/0/Download');"
                + "document.getElementById('btnRoot').onclick=()=>loadDir('/storage/emulated/0');"
                + "loadDir(curDir);"
                + "</script></body></html>";
    }

    private static final class HttpRequest {
        final String method;
        final String path;
        final String query;
        final byte[] body;

        HttpRequest(String method, String path, String query, byte[] body) {
            this.method = method;
            this.path = path;
            this.query = query;
            this.body = body;
        }
    }
}
