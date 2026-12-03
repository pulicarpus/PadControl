package com.pad.control;

import android.graphics.Rect;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.util.Enumeration;

/**
 * PadControl v3 root agent for the Redmi Note 7 (dead screen, rooted, Android 10).
 * Launched as uid 0 via:
 *   su -c "CLASSPATH=<apk> app_process /system/bin com.pad.control.Agent"
 *
 * Video: the same technique scrcpy's server uses for low latency -
 *   - a MediaCodec AVC *encoder* with a Surface input, configured low-latency
 *   - a mirror "virtual display" created via SurfaceControl (hidden API, needs
 *     root) whose content is projected onto the encoder's input Surface
 *   - encoded H.264 (Annex-B) output buffers are pushed straight to the socket
 * This gives ~40-70ms end-to-end instead of the screenrecord binary's buffering.
 * If SurfaceControl setup fails on this ROM, it falls back to the v2 screenrecord
 * path on the same socket.
 *
 * Sockets:
 *   VIDEO_PORT (1717): "VIDEO <vidW> <vidH> <devW> <devH>\n" then raw H.264.
 *   CTRL_PORT  (1718): "tap x y" / "swipe x1 y1 x2 y2 ms" / "key keycode".
 */
public class Agent {
    static Object inputManager;
    static Method injectMethod;

    static int W = 1080, H = 2340;     // real device resolution
    static int VW = 540,  VH = 1170;   // encoded resolution
    static int BITRATE = 4000000;
    static int FPS = 60;
    static int VIDEO_PORT = 1717;
    static int CTRL_PORT  = 1718;

    static Class<?> SC; // android.view.SurfaceControl

    public static void main(String[] args) throws Exception {
        try {
            Class<?> imClass = Class.forName("android.hardware.input.InputManager");
            inputManager = imClass.getMethod("getInstance").invoke(null);
            injectMethod = imClass.getMethod("injectInputEvent", InputEvent.class, int.class);
        } catch (Throwable t) {
            System.out.println("input init fail: " + t);
        }
        try { SC = Class.forName("android.view.SurfaceControl"); } catch (Throwable t) { SC = null; }

        readDisplaySize();
        computeVideoSize();

        // Optional: turn RN7 itself into the hotspot (fixed IP 192.168.43.1 + SIM internet).
        // Triggered only with the "hotspot" arg so normal mirror mode is never affected.
        boolean hotspot = false, usb = false;
        String apSsid = "PadControl", apPass = "padcontrol";
        for (int i = 0; i < args.length; i++) {
            if (args[i].equals("hotspot")) hotspot = true;
            else if (args[i].equals("usb")) usb = true;
            else if (args[i].startsWith("ssid=")) apSsid = args[i].substring(5);
            else if (args[i].startsWith("pass=")) apPass = args[i].substring(5);
        }
        // "usb" wins: start USB tethering and leave Wi-Fi free (so RN7 stays on home Wi-Fi).
        if (usb) {
            System.out.println("starting usb tethering");
            startUsbTethering();
            try { Thread.sleep(1500); } catch (Exception e) {}
        } else if (hotspot) {
            System.out.println("starting hotspot ssid=" + apSsid);
            startHotspot(apSsid, apPass);
            try { Thread.sleep(1500); } catch (Exception e) {}
        }

        Thread ct = new Thread(new Runnable() { public void run() { ctrlServer(); } });
        ct.setDaemon(true);
        ct.start();

        startBroadcaster(); // UDP beacon so the Pad can auto-find RN7 at any IP

        System.out.println("agent v3  dev=" + W + "x" + H + "  video=" + VW + "x" + VH
                + "  ip=" + firstIp() + "  video:" + VIDEO_PORT + " ctrl:" + CTRL_PORT
                + "  surfacecontrol=" + (SC != null));
        videoServer(); // blocks
    }

    static void computeVideoSize() {
        int tw = 540;   // encoder is efficient; keep res modest for smoothness + bandwidth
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

    // Only ONE video stream (one hardware encoder) may be alive at a time.
    // A reconnect storm would otherwise spawn many encoders and exhaust the
    // media server (CodecException -12). A new client closes the previous one
    // and waits for its encoder to be fully released before creating its own.
    static final Object VIDEO_LOCK = new Object();
    static volatile Socket activeVideo;

    static void streamVideo(Socket s) {
        Socket prev = activeVideo;
        activeVideo = s;
        if (prev != null && prev != s) { try { prev.close(); } catch (Exception e) {} }
        synchronized (VIDEO_LOCK) {
            try {
                s.setTcpNoDelay(true);
                OutputStream os = s.getOutputStream();
                os.write(("VIDEO " + VW + " " + VH + " " + W + " " + H + "\n").getBytes("UTF-8"));
                os.flush();
                System.out.println("video client " + s.getInetAddress());
                try {
                    encoderStream(os, s);           // v3 low-latency path
                } catch (SetupFailed sf) {
                    System.out.println("encoder setup failed, fallback screenrecord: " + sf.getCause());
                    screenrecordStream(os, s);      // v2 fallback (same socket, header already sent)
                }
            } catch (Exception e) {
                // client gone / io error
            } finally {
                try { s.close(); } catch (Exception e) {}
                try { Thread.sleep(250); } catch (Exception e) {} // let the media server free the codec
            }
        }
    }

    /** scrcpy-style: encoder input Surface fed by a mirrored virtual display. */
    static void encoderStream(OutputStream os, Socket s) throws Exception {
        MediaCodec codec = null;
        IBinder display = null;
        Surface input = null;
        Throwable last = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                if (SC == null) throw new Exception("no SurfaceControl");
                codec = MediaCodec.createEncoderByType("video/avc");
                MediaFormat f = MediaFormat.createVideoFormat("video/avc", VW, VH);
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT,
                        MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                f.setInteger(MediaFormat.KEY_BIT_RATE, BITRATE);
                f.setInteger(MediaFormat.KEY_FRAME_RATE, FPS);
                f.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10);
                f.setInteger(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100000); // 100ms heartbeat
                try { f.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Throwable t) {}
                try { f.setInteger(MediaFormat.KEY_LATENCY, 1); } catch (Throwable t) {}          // min encode latency (API23)
                try { f.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0); } catch (Throwable t) {}
                try { f.setInteger("max-bframes", 0); } catch (Throwable t) {}                    // vendor alias
                try { f.setInteger(MediaFormat.KEY_OPERATING_RATE, 120); } catch (Throwable t) {}
                try { f.setInteger(MediaFormat.KEY_BITRATE_MODE,
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR); } catch (Throwable t) {}
                if (Build.VERSION.SDK_INT >= 30) {
                    try { f.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Throwable t) {}
                }
                codec.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                input = codec.createInputSurface();

                display = createDisplay("padcontrol", false);
                openTransaction();
                try {
                    setDisplaySurface(display, input);
                    setDisplayProjection(display, 0, new Rect(0, 0, W, H), new Rect(0, 0, VW, VH));
                    setDisplayLayerStack(display, 0); // mirror the default display
                } finally {
                    closeTransaction();
                }
                codec.start();
                last = null;
                break; // setup OK
            } catch (Throwable setup) {
                last = setup;
                safeStop(codec); safeRelease(codec); safeDestroy(display); safeRelease(input);
                codec = null; display = null; input = null;
                try { Thread.sleep(400); } catch (Exception e) {} // let resources free, then retry once
            }
        }
        if (last != null) throw new SetupFailed(last);

        // ---- stream loop: IOException here = client disconnected ----
        try {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (!s.isClosed()) {
                int oi = codec.dequeueOutputBuffer(info, 1000000);
                if (oi >= 0) {
                    if (info.size > 0) {
                        ByteBuffer ob = codec.getOutputBuffer(oi);
                        if (ob != null) {
                            ob.position(info.offset);
                            ob.limit(info.offset + info.size);
                            byte[] data = new byte[info.size];
                            ob.get(data);
                            os.write(data);
                            os.flush();
                        }
                    }
                    codec.releaseOutputBuffer(oi, false);
                }
            }
        } finally {
            safeStop(codec);
            safeRelease(codec);
            safeDestroy(display);
            safeRelease(input);
        }
    }

    /** Fallback: screenrecord binary -> raw H.264 to our stdout pipe. */
    static void screenrecordStream(OutputStream os, Socket s) throws Exception {
        Process p = null;
        try {
            byte[] buf = new byte[65536];
            while (!s.isClosed()) {
                p = Runtime.getRuntime().exec(new String[]{
                        "screenrecord", "--output-format=h264",
                        "--size", VW + "x" + VH,
                        "--bit-rate", String.valueOf(BITRATE),
                        "--time-limit", "180",
                        "/proc/self/fd/1"
                });
                InputStream is = p.getInputStream();
                int n;
                while ((n = is.read(buf)) > 0) { os.write(buf, 0, n); os.flush(); }
                p.waitFor();
            }
        } finally {
            try { if (p != null) p.destroy(); } catch (Exception e) {}
        }
    }

    static class SetupFailed extends Exception {
        SetupFailed(Throwable cause) { super(cause); }
    }

    // --------------------------------------------- SurfaceControl reflection
    static IBinder createDisplay(String name, boolean secure) throws Exception {
        try {
            Method m = SC.getMethod("createDisplay", String.class, boolean.class);
            return (IBinder) m.invoke(null, name, secure);
        } catch (NoSuchMethodException e) {
            Method m = SC.getMethod("createDisplay", String.class, boolean.class, float.class);
            return (IBinder) m.invoke(null, name, secure, 1.0f);
        }
    }
    static void setDisplaySurface(IBinder d, Surface s) throws Exception {
        SC.getMethod("setDisplaySurface", IBinder.class, Surface.class).invoke(null, d, s);
    }
    static void setDisplayProjection(IBinder d, int o, Rect layer, Rect disp) throws Exception {
        SC.getMethod("setDisplayProjection", IBinder.class, int.class, Rect.class, Rect.class)
                .invoke(null, d, o, layer, disp);
    }
    static void setDisplayLayerStack(IBinder d, int stack) throws Exception {
        SC.getMethod("setDisplayLayerStack", IBinder.class, int.class).invoke(null, d, stack);
    }
    static void openTransaction() throws Exception { SC.getMethod("openTransaction").invoke(null); }
    static void closeTransaction() throws Exception { SC.getMethod("closeTransaction").invoke(null); }
    static void destroyDisplay(IBinder d) throws Exception {
        SC.getMethod("destroyDisplay", IBinder.class).invoke(null, d);
    }

    static void safeStop(MediaCodec c) { try { if (c != null) c.stop(); } catch (Throwable t) {} }
    static void safeRelease(MediaCodec c) { try { if (c != null) c.release(); } catch (Throwable t) {} }
    static void safeRelease(Surface s) { try { if (s != null) s.release(); } catch (Throwable t) {} }
    static void safeDestroy(IBinder d) { try { if (d != null) destroyDisplay(d); } catch (Throwable t) {} }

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

    static volatile Socket activeCtrl; // keep only the latest control client (no unbounded threads)

    static void handleCtrl(Socket s) {
        Socket prev = activeCtrl;
        activeCtrl = s;
        if (prev != null && prev != s) { try { prev.close(); } catch (Exception e) {} }
        try {
            s.setTcpNoDelay(true);
            BufferedReader r = new BufferedReader(new InputStreamReader(s.getInputStream()));
            String line;
            while ((line = r.readLine()) != null) {
                if (line.startsWith("text ")) { typeText(line.substring(5)); continue; }
                String[] a = line.trim().split("\\s+");
                if (a.length == 0 || a[0].length() == 0) continue;
                try {
                    if (a[0].equals("tap") && a.length >= 3) {
                        tap(pi(a, 1), pi(a, 2));
                    } else if (a[0].equals("swipe") && a.length >= 5) {
                        swipe(pi(a, 1), pi(a, 2), pi(a, 3), pi(a, 4), a.length >= 6 ? pi(a, 5) : 120);
                    } else if (a[0].equals("key") && a.length >= 2) {
                        key(pi(a, 1));
                    } else if (a[0].equals("mode") && a.length >= 2) {
                        setMode(a[1]);
                    }
                } catch (Throwable t) {}
            }
        } catch (Throwable t) {
        } finally {
            try { s.close(); } catch (Exception e) {}
        }
    }

    static int pi(String[] a, int i) { try { return Integer.parseInt(a[i]); } catch (Exception e) { return 0; } }

    /** Switch boot mode (usb/hotspot) from the Pad: write the flag and reboot. */
    static void setMode(String m) {
        if (!"usb".equals(m) && !"hotspot".equals(m)) return;
        System.out.println("switching mode -> " + m + " (reboot)");
        try {
            java.io.FileWriter fw = new java.io.FileWriter("/data/local/tmp/pcmode");
            fw.write(m);
            fw.close();
        } catch (Throwable t) { System.out.println("write pcmode fail: " + t); }
        try { Thread.sleep(500); } catch (Exception e) {}
        try { Runtime.getRuntime().exec(new String[]{"reboot"}); } catch (Throwable t) {}
    }

    // ------------------------------------------------------------- INJECTION
    static void inject(InputEvent ev) {
        try { injectMethod.invoke(inputManager, ev, 0); } catch (Exception e) {}
        if (ev instanceof MotionEvent) { try { ((MotionEvent) ev).recycle(); } catch (Throwable t) {} }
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
    /** Type a string: map to key events (works as root); fall back to `input text` for unicode. */
    static void typeText(String s) {
        if (s == null || s.length() == 0) return;
        try {
            android.view.KeyCharacterMap kcm =
                    android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD);
            KeyEvent[] evs = kcm.getEvents(s.toCharArray());
            if (evs != null && evs.length > 0) {
                for (KeyEvent e : evs) inject(e);
                return;
            }
        } catch (Throwable t) {}
        try { Runtime.getRuntime().exec(new String[]{"input", "text", s.replace(" ", "%s")}); } catch (Throwable t) {}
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

    /**
     * Turn this device into a Wi-Fi hotspot via internal framework AIDL (root).
     * Android 10 has no `cmd wifi start-softap`, so we talk to IWifiManager /
     * IConnectivityManager directly. Sets a known SSID/password so the Pad can join,
     * then starts Wi-Fi tethering (gateway becomes 192.168.43.1). Fully best-effort;
     * every step logs its own failure and the agent continues regardless.
     */
    static void startHotspot(String ssid, String pass) {
        try { Runtime.getRuntime().exec(new String[]{"svc", "data", "enable"}); } catch (Throwable t) {}

        // 1) set the SoftAP SSID/password so the Pad knows how to connect
        try {
            Object wb = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "wifi");
            Object iwifi = Class.forName("android.net.wifi.IWifiManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, wb);
            android.net.wifi.WifiConfiguration c = new android.net.wifi.WifiConfiguration();
            c.SSID = ssid;
            c.preSharedKey = pass;
            c.allowedKeyManagement.set(android.net.wifi.WifiConfiguration.KeyMgmt.WPA_PSK);
            c.allowedAuthAlgorithms.set(android.net.wifi.WifiConfiguration.AuthAlgorithm.OPEN);
            Class<?> iw = Class.forName("android.net.wifi.IWifiManager");
            try {
                iw.getMethod("setWifiApConfiguration", android.net.wifi.WifiConfiguration.class, String.class)
                        .invoke(iwifi, c, "com.pad.control");
            } catch (NoSuchMethodException e) {
                iw.getMethod("setWifiApConfiguration", android.net.wifi.WifiConfiguration.class)
                        .invoke(iwifi, c);
            }
            System.out.println("AP config set ssid=" + ssid);
        } catch (Throwable t) {
            System.out.println("setWifiApConfiguration fail: " + t);
        }

        // 2) start Wi-Fi tethering (TETHERING_WIFI = 0)
        try {
            Object cb = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "connectivity");
            Object icm = Class.forName("android.net.IConnectivityManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, cb);
            android.os.ResultReceiver rr = new android.os.ResultReceiver(null) {
                protected void onReceiveResult(int code, android.os.Bundle data) {
                    System.out.println("tether result=" + code);
                }
            };
            Class<?> ic = Class.forName("android.net.IConnectivityManager");
            try {
                ic.getMethod("startTethering", int.class, android.os.ResultReceiver.class, boolean.class, String.class)
                        .invoke(icm, 0, rr, false, "com.pad.control");
            } catch (NoSuchMethodException e) {
                ic.getMethod("startTethering", int.class, android.os.ResultReceiver.class, boolean.class, String.class, String.class)
                        .invoke(icm, 0, rr, false, "com.pad.control", null);
            }
            System.out.println("startTethering invoked");
        } catch (Throwable t) {
            System.out.println("startTethering fail: " + t);
        }
    }

    /** Start USB tethering (RN7 = USB device, Pad = OTG host). Gateway becomes
     *  192.168.42.1. Leaves Wi-Fi untouched so RN7 stays a client on home Wi-Fi. */
    static void startUsbTethering() {
        try { Runtime.getRuntime().exec(new String[]{"svc", "data", "enable"}); } catch (Throwable t) {}

        // (a) framework tethering: configures rndis0 with 192.168.42.1 + DHCP server
        try {
            Object cb = Class.forName("android.os.ServiceManager")
                    .getMethod("getService", String.class).invoke(null, "connectivity");
            Object icm = Class.forName("android.net.IConnectivityManager$Stub")
                    .getMethod("asInterface", android.os.IBinder.class).invoke(null, cb);
            android.os.ResultReceiver rr = new android.os.ResultReceiver(null) {
                protected void onReceiveResult(int code, android.os.Bundle data) {
                    System.out.println("usb tether result=" + code);
                }
            };
            Class<?> ic = Class.forName("android.net.IConnectivityManager");
            try {
                ic.getMethod("startTethering", int.class, android.os.ResultReceiver.class, boolean.class, String.class)
                        .invoke(icm, 1, rr, false, "com.pad.control"); // 1 = TETHERING_USB
            } catch (NoSuchMethodException e) {
                ic.getMethod("startTethering", int.class, android.os.ResultReceiver.class, boolean.class, String.class, String.class)
                        .invoke(icm, 1, rr, false, "com.pad.control", null);
            }
            System.out.println("startTethering(USB) invoked");
        } catch (Throwable t) {
            System.out.println("startTethering(USB) fail: " + t);
        }

        // (b) force the USB gadget into RNDIS so the host (Pad) actually sees a
        //     USB-ethernet device. Keep adb so we can still debug over USB.
        runLogged(new String[]{"svc", "usb", "setFunctions", "rndis,adb"}, "setFunctions");

        try { Thread.sleep(2500); } catch (Exception e) {}

        // (c) make sure rndis0 has the gateway IP even if tethering didn't set it
        runLogged(new String[]{"ifconfig", "rndis0", "192.168.42.1", "netmask", "255.255.255.0", "up"}, "ifconfig");
        runLogged(new String[]{"sh", "-c",
                "echo IFACES:; ip -4 addr show rndis0 2>/dev/null; ip -4 addr show usb0 2>/dev/null; getprop sys.usb.state"},
                "usbif");
    }

    static void runLogged(String[] cmd, String tag) {
        try {
            Process p = Runtime.getRuntime().exec(cmd);
            BufferedReader r = new BufferedReader(new InputStreamReader(p.getInputStream()));
            BufferedReader e = new BufferedReader(new InputStreamReader(p.getErrorStream()));
            String l;
            while ((l = r.readLine()) != null) System.out.println(tag + ": " + l);
            while ((l = e.readLine()) != null) System.out.println(tag + "!: " + l);
            p.waitFor();
            System.out.println(tag + " rc=" + p.exitValue());
        } catch (Throwable t) { System.out.println(tag + " fail: " + t); }
    }

    static final int DISCOVERY_PORT = 1719;

    /** Broadcast a small UDP beacon every 2s so the Pad can discover RN7 at any IP. */
    static void startBroadcaster() {
        Thread t = new Thread(new Runnable() { public void run() {
            try {
                java.net.DatagramSocket ds = new java.net.DatagramSocket();
                ds.setBroadcast(true);
                InetAddress bc = InetAddress.getByName("255.255.255.255");
                while (true) {
                    try {
                        byte[] msg = ("SCREENCTRL " + firstIp()).getBytes("UTF-8");
                        ds.send(new java.net.DatagramPacket(msg, msg.length, bc, DISCOVERY_PORT));
                    } catch (Exception e) {}
                    try { Thread.sleep(2000); } catch (Exception e) {}
                }
            } catch (Throwable e) { System.out.println("broadcaster err: " + e); }
        }});
        t.setDaemon(true);
        t.start();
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
