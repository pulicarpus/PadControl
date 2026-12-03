package com.pad.control;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.Toast;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;

/**
 * PadControl v2 client (runs on the Redmi Pad).
 *
 * Video: connects to RN7:1717, reads the "VIDEO w h W H" header, then decodes
 * the raw H.264 stream with MediaCodec straight onto a SurfaceView (hardware
 * decode -> real-time, scrcpy-like smoothness).
 * Control: connects to RN7:1718 and sends "tap/swipe/key" text commands.
 */
public class ControllerActivity extends Activity {

    private EditText ipField;
    private AspectSurfaceView video;
    private FrameLayout container;
    private View topBar, navBar;
    private Button exitFsBtn;
    private boolean fullscreen = false;

    private volatile String host;
    private volatile boolean running = false;
    private volatile int gen = 0;   // supersedes older video loops on reconnect

    private volatile int devW = 1080, devH = 2340, vidW = 720, vidH = 1560;

    private Socket ctrlSock;
    private volatile OutputStream ctrlOut;

    private int downX, downY;
    private long downT;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_controller);

        ipField = findViewById(R.id.ip);
        container = findViewById(R.id.surfaceContainer);

        video = new AspectSurfaceView(this);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT);
        lp.gravity = Gravity.CENTER;
        video.setLayoutParams(lp);
        container.addView(video);

        ((Button) findViewById(R.id.connect)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { host = ipField.getText().toString().trim(); startAll(); }
        });
        ((Button) findViewById(R.id.back)).setOnClickListener(keyClick(4));
        ((Button) findViewById(R.id.home)).setOnClickListener(keyClick(3));
        ((Button) findViewById(R.id.recent)).setOnClickListener(keyClick(187));
        ((Button) findViewById(R.id.power)).setOnClickListener(keyClick(26));

        ((Button) findViewById(R.id.wifi)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { openWifiPanel(); }
        });
        ((Button) findViewById(R.id.full)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleFullscreen(); }
        });
        ((Button) findViewById(R.id.mode)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showModeDialog(); }
        });
        ((Button) findViewById(R.id.find)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { findAndConnect(); }
        });
        ((Button) findViewById(R.id.type)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { showTypeDialog(); }
        });

        topBar = findViewById(R.id.topBar);
        navBar = findViewById(R.id.navBar);

        // small floating button to leave fullscreen (overlaid on the video)
        exitFsBtn = new Button(this);
        exitFsBtn.setText("✕"); // ✕
        exitFsBtn.setAlpha(0.45f);
        exitFsBtn.setVisibility(View.GONE);
        FrameLayout.LayoutParams elp = new FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT);
        elp.gravity = Gravity.TOP | Gravity.END;
        exitFsBtn.setLayoutParams(elp);
        exitFsBtn.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { toggleFullscreen(); }
        });
        container.addView(exitFsBtn);

        video.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) { return onVideoTouch(v, e); }
        });
    }

    private void showTypeDialog() {
        if (ctrlOut == null) { toast("Connect dulu"); return; }
        final EditText et = new EditText(this);
        et.setHint("Ketik teks untuk RN7...");
        et.setSingleLine(true);
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
                .setTitle("Ketik ke RN7")
                .setView(et)
                .setPositiveButton("Kirim", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String s = et.getText().toString().replace("\n", " ");
                        if (s.length() > 0) sendCtrlLines("text " + s);
                    }
                })
                .setNeutralButton("Kirim+Enter", new android.content.DialogInterface.OnClickListener() {
                    public void onClick(android.content.DialogInterface d, int w) {
                        String s = et.getText().toString().replace("\n", " ");
                        if (s.length() > 0) sendCtrlLines("text " + s, "key 66");
                        else sendCtrlLines("key 66");
                    }
                })
                .setNegativeButton("Batal", null)
                .create();
        // auto-show the soft keyboard
        if (dlg.getWindow() != null) {
            dlg.getWindow().setSoftInputMode(
                    android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE);
        }
        dlg.show();
    }

    private void findAndConnect() {
        toast("Mencari RN7 di jaringan...");
        new Thread(new Runnable() { public void run() {
            java.net.DatagramSocket ds = null;
            try {
                ds = new java.net.DatagramSocket(1719);
                ds.setSoTimeout(6000);
                byte[] buf = new byte[128];
                java.net.DatagramPacket p = new java.net.DatagramPacket(buf, buf.length);
                ds.receive(p);
                String payload = new String(p.getData(), 0, p.getLength(), "UTF-8");
                if (payload.startsWith("SCREENCTRL")) {
                    final String ip = p.getAddress().getHostAddress();
                    runOnUiThread(new Runnable() { public void run() {
                        ipField.setText(ip);
                        host = ip;
                        toast("RN7 ketemu: " + ip);
                        startAll();
                    }});
                } else {
                    toast("Sinyal tidak dikenali");
                }
            } catch (Exception e) {
                toast("RN7 tidak ditemukan (pastikan 1 jaringan)");
            } finally {
                if (ds != null) try { ds.close(); } catch (Exception e) {}
            }
        }}).start();
    }

    private void showModeDialog() {
        if (ctrlOut == null) { toast("Connect dulu sebelum ganti mode"); return; }
        new android.app.AlertDialog.Builder(this)
                .setTitle("Ganti mode RN7 (RN7 akan reboot ~1 menit)")
                .setItems(new CharSequence[]{
                        "WiFi Hotspot  →  192.168.43.1",
                        "USB / OTG  →  192.168.42.1" },
                        new android.content.DialogInterface.OnClickListener() {
                            public void onClick(android.content.DialogInterface d, int which) {
                                final boolean toUsb = (which == 1);
                                sendCtrl("mode " + (toUsb ? "usb" : "hotspot"));
                                ipField.setText(toUsb ? "192.168.42.1" : "192.168.43.1");
                                toast(toUsb
                                        ? "Ke mode USB. Tunggu reboot, colok OTG, lalu CONNECT 192.168.42.1"
                                        : "Ke mode Hotspot. Tunggu reboot, sambung WiFi 'Redmi Note 7', lalu CONNECT 192.168.43.1");
                            }
                        })
                .show();
    }

    private void openWifiPanel() {
        // open the system Wi-Fi picker overlay so the user can scan & join "Redmi Note 7"
        try {
            Intent i = (Build.VERSION.SDK_INT >= 29)
                    ? new Intent(Settings.Panel.ACTION_WIFI)
                    : new Intent(Settings.ACTION_WIFI_SETTINGS);
            startActivity(i);
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_WIFI_SETTINGS)); } catch (Exception e2) {}
        }
    }

    private void toggleFullscreen() {
        fullscreen = !fullscreen;
        topBar.setVisibility(fullscreen ? View.GONE : View.VISIBLE);
        navBar.setVisibility(fullscreen ? View.GONE : View.VISIBLE);
        exitFsBtn.setVisibility(fullscreen ? View.VISIBLE : View.GONE);
        applyFullscreen(fullscreen);
        applyVideoRatio();   // fullscreen => stretch to fill (no black bars); else keep aspect
    }

    private void applyVideoRatio() {
        runOnUiThread(new Runnable() { public void run() {
            video.setRatio(fullscreen ? 0f : (vidH > 0 ? (float) vidW / vidH : 0f));
        }});
    }

    private void applyFullscreen(boolean on) {
        android.view.Window w = getWindow();
        try {
            if (on) {
                if (getActionBar() != null) getActionBar().hide();
            } else {
                if (getActionBar() != null) getActionBar().show();
            }
        } catch (Throwable t) {}

        if (Build.VERSION.SDK_INT >= 30) {
            w.setDecorFitsSystemWindows(!on);
            android.view.WindowInsetsController c = w.getInsetsController();
            if (c != null) {
                if (on) {
                    c.hide(android.view.WindowInsets.Type.systemBars());
                    c.setSystemBarsBehavior(
                            android.view.WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
                } else {
                    c.show(android.view.WindowInsets.Type.systemBars());
                }
            }
        } else {
            View d = w.getDecorView();
            d.setSystemUiVisibility(on
                    ? (View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                     | View.SYSTEM_UI_FLAG_FULLSCREEN
                     | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                     | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                     | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                     | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION)
                    : View.SYSTEM_UI_FLAG_VISIBLE);
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && fullscreen) applyFullscreen(true); // keep bars hidden after focus returns
    }

    private View.OnClickListener keyClick(final int code) {
        return new View.OnClickListener() { public void onClick(View v) { sendCtrl("key " + code); } };
    }

    private void startAll() {
        if (host == null || host.isEmpty()) { toast("Isi IP dulu"); return; }
        running = false;
        final int myGen = ++gen;      // any older videoLoop will see gen change and stop
        try { Thread.sleep(150); } catch (Exception e) {}
        running = true;
        new Thread(new Runnable() { public void run() { ctrlConnect(); } }).start();
        new Thread(new Runnable() { public void run() { videoLoop(myGen); } }).start();
        toast("Menyambung ke " + host);
    }

    // ------------------------------------------------------------- CONTROL
    private void ctrlConnect() {
        try {
            if (ctrlSock != null) try { ctrlSock.close(); } catch (Exception e) {}
            Socket s = new Socket();
            s.connect(new InetSocketAddress(host, 1718), 4000);
            s.setTcpNoDelay(true);
            ctrlSock = s;
            ctrlOut = s.getOutputStream();
            toast("Kontrol tersambung");
        } catch (Exception e) {
            toast("Kontrol gagal: " + e.getMessage());
        }
    }

    private void sendCtrl(final String line) {
        sendCtrlLines(line);
    }

    // send one or more commands in order on a single connection (keeps ordering)
    private void sendCtrlLines(final String... lines) {
        new Thread(new Runnable() { public void run() {
            OutputStream o = ctrlOut;
            if (o == null) return;
            try {
                synchronized (o) {
                    for (String l : lines) o.write((l + "\n").getBytes());
                    o.flush();
                }
            } catch (Exception e) {}
        }}).start();
    }

    // --------------------------------------------------------------- VIDEO
    private void videoLoop(int myGen) {
        int fails = 0;
        while (running && myGen == gen) {
            Socket s = null;
            long t0 = System.currentTimeMillis();
            boolean started = false;
            try {
                s = new Socket();
                s.connect(new InetSocketAddress(host, 1717), 4000);
                s.setTcpNoDelay(true);
                InputStream in = new BufferedInputStream(s.getInputStream(), 1 << 16);
                parseHeader(readLine(in));
                applyVideoRatio();   // respects current fit/fill (fullscreen) choice
                Surface surf = awaitSurface();
                if (surf != null) { started = true; t0 = System.currentTimeMillis(); decode(in, surf); }
            } catch (Exception e) {
                // drop and retry with backoff
            } finally {
                closeQuiet(s);
            }
            // a real session (>3s) resets backoff; fast failures grow it (cap ~3s)
            if (started && System.currentTimeMillis() - t0 > 3000) fails = 0;
            else if (fails < 20) fails++;
            if (running && myGen == gen) {
                try { Thread.sleep(Math.min(3000L, 400L + fails * 400L)); } catch (Exception e) {}
            }
        }
    }

    private Surface awaitSurface() {
        for (int i = 0; i < 120 && running; i++) {
            Surface s = video.getHolder().getSurface();
            if (s != null && s.isValid()) return s;
            try { Thread.sleep(50); } catch (Exception e) {}
        }
        return null;
    }

    private void decode(InputStream in, Surface surf) throws Exception {
        final MediaCodec codec = MediaCodec.createDecoderByType("video/avc");
        MediaFormat fmt = MediaFormat.createVideoFormat("video/avc", vidW, vidH);
        // 1 MB input buffers so a large I-frame never overflows (was causing drop+reconnect)
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 1 << 20);
        // low-latency decode: don't buffer/reorder frames, run at realtime priority
        try { fmt.setInteger(MediaFormat.KEY_PRIORITY, 0); } catch (Throwable t) {}
        try { fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, 240); } catch (Throwable t) {}
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            try { fmt.setInteger(MediaFormat.KEY_LOW_LATENCY, 1); } catch (Throwable t) {}
        }
        codec.configure(fmt, surf, null, 0);
        codec.start();

        // Dedicated render thread: present each frame the instant it's decoded,
        // instead of waiting for the next NAL to arrive (removes ~1 frame of lag).
        final boolean[] alive = { true };
        Thread drainer = new Thread(new Runnable() { public void run() {
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (alive[0] && running) {
                try {
                    int oi = codec.dequeueOutputBuffer(info, 15000);
                    if (oi >= 0) codec.releaseOutputBuffer(oi, true);
                } catch (Throwable t) { break; }
            }
        }});
        drainer.start();

        NalReader nr = new NalReader(in);
        long pts = 0;
        byte[] nal;
        try {
            while (running && (nal = nr.next()) != null) {
                int ii = -1;
                while (running && (ii = codec.dequeueInputBuffer(15000)) < 0) { /* drainer frees buffers */ }
                if (!running || ii < 0) break;
                ByteBuffer ib = codec.getInputBuffer(ii);
                if (ib == null || nal.length > ib.capacity()) {
                    codec.queueInputBuffer(ii, 0, 0, pts, 0); // return the buffer, skip this NAL
                    continue;
                }
                ib.clear();
                ib.put(nal);
                codec.queueInputBuffer(ii, 0, nal.length, pts, 0);
                pts += 16666;
            }
        } finally {
            alive[0] = false;
            try { drainer.join(300); } catch (Exception e) {}
            try { codec.stop(); } catch (Exception e) {}
            try { codec.release(); } catch (Exception e) {}
        }
    }

    // --------------------------------------------------------- TOUCH MAPPING
    private boolean onVideoTouch(View v, MotionEvent e) {
        int vw = v.getWidth(), vh = v.getHeight();
        if (vw <= 0 || vh <= 0) return true;
        int x = (int) (e.getX() / vw * devW);
        int y = (int) (e.getY() / vh * devH);
        x = Math.max(0, Math.min(devW - 1, x));
        y = Math.max(0, Math.min(devH - 1, y));
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                downX = x; downY = y; downT = System.currentTimeMillis();
                break;
            case MotionEvent.ACTION_UP:
                int dist = Math.abs(x - downX) + Math.abs(y - downY);
                long dt = System.currentTimeMillis() - downT;
                if (dist < 15) sendCtrl("tap " + x + " " + y);
                else sendCtrl("swipe " + downX + " " + downY + " " + x + " " + y
                        + " " + Math.max(50, Math.min((int) dt, 800)));
                break;
        }
        return true;
    }

    // ------------------------------------------------------------- HELPERS
    private void parseHeader(String hdr) {
        try {
            String[] a = hdr.trim().split("\\s+");
            if (a.length >= 5 && a[0].equals("VIDEO")) {
                vidW = Integer.parseInt(a[1]); vidH = Integer.parseInt(a[2]);
                devW = Integer.parseInt(a[3]); devH = Integer.parseInt(a[4]);
            }
        } catch (Exception e) {}
    }

    private String readLine(InputStream in) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        int c;
        while ((c = in.read()) >= 0) { if (c == '\n') break; bos.write(c); }
        return bos.toString("UTF-8");
    }

    private void closeQuiet(Socket s) { if (s != null) try { s.close(); } catch (Exception e) {} }

    private void toast(final String s) {
        runOnUiThread(new Runnable() { public void run() {
            Toast.makeText(ControllerActivity.this, s, Toast.LENGTH_SHORT).show();
        }});
    }

    @Override
    protected void onDestroy() {
        running = false;
        closeQuiet(ctrlSock);
        super.onDestroy();
    }

    // ------------------------------------------------- aspect-correct surface
    static class AspectSurfaceView extends SurfaceView {
        private float ratio = 0f; // width / height
        AspectSurfaceView(Context c) { super(c); }
        void setRatio(float r) { ratio = r; requestLayout(); }
        @Override protected void onMeasure(int wSpec, int hSpec) {
            int w = MeasureSpec.getSize(wSpec), h = MeasureSpec.getSize(hSpec);
            if (ratio > 0 && w > 0 && h > 0) {
                if ((float) w / h > ratio) w = (int) (h * ratio);
                else h = (int) (w / ratio);
            }
            setMeasuredDimension(w, h);
        }
    }

    // ----------------------------------------------- Annex-B H.264 NAL reader
    static class NalReader {
        private final InputStream in;
        private byte[] buf = new byte[1 << 16];
        private int size = 0;
        private boolean eof = false;

        NalReader(InputStream in) { this.in = in; }

        /** Returns the next NAL unit (including its start code), or null at EOF. */
        byte[] next() throws Exception {
            int start = findStart(0);
            while (start < 0 && !eof) { fill(); start = findStart(0); }
            if (start < 0) return null;
            int next = findStart(start + 3);
            while (next < 0 && !eof) { fill(); next = findStart(start + 3); }
            int end = (next < 0) ? size : next;
            byte[] out = new byte[end - start];
            System.arraycopy(buf, start, out, 0, end - start);
            System.arraycopy(buf, end, buf, 0, size - end);
            size -= end;
            return out;
        }

        private int findStart(int from) {
            for (int j = Math.max(0, from); j + 2 < size; j++) {
                if (buf[j] == 0 && buf[j + 1] == 0 && buf[j + 2] == 1) return j;
            }
            return -1;
        }

        private static final int MAX_BUF = 4 << 20; // 4 MB cap

        private void fill() throws Exception {
            if (eof) return;
            if (size == buf.length) {
                if (buf.length >= MAX_BUF) {
                    // 4 MB with no start code => garbage stream; drop all but a small tail
                    int keep = Math.min(3, size);
                    System.arraycopy(buf, size - keep, buf, 0, keep);
                    size = keep;
                } else {
                    byte[] nb = new byte[buf.length * 2];
                    System.arraycopy(buf, 0, nb, 0, size);
                    buf = nb;
                }
            }
            int n = in.read(buf, size, buf.length - size);
            if (n < 0) { eof = true; return; }
            size += n;
        }
    }
}
