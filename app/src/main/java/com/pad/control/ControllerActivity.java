package com.pad.control;

import android.app.Activity;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.os.Bundle;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Runs on the Redmi Pad. Connects to the Host (Redmi Note 7) over WiFi,
 * shows its screen (polled screenshots) and forwards touches/keys.
 */
public class ControllerActivity extends Activity {

    private EditText ipField;
    private ImageView screen;
    private volatile String base;        // http://ip:1717
    private volatile boolean streaming = false;
    private Thread frameThread;
    private volatile int devW = 0, devH = 0;   // real device resolution
    private volatile Bitmap lastBmp;           // last frame (scaled)

    // gesture state (in device pixel coords)
    private int downX, downY;
    private long downT;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_controller);

        ipField = findViewById(R.id.ip);
        screen = findViewById(R.id.screen);
        screen.setScaleType(ImageView.ScaleType.FIT_CENTER);

        ((Button) findViewById(R.id.connect)).setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) { connect(ipField.getText().toString().trim()); }
        });

        ((Button) findViewById(R.id.back)).setOnClickListener(keyClick(4));
        ((Button) findViewById(R.id.home)).setOnClickListener(keyClick(3));
        ((Button) findViewById(R.id.recent)).setOnClickListener(keyClick(187));
        ((Button) findViewById(R.id.power)).setOnClickListener(keyClick(26));

        screen.setOnTouchListener(new View.OnTouchListener() {
            public boolean onTouch(View v, MotionEvent e) {
                int[] d = toDevice(e.getX(), e.getY());
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        downX = d[0]; downY = d[1]; downT = System.currentTimeMillis();
                        return true;
                    case MotionEvent.ACTION_UP:
                        int dist = Math.abs(d[0] - downX) + Math.abs(d[1] - downY);
                        long dt = System.currentTimeMillis() - downT;
                        if (dist < 15) send("/tap?x=" + d[0] + "&y=" + d[1]);
                        else send("/swipe?x1=" + downX + "&y1=" + downY + "&x2=" + d[0] + "&y2=" + d[1]
                                + "&ms=" + Math.max(50, Math.min((int) dt, 600)));
                        return true;
                }
                return true;
            }
        });
    }

    private View.OnClickListener keyClick(final int code) {
        return new View.OnClickListener() { public void onClick(View v) { send("/key?code=" + code); } };
    }

    // map a touch on the ImageView back to source-bitmap (= device) pixels
    private int[] toDevice(float vx, float vy) {
        float[] pts = {vx, vy};
        Matrix inv = new Matrix();
        screen.getImageMatrix().invert(inv);
        inv.mapPoints(pts);                 // -> coords in the (scaled) bitmap space
        Bitmap b = lastBmp;
        if (b != null && devW > 0 && b.getWidth() > 0) {
            float sx = (float) devW / b.getWidth();
            float sy = (float) devH / b.getHeight();
            return new int[]{(int) (pts[0] * sx), (int) (pts[1] * sy)};
        }
        return new int[]{(int) pts[0], (int) pts[1]};
    }

    private void connect(String ip) {
        if (ip.isEmpty()) { toast("Isi IP dulu"); return; }
        base = "http://" + ip + ":1717";
        streaming = true;
        // fetch real device resolution for correct touch mapping
        new Thread(new Runnable() { public void run() {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(base + "/info").openConnection();
                c.setConnectTimeout(3000); c.setReadTimeout(3000);
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(c.getInputStream()));
                String line = r.readLine(); r.close(); c.disconnect();
                if (line != null && line.contains(",")) {
                    String[] wh = line.trim().split(",");
                    devW = Integer.parseInt(wh[0].trim());
                    devH = Integer.parseInt(wh[1].trim());
                }
            } catch (Exception e) {}
        }}).start();
        if (frameThread == null) {
            frameThread = new Thread(new Runnable() { public void run() { loop(); } });
            frameThread.start();
        }
        toast("Menyambung ke " + base);
    }

    private void loop() {
        while (streaming) {
            try {
                final Bitmap bmp = fetchBitmap(base + "/cap?t=" + System.currentTimeMillis());
                if (bmp != null) { lastBmp = bmp; runOnUiThread(new Runnable() { public void run() { screen.setImageBitmap(bmp); } }); }
            } catch (Exception e) {
                try { Thread.sleep(400); } catch (Exception ex) {}
            }
        }
    }

    private Bitmap fetchBitmap(String url) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setConnectTimeout(3000); c.setReadTimeout(4000);
        InputStream is = c.getInputStream();
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int n;
        while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
        is.close(); c.disconnect();
        byte[] data = bos.toByteArray();
        return BitmapFactory.decodeByteArray(data, 0, data.length);
    }

    private void send(final String path) {
        if (base == null) return;
        new Thread(new Runnable() { public void run() {
            try {
                HttpURLConnection c = (HttpURLConnection) new URL(base + path).openConnection();
                c.setConnectTimeout(2000); c.setReadTimeout(2000);
                c.getInputStream().close(); c.disconnect();
            } catch (Exception e) {}
        }}).start();
    }

    private void toast(final String s) { runOnUiThread(new Runnable() { public void run() { Toast.makeText(ControllerActivity.this, s, Toast.LENGTH_SHORT).show(); } }); }

    @Override
    protected void onDestroy() { streaming = false; super.onDestroy(); }
}
