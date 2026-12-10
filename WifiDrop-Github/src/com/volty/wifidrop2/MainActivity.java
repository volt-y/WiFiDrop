package com.volty.wifidrop2;

import android.app.Activity;
import android.media.MediaScannerConnection;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.text.ClipboardManager;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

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
import java.util.Arrays;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;

public class MainActivity extends Activity {

    private static final int PORT = 8080;
    private static final int BUFFER_SIZE = 32 * 1024;          // streaming chunk
    private static final int MAX_TEXT_BYTES = 1024 * 1024;     // 1 MB text limit
    private static final int MAX_HEADER_CHARS = 16 * 1024;
    private static final int SOCKET_TIMEOUT_MS = 30 * 1000;

    private final Handler ui = new Handler();

    private TextView tvAddress;
    private TextView tvStatus;
    private TextView tvReceived;
    private Button btnToggle;

    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;
    private WifiManager.WifiLock wifiLock;

    // ------------------------------------------------------------------
    // Activity lifecycle
    // ------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvAddress = (TextView) findViewById(R.id.tvAddress);
        tvStatus = (TextView) findViewById(R.id.tvStatus);
        tvReceived = (TextView) findViewById(R.id.tvReceived);
        btnToggle = (Button) findViewById(R.id.btnToggle);

        btnToggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                if (running) {
                    stopServer();
                } else {
                    startServer();
                }
            }
        });

        startServer();
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateUi();
    }

    @Override
    protected void onDestroy() {
        stopServer();
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // Server control
    // ------------------------------------------------------------------

    private void startServer() {
        if (running) {
            return;
        }
        final ServerSocket ss;
        try {
            ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(PORT));
        } catch (IOException e) {
            tvStatus.setText("Cannot open port " + PORT + ": " + e.getMessage());
            updateUi();
            return;
        }
        serverSocket = ss;
        running = true;
        acquireWifiLock();

        Thread t = new Thread(new Runnable() {
            public void run() {
                acceptLoop(ss);
            }
        });
        t.start();

        tvStatus.setText("Server running. Waiting for connections...");
        updateUi();
    }

    private void stopServer() {
        running = false;
        ServerSocket ss = serverSocket;
        serverSocket = null;
        if (ss != null) {
            try {
                ss.close();
            } catch (IOException ignored) {
            }
        }
        releaseWifiLock();
        if (tvStatus != null) {
            tvStatus.setText("Server stopped.");
            updateUi();
        }
    }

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

    private void acquireWifiLock() {
        try {
            WifiManager wm = (WifiManager) getSystemService(WIFI_SERVICE);
            if (wm != null) {
                wifiLock = wm.createWifiLock(WifiManager.WIFI_MODE_FULL, "WiFiDrop");
                wifiLock.acquire();
            }
        } catch (Exception ignored) {
        }
    }

    private void releaseWifiLock() {
        try {
            if (wifiLock != null && wifiLock.isHeld()) {
                wifiLock.release();
            }
        } catch (Exception ignored) {
        }
        wifiLock = null;
    }

    // ------------------------------------------------------------------
    // UI helpers (safe to call from any thread unless noted)
    // ------------------------------------------------------------------

    private void updateUi() {
        if (running) {
            String ip = getLocalIp();
            if (ip == null) {
                tvAddress.setText("No Wi-Fi / network found");
            } else {
                tvAddress.setText("http://" + ip + ":" + PORT);
            }
            btnToggle.setText("Stop server");
        } else {
            tvAddress.setText("Server is stopped");
            btnToggle.setText("Start server");
        }
    }

    private void setStatus(final String msg) {
        ui.post(new Runnable() {
            public void run() {
                tvStatus.setText(msg);
            }
        });
    }

    private String getLocalIp() {
        try {
            WifiManager wm = (WifiManager) getSystemService(WIFI_SERVICE);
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
    // HTTP handling
    // ------------------------------------------------------------------

    private void handleClient(Socket s) {
        try {
            s.setSoTimeout(SOCKET_TIMEOUT_MS);
            InputStream in = new BufferedInputStream(s.getInputStream(), 8192);
            OutputStream out = s.getOutputStream();
            try {
                route(in, out);
            } catch (IOException e) {
                setStatus("Error: " + e.getMessage());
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

        if (method.equals("GET") && path.equals("/")) {
            sendBytes(out, 200, "OK", "text/html; charset=utf-8",
                    buildIndexPage().getBytes("UTF-8"));
        } else if (method.equals("GET") && path.equals("/download")) {
            serveFile(out, params.get("name"));
        } else if (method.equals("POST") && path.equals("/upload")) {
            receiveFile(in, out, params.get("name"), contentLength);
        } else if (method.equals("POST") && path.equals("/text")) {
            receiveText(in, out, contentLength);
        } else {
            sendText(out, 404, "Not Found", "Not found");
        }
    }

    /** Reads request line + headers (up to the blank line). Returns null if none. */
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
            return null; // idle pre-connection from the browser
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

    // ------------------------------------------------------------------
    // Upload: PC -> phone (streamed straight to disk, 32 KB at a time)
    // ------------------------------------------------------------------

    private void receiveFile(InputStream in, OutputStream out, String rawName, long len)
            throws IOException {
        if (len < 0) {
            sendText(out, 411, "Length Required", "Content-Length required");
            return;
        }
        File dir = getDownloadDir();
        if (dir == null) {
            sendText(out, 500, "Internal Server Error", "SD card not available");
            return;
        }
        File f = uniqueFile(dir, sanitizeName(rawName));
        setStatus("Receiving " + f.getName() + " ...");

        byte[] buf = new byte[BUFFER_SIZE];
        long remaining = len;
        long lastUi = 0;
        boolean ok = false;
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
                    setStatus("Receiving " + f.getName() + ": "
                            + (int) ((len - remaining) * 100 / len) + "%");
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
            setStatus("Upload interrupted: " + f.getName());
            sendText(out, 400, "Bad Request", "Upload incomplete");
            return;
        }

        MediaScannerConnection.scanFile(MainActivity.this,
                new String[] { f.getAbsolutePath() }, null, null);
        setStatus("Saved to Download: " + f.getName() + " (" + humanSize(len) + ")");
        sendText(out, 200, "OK", "Saved as " + f.getName());
    }

    // ------------------------------------------------------------------
    // Text/URL: PC -> phone clipboard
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

        // Legacy ClipboardManager must be used from the UI (Looper) thread on old devices.
        ui.post(new Runnable() {
            public void run() {
                try {
                    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
                    cm.setText(text);
                    tvStatus.setText("Text received and copied to clipboard.");
                } catch (Exception e) {
                    tvStatus.setText("Text received (clipboard error: " + e.getMessage() + ")");
                }
                tvReceived.setText(text);
            }
        });
        sendText(out, 200, "OK", "OK");
    }

    // ------------------------------------------------------------------
    // Download: phone -> PC
    // ------------------------------------------------------------------

    private void serveFile(OutputStream out, String name) throws IOException {
        File dir = getDownloadDir();
        if (dir == null || !isSafeName(name)) {
            sendText(out, 404, "Not Found", "Not found");
            return;
        }
        File f = new File(dir, name);
        if (!f.isFile()) {
            sendText(out, 404, "Not Found", "Not found");
            return;
        }
        long len = f.length();
        String encoded = urlEncode(name).replace("+", "%20");
        String header = "HTTP/1.1 200 OK\r\n"
                + "Content-Type: application/octet-stream\r\n"
                + "Content-Length: " + len + "\r\n"
                + "Content-Disposition: attachment; filename=\"" + asciiFallback(name)
                + "\"; filename*=UTF-8''" + encoded + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(header.getBytes("ISO-8859-1"));

        setStatus("Sending " + name + " ...");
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
        setStatus("Sent: " + name);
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
    // HTML page
    // ------------------------------------------------------------------

    private String buildIndexPage() {
        StringBuilder sb = new StringBuilder(4096);
        sb.append("<!DOCTYPE html><html><head><meta charset='utf-8'>")
          .append("<meta name='viewport' content='width=device-width,initial-scale=1'>")
          .append("<title>WiFi Drop</title><style>")
          .append("body{font-family:sans-serif;background:#f2f4f7;color:#222;max-width:720px;margin:0 auto;padding:16px}")
          .append("h1{margin:0 0 12px}")
          .append(".card{background:#fff;border-radius:8px;padding:16px;margin-bottom:16px;box-shadow:0 1px 3px rgba(0,0,0,.15)}")
          .append("h3{margin:0 0 10px}")
          .append("textarea{width:100%;box-sizing:border-box;font-size:14px}")
          .append("button{padding:8px 18px;font-size:14px;margin-top:8px;cursor:pointer}")
          .append("progress{width:100%;margin-top:8px}")
          .append("table{width:100%;border-collapse:collapse}")
          .append("td{padding:6px 4px;border-bottom:1px solid #eee;word-break:break-all}")
          .append("td.s{text-align:right;white-space:nowrap;color:#666}")
          .append("#us,#ts{margin-top:6px;color:#06c;font-size:13px}")
          .append("</style></head><body><h1>WiFi Drop</h1>");

        sb.append("<div class='card'><h3>Send file to phone</h3>")
          .append("<input type='file' id='f' multiple><br>")
          .append("<button onclick='up()'>Upload to /Download</button>")
          .append("<progress id='p' value='0' max='100'></progress><div id='us'></div></div>");

        sb.append("<div class='card'><h3>Send text / URL to phone clipboard</h3>")
          .append("<textarea id='t' rows='4'></textarea><br>")
          .append("<button onclick='tx()'>Send to clipboard</button><div id='ts'></div></div>");

        sb.append("<div class='card'><h3>Files in phone's Download folder</h3>");
        File dir = getDownloadDir();
        File[] files = (dir == null) ? null : dir.listFiles();
        int shown = 0;
        if (files != null) {
            Arrays.sort(files, new Comparator<File>() {
                public int compare(File a, File b) {
                    long x = a.lastModified();
                    long y = b.lastModified();
                    return x < y ? 1 : (x > y ? -1 : 0);
                }
            });
            sb.append("<table>");
            for (int i = 0; i < files.length; i++) {
                File f = files[i];
                String n = f.getName();
                if (!f.isFile() || n.startsWith(".")) {
                    continue;
                }
                shown++;
                sb.append("<tr><td><a href='/download?name=").append(urlEncode(n)).append("'>")
                  .append(escapeHtml(n)).append("</a></td><td class='s'>")
                  .append(humanSize(f.length())).append("</td></tr>");
            }
            sb.append("</table>");
        }
        if (shown == 0) {
            sb.append("<i>No files.</i>");
        }
        sb.append("</div>");

        sb.append("<script>")
          .append("function $(i){return document.getElementById(i);}")
          .append("function up(){var fs=$('f').files;")
          .append("if(!fs.length){$('us').textContent='Choose a file first';return;}")
          .append("var i=0;function next(){")
          .append("if(i>=fs.length){$('us').textContent='All done';setTimeout(function(){location.reload();},800);return;}")
          .append("var f=fs[i++];var x=new XMLHttpRequest();")
          .append("x.open('POST','/upload?name='+encodeURIComponent(f.name));")
          .append("x.upload.onprogress=function(e){if(e.lengthComputable){$('p').value=e.loaded*100/e.total;}")
          .append("$('us').textContent='Uploading '+f.name+' ('+i+'/'+fs.length+')';};")
          .append("x.onload=function(){if(x.status==200){next();}else{$('us').textContent='Error: '+x.responseText;}};")
          .append("x.onerror=function(){$('us').textContent='Connection error';};")
          .append("x.send(f);}next();}")
          .append("function tx(){var v=$('t').value;if(!v){return;}")
          .append("var x=new XMLHttpRequest();x.open('POST','/text');")
          .append("x.setRequestHeader('Content-Type','text/plain;charset=UTF-8');")
          .append("x.onload=function(){if(x.status==200){$('ts').textContent='Sent! Copied to phone clipboard.';$('t').value='';}")
          .append("else{$('ts').textContent='Error: '+x.responseText;}};")
          .append("x.onerror=function(){$('ts').textContent='Connection error';};")
          .append("x.send(v);}")
          .append("</script></body></html>");
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // File / string utilities
    // ------------------------------------------------------------------

    private File getDownloadDir() {
        if (!Environment.MEDIA_MOUNTED.equals(Environment.getExternalStorageState())) {
            return null;
        }
        File d = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS);
        if (!d.exists() && !d.mkdirs()) {
            return null;
        }
        return d;
    }

    /** Strips any path, control/illegal characters and leading dots from an uploaded name. */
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

    /** Validates a name requested for download (no traversal). */
    private static boolean isSafeName(String n) {
        return n != null && n.length() > 0 && !n.equals(".") && !n.equals("..")
                && n.indexOf('/') < 0 && n.indexOf('\\') < 0;
    }

    /** "file.apk" -> "file (1).apk" if "file.apk" already exists, etc. */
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
            return URLEncoder.encode(s, "UTF-8");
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