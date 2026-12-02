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
 * PadControl v2 root agent for the Redmi Note 7 (dead screen, rooted).
 * Launched as uid 0 via:
 *   su -c "CLASSPATH=<apk> app_process /system/bin com.pad.control.Agent"
 *
 * Unlike v1 (screencap polling -> JPEG over HTTP, slow), v2 streams the screen
 * as hardware-encoded H.264 using the `screenrecord` binary, the same approach
 * scrcpy uses to reach 30-60 fps. Two raw TCP sockets:
 *
 *   VIDEO_PORT (1717): on connect, writes one text line
 *                      "VIDEO <vidW> <vidH> <devW> <devH>\n"
 *                      then a continuous raw H.264 (Annex-B) byte stream.
 *   CTRL_PORT  (1718): newline-delimited text commands injected as root:
 *                      "tap <x> <y>"
 *                      "swipe <x1> <y1> <x2> <y2> <ms>"
 *                      "key <keycode>"
 *
 * Input injection goes through InputManager via reflection as uid 0, bypassing
 * MIUI's INJECT_EVENTS block (coords are in REAL device pixels).
 */
public class Agent {
    static Object inputManager;
    static Method injectMethod;

    static int W = 1080, H = 2340;     // real device resolution
    static int VW = 720,  VH = 1560;   // encoded (downscaled) video resolution
    static int BITRATE = 4000000;      // 4 Mbps - plenty on LAN at 540p, light to encode
    static int VIDEO_PORT = 1717;
    static int CTRL_PORT  = 1718;

    public static void main(String[] args) throws Exception {
        try {
            Class<?> imClass = Class.forName("android.hardware.input.InputManager");
            inputManager = imClass.getMethod("getInstance").invoke(null);
            injectMethod = imClass.getMethod("injectInputEvent", InputEvent.class, int.class);
        } catch (Throwable t) {
            System.out.println("input init fail: " + t);
        }

        readDisplaySize();
        computeVideoSize();

        Thread ct = new Thread(new Runnable() { public void run() { ctrlServer(); } });
        ct.setDaemon(true);
        ct.start();

        System.out.println("agent v2  dev=" + W + "x" + H + "  video=" + VW + "x" + VH
                + "  ip=" + firstIp() + "  video:" + VIDEO_PORT + " ctrl:" + CTRL_PORT);
        videoServer(); // blocks forever
    }

    static void computeVideoSize() {
        int tw = 540;   // lower res = faster encode on weak SoC + far less bandwidth = smoother
        if (W <= tw) { VW = W; VH = H; }
        else { VW = tw; VH = (int) ((long) H * tw / W); }
        VW -= VW % 2;
        VH -= VH % 2;
    }

    // ------------------------------------------------------------------ VIDEO
    static void videoServer() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", VIDEO_PORT));
            while (true) {
                final Socket s = ss.accept();
                new Thread(new Runnable() { public void run() { streamVideo(s); } }).start();
            }
        } catch (Throwable t) {
            System.out.println("video server err: " + t);
        }
    }

    static void streamVideo(Socket s) {
        Process p = null;
        try {
            s.setTcpNoDelay(true);
            OutputStream os = s.getOutputStream();
            os.write(("VIDEO " + VW + " " + VH + " " + W + " " + H + "\n").getBytes("UTF-8"));
            os.flush();
            System.out.println("video client " + s.getInetAddress());

            byte[] buf = new byte[65536];
            // screenrecord has a 180s cap per run; loop it so the stream never ends.
            while (!s.isClosed()) {
                p = Runtime.getRuntime().exec(new String[]{
                        "screenrecord",
                        "--output-format=h264",
                        "--size", VW + "x" + VH,
                        "--bit-rate", String.valueOf(BITRATE),
                        "--time-limit", "180",
                        "/proc/self/fd/1"   // write encoded stream to our stdout pipe
                });
                final Process fp = p;
                Thread err = new Thread(new Runnable() { public void run() {
                    try {
                        BufferedReader er = new BufferedReader(new InputStreamReader(fp.getErrorStream()));
                        String l; while ((l = er.readLine()) != null) System.out.println("srec: " + l);
                    } catch (Exception e) {}
                }});
                err.setDaemon(true);
                err.start();

                InputStream is = p.getInputStream();
                int n;
                while ((n = is.read(buf)) > 0) { os.write(buf, 0, n); os.flush(); }
                p.waitFor();
            }
        } catch (IOException ioe) {
            // client disconnected - normal
        } catch (Throwable t) {
            System.out.println("streamVideo err: " + t);
        } finally {
            try { if (p != null) p.destroy(); } catch (Exception e) {}
            try { s.close(); } catch (Exception e) {}
        }
    }

    // ---------------------------------------------------------------- CONTROL
    static void ctrlServer() {
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress("0.0.0.0", CTRL_PORT));
            while (true) {
                final Socket s = ss.accept();
                new Thread(new Runnable() { public void run() { handleCtrl(s); } }).start();
            }
        } catch (Throwable t) {
            System.out.println("ctrl server err: " + t);
        }
    }

    static void handleCtrl(Socket s) {
        try {
            s.setTcpNoDelay(true);
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) {
                String[] a = line.trim().split("\\s+");
                if (a.length == 0 || a[0].length() == 0) continue;
                try {
                    if (a[0].equals("tap") && a.length >= 3) {
                        tap(pi(a, 1), pi(a, 2));
                    } else if (a[0].equals("swipe") && a.length >= 5) {
                        swipe(pi(a, 1), pi(a, 2), pi(a, 3), pi(a, 4), a.length >= 6 ? pi(a, 5) : 120);
                    } else if (a[0].equals("key") && a.length >= 2) {
                        key(pi(a, 1));
                    }
                } catch (Throwable t) {}
            }
        } catch (Throwable t) {
        } finally {
            try { s.close(); } catch (Exception e) {}
        }
    }

    static int pi(String[] a, int i) { try { return Integer.parseInt(a[i]); } catch (Exception e) { return 0; } }

    // ------------------------------------------------------------- INJECTION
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

    // -------------------------------------------------------------- HELPERS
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
}
