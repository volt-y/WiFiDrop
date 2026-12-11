package com.volty.wifidrop2;

import android.app.Notification;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.media.MediaScannerConnection;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Environment;
import android.os.Handler;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.text.ClipboardManager;

import java.io.BufferedInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

public class ServerService extends Service {

    public static final int PORT = 8080;
    private static final int NOTIF_ID = 1;
    private static final int BUFFER_SIZE = 32 * 1024;
    private static final int MAX_TEXT_BYTES = 1024 * 1024;
    private static final int MAX_HEADER_CHARS = 16 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 30 * 1000;

    // State shared with MainActivity (same process)
    public static volatile boolean running = false;
    public static volatile String status = "Tap Start to run the server.";
    public static volatile String lastText = "";
    private static volatile long startElapsed = 0;

    private final Handler handler = new Handler();
    private volatile ServerSocket serverSocket;
    private WifiManager.WifiLock wifiLock;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager nm;
    private Notification notification;
    private PendingIntent contentIntent;

    private final Runnable tick = new Runnable() {
        public void run() {
            if (!running) {
                return;
            }
            updateNotification();
            handler.postDelayed(this, 1000);
        }
    };

    /** One row of the "Installed Apps" table. */
    private static class AppRow {
        String label;
        String pkg;
        String ver;
        long size;      // -1 if the APK is not readable
        boolean system;
    }

    // ------------------------------------------------------------------
    // Service lifecycle
    // ------------------------------------------------------------------

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (running) {
            return START_NOT_STICKY;
        }

        final ServerSocket ss;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(PORT));
        } catch (IOException e) {
            status = "Cannot open port " + PORT + ": " + e.getMessage();
            stopSelf();
            return START_NOT_STICKY;
        }
        serverSocket = ss;
        running = true;
        startElapsed = SystemClock.elapsedRealtime();
        status = "Server running. Waiting for connections...";

        acquireLocks();

        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        contentIntent = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class), 0);
        notification = new Notification(android.R.drawable.stat_sys_upload,
                "WiFi Drop is running", System.currentTimeMillis());
        notification.flags |= Notification.FLAG_ONGOING_EVENT | Notification.FLAG_NO_CLEAR;
        updateNotification();
        startForeground(NOTIF_ID, notification);
        handler.postDelayed(tick, 1000);

        new Thread(new Runnable() {
            public void run() {
                acceptLoop(ss);
            }
        }).start();

        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        running = false;
        handler.removeCallbacks(tick);
        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        releaseLocks();
        stopForeground(true);
        status = "Server stopped.";
        super.onDestroy();
    }

    private void updateNotification() {
        String ip = getLocalIp(this);
        String link = (ip == null) ? "No network" : "http://" + ip + ":" + PORT;
        notification.setLatestEventInfo(this,
                "WiFi Drop - uptime " + formatUptime(), link, contentIntent);
        nm.notify(NOTIF_ID, notification);
    }

    public static String formatUptime() {
        long s = (SystemClock.elapsedRealtime() - startElapsed) / 1000;
        if (s < 0) {
            s = 0;
        }
        return String.format(Locale.US, "%02d:%02d:%02d", s / 3600, (s / 60) % 60, s % 60);
    }

    private void acquireLocks() {
        try {
            WifiManager wm = (WifiManager) getSystemService(WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "WiFiDrop");
                wifiLock.acquire();
            }
        } catch (Exception ignored) {
        }
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "WiFiDrop");
            wakeLock.acquire();
        } catch (Exception ignored) {
        }
    }

    private void releaseLocks() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {
        }
        wifiLock = null;
        try {
            if (wakeLock != null && wakeLock.isHeld()) {
                wakeLock.release();
            }
        } catch (Exception ignored) {
        }
        wakeLock = null;
    }

    public static String getLocalIp(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getSystemService(WIFI_SERVICE);
            if (wm != null) {
                WifiInfo wi = wm.getConnectionInfo();
                int ip = (wi != null) ? wi.getIpAddress() : 0;
                if (ip != 0) {
                    return (ip & 0xff) + "." + ((ip >> 8) & 0xff) + "."
                            + ((ip >> 16) & 0xff) + "." + ((ip >> 24) & 0xff);
                }
            }
            // Fallback (e.g. phone acting as a hotspot)
            Enumeration<NetworkInterface> nis = NetworkInterface.getNetworkInterfaces();
            while (nis != null && nis.hasMoreElements()) {
                NetworkInterface ni = nis.nextElement();
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (!a.isLoopbackAddress() && a instanceof Inet4Address) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    // ------------------------------------------------------------------
    // Networking
    // ------------------------------------------------------------------

    private void acceptLoop(ServerSocket ss) {
        while (running) {
            try {
                final Socket client = ss.accept();
                new Thread(new Runnable() {
                    public void run() {
                        handleClient(client);
                    }
                }).start();
            } catch (IOException e) {
                if (!running) {
                    break;
                }
            }
        }
    }

    private void handleClient(Socket s) {
        try {
            s.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream out = s.getOutputStream();
            try {
                route(in, out);
            } catch (IOException e) {
                status = "Error: " + e.getMessage();
                try {
                    sendText(out, 500, "Internal Server Error", "Error: " + e.getMessage());
                } catch (IOException ignored) {
                }
            }
        } catch (IOException ignored) {
        } finally {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void route(InputStream in, OutputStream out) throws IOException {
        String head = readHead(in);
        if (head == null) {
            return;
        }
        String[] lines = head.split("\r\n");
        String[] requestLine = lines[0].split(" ");
        if (requestLine.length < 2) {
            sendText(out, 400, "Bad Request", "Bad request");
            return;
        }
        String method = requestLine[0];
        String target = requestLine[1];

        long contentLength = -1;
        for (int i = 1; i < lines.length; i++) {
            int c = lines[i].indexOf(':');
            if (c > 0 && lines[i].substring(0, c).trim().equalsIgnoreCase("content-length")) {
                try {
                    contentLength = Long.parseLong(lines[i].substring(c + 1).trim());
                } catch (NumberFormatException ignored) {
                }
            }
        }

        String path = target;
        String query = "";
        int q = target.indexOf('?');
        if (q >= 0) {
            path = target.substring(0, q);
            query = target.substring(q + 1);
        }
        Map<String, String> params = parseQuery(query);

        if (method.equals("POST") && path.equals("/upload")) {
            receiveFile(in, out, params.get("dir"), params.get("name"), contentLength);
        } else if (method.equals("POST") && path.equals("/text")) {
            receiveText(in, out, contentLength);
        } else if (method.equals("GET") && path.equals("/_clipboard")) {
            sendClipboard(out);
        } else if (method.equals("GET") && path.equals("/_apps")) {
            sendBytes(out, 200, "OK", "text/html; charset=utf-8",
                    buildAppsPage().getBytes("UTF-8"));
        } else if (method.equals("GET") && path.equals("/apk") && params.containsKey("pkg")) {
            sendApk(out, params.get("pkg"));
        } else if (method.equals("GET")) {
            browse(out, decodePath(path));
        } else {
            sendText(out, 404, "Not Found", "Not found");
        }
    }

    private String readHead(InputStream in) throws IOException {
        StringBuilder sb = new StringBuilder();
        int b;
        try {
            while ((b = in.read()) != -1) {
                sb.append((char) b);
                int n = sb.length();
                if (n >= 4 && sb.charAt(n - 1) == '\n' && sb.charAt(n - 2) == '\r'
                        && sb.charAt(n - 3) == '\n' && sb.charAt(n - 4) == '\r') {
                    return sb.toString();
                }
                if (n > MAX_HEADER_CHARS) {
                    return null;
                }
            }
        } catch (SocketTimeoutException e) {
            return null;
        }
        return null;
    }

    private Map<String, String> parseQuery(String query) {
        Map<String, String> map = new HashMap<String, String>();
        if (query == null || query.length() == 0) {
            return map;
        }
        String[] pairs = query.split("&");
        for (int i = 0; i < pairs.length; i++) {
            String p = pairs[i];
            int eq = p.indexOf('=');
            try {
                if (eq >= 0) {
                    map.put(URLDecoder.decode(p.substring(0, eq), "UTF-8"),
                            URLDecoder.decode(p.substring(eq + 1), "UTF-8"));
                } else {
                    map.put(URLDecoder.decode(p, "UTF-8"), "");
                }
            } catch (Exception ignored) {
            }
        }
        return map;
    }

    /** Decodes a URL path ('+' is a literal plus in paths, not a space). */
    private static String decodePath(String p) {
        try {
            return URLDecoder.decode(p.replace("+", "%2B"), "UTF-8");
        } catch (Exception e) {
            return p;
        }
    }

    // ------------------------------------------------------------------
    // Path handling: URL path == path under the storage root (/sdcard)
    // ------------------------------------------------------------------

    private static File storageRoot() {
        if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            return null;
        }
        return Environment.getExternalStorageDirectory();
    }

    /** Resolves a logical path like "/Download/x" to a File, or null if outside the root. */
    private static File resolve(String logical) {
        try {
            File root = storageRoot();
            if (root == null || logical == null) {
                return null;
            }
            String rc = root.getCanonicalPath();
            File f = new File(root, logical).getCanonicalFile();
            String p = f.getPath();
            if (p.equals(rc) || p.startsWith(rc + "/")) {
                return f;
            }
        } catch (IOException ignored) {
        }
        return null;
    }

    private static String logicalPath(File f) {
        try {
            String rc = storageRoot().getCanonicalPath();
            String p = f.getCanonicalPath().substring(rc.length());
            return p.length() == 0 ? "/" : p;
        } catch (Exception e) {
            return "/";
        }
    }

    private static String encodePath(String logical) {
        String[] parts = logical.split("/");
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].length() == 0) {
                continue;
            }
            sb.append('/').append(urlEncode(parts[i]));
        }
        return sb.length() == 0 ? "/" : sb.toString();
    }

    private static String childLogical(String parent, String name) {
        return parent.equals("/") ? "/" + name : parent + "/" + name;
    }

    // ------------------------------------------------------------------
    // Browse (list a folder or download a file)
    // ------------------------------------------------------------------

    private void browse(OutputStream out, String path) throws IOException {
        if (storageRoot() == null) {
            sendText(out, 503, "Service Unavailable", "Storage not available");
            return;
        }
        File f = resolve(path);
        if (f == null || !f.exists()) {
            sendText(out, 404, "Not Found", "Not found: " + path);
            return;
        }
        if (f.isDirectory()) {
            sendBytes(out, 200, "OK", "text/html; charset=utf-8",
                    buildPage(f).getBytes("UTF-8"));
        } else {
            streamFile(out, f, f.getName());
        }
    }

    /** Streams a file as an attachment using a 32 KB buffer (constant memory). */
    private void streamFile(OutputStream out, File f, String downloadName) throws IOException {
        long len = f.length();
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + len + "\r\n"
                + "Content-Disposition: attachment; filename=\"" + asciiFallback(downloadName)
                + "\"; filename*=UTF-8''" + urlEncode(downloadName) + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes("ISO-8859-1"));

        status = "Sending " + downloadName + " ...";
        byte[] buf = new byte[BUFFER_SIZE];
        FileInputStream fis = new FileInputStream(f);
        try {
            int n;
            while ((n = fis.read(buf)) > 0) {
                out.write(buf, 0, n);
            }
            out.flush();
        } finally {
            fis.close();
        }
        status = "Sent: " + downloadName;
    }

    // ------------------------------------------------------------------
    // Upload: device -> phone, streamed to disk in 32 KB chunks
    // ------------------------------------------------------------------

    private void receiveFile(InputStream in, OutputStream out, String dirPath,
                             String rawName, long len) throws IOException {
        if (len < 0) {
            sendText(out, 411, "Length Required", "Content-Length required");
            return;
        }
        File dir = resolve(dirPath == null ? "/" : dirPath);
        if (dir == null || !dir.isDirectory()) {
            sendText(out, 404, "Not Found", "Target folder not found");
            return;
        }
        if (!dir.canWrite()) {
            sendText(out, 403, "Forbidden", "Folder is not writable");
            return;
        }
        File f = uniqueFile(dir, sanitizeName(rawName));
        status = "Receiving " + f.getName() + " ...";

        byte[] buf = new byte[BUFFER_SIZE];
        long remaining = len;
        long lastUi = 0;
        boolean ok;
        FileOutputStream fos = new FileOutputStream(f);
        try {
            while (remaining > 0) {
                int want = (int) Math.min((long) buf.length, remaining);
                int n = in.read(buf, 0, want);
                if (n < 0) {
                    break;
                }
                fos.write(buf, 0, n);
                remaining -= n;

                long now = System.currentTimeMillis();
                if (now - lastUi > 700) {
                    lastUi = now;
                    status = "Receiving " + f.getName() + ": "
                            + (int) ((len - remaining) * 100 / len) + "%";
                }
            }
            ok = (remaining == 0);
        } catch (IOException e) {
            fos.close();
            f.delete();
            throw e;
        }
        fos.close();

        if (!ok) {
            f.delete();
            status = "Upload interrupted: " + f.getName();
            sendText(out, 400, "Bad Request", "Upload incomplete");
            return;
        }

        MediaScannerConnection.scanFile(this,
                new String[] { f.getAbsolutePath() }, null, null);
        status = "Saved " + f.getName() + " (" + humanSize(len) + ") to " + logicalPath(dir);
        sendText(out, 200, "OK", "Saved as " + f.getName());
    }

    // ------------------------------------------------------------------
    // Text/URL -> phone clipboard (PC -> phone)
    // ------------------------------------------------------------------

    private void receiveText(InputStream in, OutputStream out, long len) throws IOException {
        if (len < 0 || len > MAX_TEXT_BYTES) {
            sendText(out, 413, "Request Entity Too Large", "Text missing or larger than 1 MB");
            return;
        }
        byte[] data = new byte[(int) len];
        int off = 0;
        while (off < data.length) {
            int n = in.read(data, off, data.length - off);
            if (n < 0) {
                throw new IOException("Connection closed early");
            }
            off += n;
        }
        final String text = new String(data, "UTF-8");
        lastText = text;

        // Legacy ClipboardManager must be touched from a Looper thread; the handler is on main.
        handler.post(new Runnable() {
            public void run() {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    cm.setText(text);
                    status = "Text received and copied to clipboard.";
                } catch (Exception e) {
                    status = "Text received (clipboard error: " + e.getMessage() + ")";
                }
            }
        });
        sendText(out, 200, "OK", "OK");
    }

    // ------------------------------------------------------------------
    // Phone clipboard -> browser (phone -> PC)
    // ------------------------------------------------------------------

    /** Reads the phone clipboard on the main thread and waits up to 3 s for the result. */
    private String readClipboard() {
        final String[] box = new String[1];
        final CountDownLatch latch = new CountDownLatch(1);
        handler.post(new Runnable() {
            public void run() {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    CharSequence cs = cm.getText();
                    box[0] = (cs == null) ? "" : cs.toString();
                } catch (Exception e) {
                    box[0] = null;
                } finally {
                    latch.countDown();
                }
            }
        });
        try {
            latch.await(3, TimeUnit.SECONDS);
        } catch (InterruptedException ignored) {
        }
        return box[0];
    }

    private void sendClipboard(OutputStream out) throws IOException {
        String text = readClipboard();
        if (text == null) {
            sendText(out, 500, "Internal Server Error", "Could not read the phone clipboard");
            return;
        }
        status = "Phone clipboard read by browser (" + text.length() + " chars).";
        sendText(out, 200, "OK", text);
    }

    // ------------------------------------------------------------------
    // Installed apps: list + APK download
    // ------------------------------------------------------------------

    /** Returns the readable APK file of an app, or null (e.g. protected / forward-locked). */
    private static File apkFile(ApplicationInfo ai) {
        if (ai.publicSourceDir != null) {
            File f = new File(ai.publicSourceDir);
            if (f.isFile() && f.canRead()) {
                return f;
            }
        }
        if (ai.sourceDir != null) {
            File f = new File(ai.sourceDir);
            if (f.isFile() && f.canRead()) {
                return f;
            }
        }
        return null;
    }

    /** Builds a clean download name such as "My_App_v1.0.apk". */
    private static String apkFileName(PackageManager pm, ApplicationInfo ai) {
        CharSequence cs = pm.getApplicationLabel(ai);
        String label = (cs == null) ? "" : cs.toString().trim();
        if (label.length() == 0) {
            label = ai.packageName;
        }
        String base = sanitizeName(label).replace(' ', '_');

        String ver = null;
        try {
            PackageInfo pi = pm.getPackageInfo(ai.packageName, 0);
            ver = (pi.versionName != null && pi.versionName.trim().length() > 0)
                    ? pi.versionName.trim() : String.valueOf(pi.versionCode);
        } catch (Exception ignored) {
        }
        if (ver == null) {
            return base + ".apk";
        }
        ver = sanitizeName(ver).replace(' ', '_');
        boolean hasV = ver.length() > 1 && (ver.charAt(0) == 'v' || ver.charAt(0) == 'V')
                && Character.isDigit(ver.charAt(1));
        return base + (hasV ? "_" : "_v") + ver + ".apk";
    }

    private void sendApk(OutputStream out, String pkg) throws IOException {
        PackageManager pm = getPackageManager();
        ApplicationInfo ai;
        try {
            ai = pm.getApplicationInfo(pkg, 0);
        } catch (PackageManager.NameNotFoundException e) {
            sendText(out, 404, "Not Found", "App not installed: " + pkg);
            return;
        }
        File f = apkFile(ai);
        if (f == null) {
            sendText(out, 403, "Forbidden", "This APK is protected and cannot be read");
            return;
        }
        streamFile(out, f, apkFileName(pm, ai));
    }

    private String buildAppsPage() {
        PackageManager pm = getPackageManager();
        List<ApplicationInfo> list = pm.getInstalledApplications(0);
        ArrayList<AppRow> rows = new ArrayList<AppRow>();
        int userCount = 0;
        int sysCount = 0;

        for (int i = 0; i < list.size(); i++) {
            ApplicationInfo ai = list.get(i);
            AppRow r = new AppRow();
            r.pkg = ai.packageName;
            CharSequence cs = pm.getApplicationLabel(ai);
            r.label = (cs == null || cs.toString().trim().length() == 0)
                    ? ai.packageName : cs.toString();
            r.system = (ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0;
            File f = apkFile(ai);
            r.size = (f == null) ? -1 : f.length();
            try {
                PackageInfo pi = pm.getPackageInfo(ai.packageName, 0);
                r.ver = (pi.versionName != null) ? pi.versionName
                        : String.valueOf(pi.versionCode);
            } catch (Exception e) {
                r.ver = "?";
            }
            if (r.system) {
                sysCount++;
            } else {
                userCount++;
            }
            rows.add(r);
        }
        Collections.sort(rows, new Comparator<AppRow>() {
            public int compare(AppRow a, AppRow b) {
                return a.label.compareToIgnoreCase(b.label);
            }
        });

        StringBuilder sb = pageStart("Installed Apps", true);

        sb.append("<div class='card'><h3>Installed apps</h3>")
          .append("<input type='text' id='q' placeholder='Search name or package...' ")
          .append("oninput='flt()' style='width:100%;box-sizing:border-box;padding:6px;font-size:14px'>")
          .append("<p><label><input type='checkbox' id='sys' onclick='flt()'> Show system apps (")
          .append(sysCount).append(")</label> &nbsp; <span class='pkg'>")
          .append(userCount).append(" user apps</span></p>")
          .append("<table>");

        for (int i = 0; i < rows.size(); i++) {
            AppRow r = rows.get(i);
            String q = (r.label + " " + r.pkg).toLowerCase(Locale.US);
            sb.append("<tr").append(r.system ? " class='sys'" : "")
              .append(" data-q='").append(escapeHtml(q)).append("'><td><b>")
              .append(escapeHtml(r.label)).append("</b><br><span class='pkg'>")
              .append(escapeHtml(r.pkg)).append(" &middot; v")
              .append(escapeHtml(r.ver)).append("</span></td><td class='s'>");
            if (r.size >= 0) {
                sb.append(humanSize(r.size)).append("<br><a href='/apk?pkg=")
                  .append(urlEncode(r.pkg)).append("'>Download APK</a>");
            } else {
                sb.append("<span class='pkg'>not readable</span>");
            }
            sb.append("</td></tr>");
        }
        sb.append("</table></div>");

        sb.append("<script>")
          .append("function $(i){return document.getElementById(i);}")
          .append("function flt(){var q=$('q').value.toLowerCase();var s=$('sys').checked;")
          .append("var r=document.getElementsByTagName('tr');")
          .append("for(var i=0;i<r.length;i++){var d=r[i].getAttribute('data-q');")
          .append("if(d===null){continue;}")
          .append("var hide=(r[i].className.indexOf('sys')>=0&&!s)||d.indexOf(q)<0;")
          .append("r[i].style.display=hide?'none':'';}}")
          .append("flt();")
          .append("</script></body></html>");
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Responses
    // ------------------------------------------------------------------

    private void sendText(OutputStream out, int code, String reason, String body)
            throws IOException {
        sendBytes(out, code, reason, "text/plain; charset=utf-8", body.getBytes("UTF-8"));
    }

    private void sendBytes(OutputStream out, int code, String reason, String type, byte[] body)
            throws IOException {
        String header = "HTTP/1.1 " + code + " " + reason + "\r\n"
                + "Content-Type: " + type + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Cache-Control: no-cache\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes("ISO-8859-1"));
        out.write(body);
        out.flush();
    }

    // ------------------------------------------------------------------
    // HTML pages
    // ------------------------------------------------------------------

    /** Common head, CSS, title and tab bar shared by every page. */
    private StringBuilder pageStart(String title, boolean appsTab) {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("<!DOCTYPE html><html><head><meta charset='utf-8'>")
          .append("<meta name='viewport' content='width=device-width,initial-scale=1'>")
          .append("<title>WiFi Drop - ").append(escapeHtml(title)).append("</title><style>")
          .append("body{font-family:sans-serif;background:#f2f4f7;color:#222;max-width:760px;margin:0 auto;padding:16px}")
          .append("h1{margin:0 0 12px}")
          .append(".card{background:#fff;border-radius:8px;padding:16px;margin-bottom:16px;box-shadow:0 1px 3px rgba(0,0,0,.15)}")
          .append("h3{margin:0 0 10px}")
          .append("textarea{width:100%;box-sizing:border-box;font-size:14px}")
          .append("button{padding:8px 18px;font-size:14px;margin-top:8px;margin-right:6px;cursor:pointer}")
          .append("progress{width:100%;margin-top:8px}")
          .append("table{width:100%;border-collapse:collapse}")
          .append("td{padding:8px 4px;border-bottom:1px solid #eee;word-break:break-all}")
          .append("td.s{text-align:right;white-space:nowrap;color:#666}")
          .append("a{color:#06c;text-decoration:none}")
          .append(".crumbs{font-size:15px;word-break:break-all}")
          .append(".pkg{color:#777;font-size:12px}")
          .append(".tabs{margin-bottom:12px}")
          .append(".tabs a{display:inline-block;padding:8px 18px;border-radius:6px;background:#dde3ea;margin-right:6px;color:#333}")
          .append(".tabs a.on{background:#06c;color:#fff;font-weight:bold}")
          .append("#us,#ts,#cs{margin-top:6px;color:#06c;font-size:13px}")
          .append("</style></head><body><h1>WiFi Drop</h1>");
        sb.append("<div class='tabs'><a href='/'").append(appsTab ? "" : " class='on'")
          .append(">Files</a><a href='/_apps'").append(appsTab ? " class='on'" : "")
          .append(">Installed Apps</a></div>");
        return sb;
    }

    private String buildPage(File dir) {
        String logical = logicalPath(dir);

        StringBuilder sb = pageStart(logical, false);

        // Breadcrumbs
        sb.append("<div class='card crumbs'><a href='/'>storage</a>");
        String[] parts = logical.split("/");
        String acc = "";
        for (int i = 0; i < parts.length; i++) {
            if (parts[i].length() == 0) {
                continue;
            }
            acc = acc + "/" + parts[i];
            sb.append(" / <a href='").append(encodePath(acc)).append("'>")
              .append(escapeHtml(parts[i])).append("</a>");
        }
        sb.append("<br><small><a href='/Download'>Go to /Download</a></small></div>");

        // Upload
        sb.append("<div class='card'><h3>Send files to this folder</h3>")
          .append("<input type='file' id='f' multiple><br>")
          .append("<button onclick='up()'>Upload here</button>")
          .append("<progress id='p' value='0' max='100'></progress><div id='us'></div></div>");

        // Text -> phone clipboard
        sb.append("<div class='card'><h3>Send text / URL to phone clipboard</h3>")
          .append("<textarea id='t' rows='4'></textarea><br>")
          .append("<button onclick='tx()'>Send to clipboard</button><div id='ts'></div></div>");

        // Phone clipboard -> this device
        sb.append("<div class='card'><h3>Phone clipboard (phone &rarr; this device)</h3>")
          .append("<textarea id='cb' rows='4' readonly placeholder='Press Fetch to read the phone clipboard'></textarea><br>")
          .append("<button onclick='getClip()'>Fetch phone clipboard</button>")
          .append("<button onclick='copyClip()'>Copy</button><div id='cs'></div></div>");

        // Listing
        sb.append("<div class='card'><h3>").append(escapeHtml(logical)).append("</h3>");
        File[] files = dir.listFiles();
        int shown = 0;
        sb.append("<table>");
        if (!logical.equals("/")) {
            int slash = logical.lastIndexOf('/');
            String parent = slash <= 0 ? "/" : logical.substring(0, slash);
            sb.append("<tr><td colspan='2'><a href='").append(encodePath(parent))
              .append("'>&#8593; ..</a></td></tr>");
        }
        if (files != null) {
            Arrays.sort(files, new Comparator<File>() {
                public int compare(File a, File b) {
                    boolean da = a.isDirectory();
                    boolean db = b.isDirectory();
                    if (da != db) {
                        return da ? -1 : 1;
                    }
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            for (int i = 0; i < files.length; i++) {
                File f = files[i];
                String n = f.getName();
                shown++;
                String href = encodePath(childLogical(logical, n));
                if (f.isDirectory()) {
                    sb.append("<tr><td><a href='").append(href).append("'>&#128193; ")
                      .append(escapeHtml(n)).append("/</a></td><td class='s'></td></tr>");
                } else {
                    sb.append("<tr><td><a href='").append(href).append("'>&#128196; ")
                      .append(escapeHtml(n)).append("</a></td><td class='s'>")
                      .append(humanSize(f.length())).append("</td></tr>");
                }
            }
        }
        sb.append("</table>");
        if (shown == 0) {
            sb.append("<i>Empty folder.</i>");
        }
        sb.append("</div>");

        sb.append("<script>")
          .append("function $(i){return document.getElementById(i);}")
          .append("var DIR=decodeURIComponent(location.pathname);")
          // ---- upload (PC -> phone) ----
          .append("function up(){var fs=$('f').files;")
          .append("if(!fs.length){$('us').textContent='Choose a file first';return;}")
          .append("var i=0;function next(){")
          .append("if(i>=fs.length){$('us').textContent='All done';setTimeout(function(){location.reload();},800);return;}")
          .append("var f=fs[i++];var x=new XMLHttpRequest();")
          .append("x.open('POST','/upload?dir='+encodeURIComponent(DIR)+'&name='+encodeURIComponent(f.name));")
          .append("x.upload.onprogress=function(e){if(e.lengthComputable){$('p').value=e.loaded*100/e.total;}")
          .append("$('us').textContent='Uploading '+f.name+' ('+i+'/'+fs.length+')';};")
          .append("x.onload=function(){if(x.status==200){next();}else{$('us').textContent='Error: '+x.responseText;}};")
          .append("x.onerror=function(){$('us').textContent='Connection error';};")
          .append("x.send(f);}next();}")
          // ---- text (PC -> phone clipboard) ----
          .append("function tx(){var v=$('t').value;if(!v){return;}")
          .append("var x=new XMLHttpRequest();x.open('POST','/text');")
          .append("x.setRequestHeader('Content-Type','text/plain;charset=UTF-8');")
          .append("x.onload=function(){if(x.status==200){$('ts').textContent='Sent! Copied to phone clipboard.';$('t').value='';}")
          .append("else{$('ts').textContent='Error: '+x.responseText;}};")
          .append("x.onerror=function(){$('ts').textContent='Connection error';};")
          .append("x.send(v);}")
          // ---- phone clipboard -> this device ----
          .append("function getClip(){var x=new XMLHttpRequest();")
          .append("x.open('GET','/_clipboard?t='+new Date().getTime());")
          .append("x.onload=function(){if(x.status==200){$('cb').value=x.responseText;")
          .append("$('cs').textContent=x.responseText.length?('Fetched '+x.responseText.length+' characters'):'Phone clipboard is empty';}")
          .append("else{$('cs').textContent='Error: '+x.responseText;}};")
          .append("x.onerror=function(){$('cs').textContent='Connection error';};")
          .append("x.send();}")
          .append("function copyClip(){var t=$('cb');")
          .append("if(!t.value){$('cs').textContent='Nothing to copy - press Fetch first';return;}")
          .append("var done=function(){$('cs').textContent='Copied to this device clipboard!';};")
          .append("var fb=function(){t.focus();t.select();")
          .append("try{t.setSelectionRange(0,t.value.length);}catch(e){}")
          .append("try{if(document.execCommand('copy')){done();}")
          .append("else{$('cs').textContent='Copy blocked - press Ctrl+C';}}")
          .append("catch(e){$('cs').textContent='Copy blocked - press Ctrl+C';}};")
          .append("if(navigator.clipboard&&window.isSecureContext){navigator.clipboard.writeText(t.value).then(done,fb);}")
          .append("else{fb();}}")
          .append("</script></body></html>");
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // Utilities
    // ------------------------------------------------------------------

    private static String sanitizeName(String n) {
        if (n == null) {
            n = "";
        }
        int i = Math.max(n.lastIndexOf('/'), n.lastIndexOf('\\'));
        if (i >= 0) {
            n = n.substring(i + 1);
        }
        n = n.replaceAll("[\\x00-\\x1f<>:\"|?*]", "_").trim();
        while (n.startsWith(".")) {
            n = n.substring(1);
        }
        if (n.length() > 200) {
            n = n.substring(n.length() - 200);
        }
        if (n.length() == 0) {
            n = "upload.bin";
        }
        return n;
    }

    private static File uniqueFile(File dir, String name) {
        File f = new File(dir, name);
        if (!f.exists()) {
            return f;
        }
        String base = name;
        String ext = "";
        int dot = name.lastIndexOf('.');
        if (dot > 0) {
            base = name.substring(0, dot);
            ext = name.substring(dot);
        }
        int i = 1;
        while (true) {
            f = new File(dir, base + " (" + i + ")" + ext);
            if (!f.exists()) {
                return f;
            }
            i++;
        }
    }

    private static String urlEncode(String s) {
        try {
            return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
        } catch (Exception e) {
            return s;
        }
    }

    private static String asciiFallback(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c < 32 || c > 126 || c == '"' || c == '\\' || c == '%') {
                sb.append('_');
            } else {
                sb.append(c);
            }
        }
        return sb.toString();
    }

    private static String escapeHtml(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&#39;");
    }

    private static String humanSize(long b) {
        if (b < 1024) {
            return b + " B";
        }
        if (b < 1024L * 1024) {
            return (b / 1024) + " KB";
        }
        if (b < 1024L * 1024 * 1024) {
            return String.format(Locale.US, "%.1f MB", b / 1048576.0);
        }
        return String.format(Locale.US, "%.2f GB", b / 1073741824.0);
    }
}