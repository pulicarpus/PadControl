package com.pad.control;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * Mode picker. Install the SAME apk on both devices.
 *  - On the Redmi Note 7 (dead screen, rooted): choose HOST.
 *  - On the Redmi Pad (controller): choose CONTROLLER.
 */
public class MainActivity extends Activity {

    private TextView status;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        setContentView(R.layout.activity_main);
        status = findViewById(R.id.status);

        Button host = findViewById(R.id.btnHost);
        Button controller = findViewById(R.id.btnController);

        host.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Intent i = new Intent(MainActivity.this, HostService.class);
                startForegroundService(i);
                status.setText("HOST mode started.\nThis device is now controllable.\nCheck the notification for its IP, then\nopen CONTROLLER on the Redmi Pad.");
            }
        });

        controller.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                startActivity(new Intent(MainActivity.this, ControllerActivity.class));
            }
        });
    }
}
