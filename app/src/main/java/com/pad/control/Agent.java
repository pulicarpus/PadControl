package com.pad.control;

import android.view.MotionEvent;
import android.view.KeyEvent;
import android.view.InputEvent;
import android.view.InputDevice;
import android.os.SystemClock;
import java.lang.reflect.Method;
import java.net.*;
import java.io.*;
import java.util.*;

/**
 * Root agent for the Redmi Note 7. NOT run as a normal app component — it is
 * launched by HostService via:  su -c "CLASSPATH=<apk> app_process / com.pad.control.Agent"
 * so it runs as uid 0. That lets it inject input through InputManager directly,
 * bypassing MIUI's INJECT_EVENTS block (same idea as scrcpy run as root).
 *
 * It is a tiny HTTP server:
 *   GET /           -> web control page (also works from any browser)
 *   GET /cap        -> current screenshot (png)
 *   GET /tap?x&y    -> tap
 *   GET /swipe?...  -> swipe
 *   GET /key?code   -> key event
 */
public class Agent {
    static Object inputManager;
    static Method injectMethod;
    static int W = 1080, H = 2340;

    public static void main(String[] args) throws Exception {
        Class<?> imClass = Class.forName("android.hardware.input.InputManager");
        inputManager = imClass.getMethod("getInstance").invoke(null);
        injectMethod = imClass.getMethod("injectInputEvent", InputEvent.class, int.class);

        readDisplaySize();

        int port = 1717;
        ServerSocket ss = new ServerSocket();
        ss.setReuseAddress(true);
        ss.bind(new InetSocketAddress("0.0.0.0", port));
        System.out.println("listening http://" + firstIp() + ":" + port + "/  (" + W + "x" + H + ")");

        while (true) {
            final Socket s = ss.accept();
            new Thread(new Runnable() {
                public void run() { try { handle(s); } catch (Exception e) {} }
            }).start();
        }
    }

    static String firstIp() {
        try {
            Enumeration<NetworkInterface> ifs = NetworkInterface.getNetworkInterfaces();
            while (ifs.hasMoreElements()) {
                NetworkInterface ni = ifs.nextElement();
                if (ni.isLoopback() || !ni.isUp()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address) return a.getHostAddress();
                }
            }
        } catch (Exception e) {}
        return "0.0.0.0";
    }

    static void readDisplaySize() {
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"wm", "size"});
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.toLowerCase().contains("physical") && line.contains(":")) {
                    String[] wh = line.substring(line.indexOf(":") + 1).trim().split("x");
                    W = Integer.parseInt(wh[0].trim());
                    H = Integer.parseInt(wh[1].trim());
                }
            }
            p.waitFor();
        } catch (Exception e) {}
    }

    static void handle(Socket s) throws Exception {
        BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream()));
        OutputStream out = s.getOutputStream();
        String req = in.readLine();
        if (req == null) { s.close(); return; }
        String l; while ((l = in.readLine()) != null && l.length() > 0) {}

        String path = "/";
        String[] parts = req.split(" ");
        if (parts.length > 1) path = parts[1];
        String query = "";
        int q = path.indexOf('?');
        if (q >= 0) { query = path.substring(q + 1); path = path.substring(0, q); }
        Map<String, String> p = parseQuery(query);

        try {
            if (path.equals("/")) {
                sendText(out, 200, "text/html; charset=utf-8", HTML.replace("__W__", "" + W).replace("__H__", "" + H));
            } else if (path.equals("/cap")) {
                sendBytes(out, 200, "image/jpeg", screencap());
            } else if (path.equals("/tap")) {
                tap(pi(p, "x"), pi(p, "y")); sendText(out, 200, "text/plain", "ok");
            } else if (path.equals("/swipe")) {
                int ms = pi(p, "ms"); if (ms <= 0) ms = 120;
                swipe(pi(p, "x1"), pi(p, "y1"), pi(p, "x2"), pi(p, "y2"), ms);
                sendText(out, 200, "text/plain", "ok");
            } else if (path.equals("/key")) {
                key(pi(p, "code")); sendText(out, 200, "text/plain", "ok");
            } else if (path.equals("/info")) {
                sendText(out, 200, "text/plain", W + "," + H);
            } else {
                sendText(out, 404, "text/plain", "nf");
            }
        } catch (Exception e) {
            sendText(out, 500, "text/plain", "err " + e);
        }
        s.close();
    }

    static int TARGET_W = 540;   // downscale width
    static int JPEG_Q = 50;      // jpeg quality

    static byte[] screencap() throws Exception {
        Process p = Runtime.getRuntime().exec(new String[]{"screencap", "-p"});
        ByteArrayOutputStream bos = new ByteArrayOutputStream(1 << 20);
        InputStream is = p.getInputStream();
        byte[] buf = new byte[65536]; int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        p.waitFor();
        byte[] png = bos.toByteArray();
        try {
            android.graphics.Bitmap bmp = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.length);
            if (bmp == null) return png;
            int tw = TARGET_W;
            int th = (int) ((long) bmp.getHeight() * tw / bmp.getWidth());
            android.graphics.Bitmap scaled = android.graphics.Bitmap.createScaledBitmap(bmp, tw, th, true);
            ByteArrayOutputStream j = new ByteArrayOutputStream();
            scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, JPEG_Q, j);
            bmp.recycle();
            if (scaled != bmp) scaled.recycle();
            return j.toByteArray();
        } catch (Throwable t) {
            return png; // fallback: raw PNG
        }
    }

    static void inject(InputEvent ev) {
        try { injectMethod.invoke(inputManager, ev, 0); } catch (Exception e) {}
    }
    static MotionEvent motion(long down, long when, int action, int x, int y) {
        MotionEvent ev = MotionEvent.obtain(down, when, action, (float) x, (float) y, 1f, 1f, 0, 1f, 1f, 0, 0);
        ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        return ev;
    }
    static void tap(int x, int y) {
        long now = SystemClock.uptimeMillis();
        inject(motion(now, now, MotionEvent.ACTION_DOWN, x, y));
        inject(motion(now, now + 1, MotionEvent.ACTION_UP, x, y));
    }
    static void swipe(int x1, int y1, int x2, int y2, int ms) {
        long start = SystemClock.uptimeMillis();
        inject(motion(start, start, MotionEvent.ACTION_DOWN, x1, y1));
        int steps = Math.max(2, ms / 10);
        for (int i = 1; i <= steps; i++) {
            float t = (float) i / steps;
            int x = (int) (x1 + (x2 - x1) * t), y = (int) (y1 + (y2 - y1) * t);
            long target = start + (long) (ms * t);
            long sleep = target - SystemClock.uptimeMillis();
            if (sleep > 0) { try { Thread.sleep(sleep); } catch (Exception e) {} }
            inject(motion(start, SystemClock.uptimeMillis(), MotionEvent.ACTION_MOVE, x, y));
        }
        inject(motion(start, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x2, y2));
    }
    static void key(int code) {
        long now = SystemClock.uptimeMillis();
        inject(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, code, 0));
        inject(new KeyEvent(now, now, KeyEvent.ACTION_UP, code, 0));
    }

    static Map<String, String> parseQuery(String q) {
        Map<String, String> m = new HashMap<String, String>();
        if (q == null || q.length() == 0) return m;
        for (String kv : q.split("&")) { int e = kv.indexOf('='); if (e >= 0) m.put(kv.substring(0, e), kv.substring(e + 1)); }
        return m;
    }
    static int pi(Map<String, String> m, String k) { try { return Integer.parseInt(m.get(k)); } catch (Exception e) { return 0; } }
    static void sendText(OutputStream out, int code, String type, String body) throws IOException { sendBytes(out, code, type, body.getBytes("UTF-8")); }
    static void sendBytes(OutputStream out, int code, String type, byte[] body) throws IOException {
        String h = "HTTP/1.1 " + code + " OK\r\nContent-Type: " + type + "\r\nContent-Length: " + body.length
                + "\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n";
        out.write(h.getBytes("UTF-8")); out.write(body); out.flush();
    }

    static final String HTML =
        "<!doctype html><html><head><meta charset=utf-8>"
      + "<meta name=viewport content='width=device-width,initial-scale=1,user-scalable=no'>"
      + "<title>PadControl</title><style>"
      + "html,body{margin:0;background:#111;color:#ccc;font-family:sans-serif;overflow:hidden}"
      + "#bar{display:flex;gap:6px;padding:6px;background:#1b1b1b}"
      + "#bar button{flex:1;padding:10px;background:#333;color:#eee;border:0;border-radius:6px;font-size:15px}"
      + "#wrap{display:flex;justify-content:center;align-items:flex-start}"
      + "#scr{touch-action:none;max-width:100vw;max-height:88vh;display:block;background:#000}"
      + "</style></head><body>"
      + "<div id=bar>"
      + "<button onclick=\"k(4)\">Back</button>"
      + "<button onclick=\"k(3)\">Home</button>"
      + "<button onclick=\"k(187)\">Recent</button>"
      + "<button onclick=\"k(26)\">Power</button>"
      + "</div>"
      + "<div id=wrap><img id=scr draggable=false></div>"
      + "<script>"
      + "var W=__W__,H=__H__;var img=document.getElementById('scr');"
      + "function refresh(){var n=new Image();n.onload=function(){img.src=n.src;setTimeout(refresh,60);};"
      + "n.onerror=function(){setTimeout(refresh,400);};n.src='/cap?t='+Date.now();}refresh();"
      + "function dev(e){var r=img.getBoundingClientRect();"
      + "var x=Math.round((e.clientX-r.left)/r.width*W);var y=Math.round((e.clientY-r.top)/r.height*H);return[x,y];}"
      + "function k(c){fetch('/key?code='+c);}var sx,sy,st;"
      + "img.addEventListener('pointerdown',function(e){var d=dev(e);sx=d[0];sy=d[1];st=Date.now();e.preventDefault();});"
      + "img.addEventListener('pointerup',function(e){var d=dev(e);var ex=d[0],ey=d[1];"
      + "var dist=Math.abs(ex-sx)+Math.abs(ey-sy);var dt=Date.now()-st;"
      + "if(dist<15){fetch('/tap?x='+ex+'&y='+ey);}"
      + "else{fetch('/swipe?x1='+sx+'&y1='+sy+'&x2='+ex+'&y2='+ey+'&ms='+Math.max(50,Math.min(dt,600)));}"
      + "e.preventDefault();});"
      + "</script></body></html>";
}
