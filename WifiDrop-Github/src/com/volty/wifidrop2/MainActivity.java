package com.volty.wifidrop2;

import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

public class MainActivity extends Activity {

    private final Handler ui = new Handler();

    private TextView tvAddress;
    private TextView tvUptime;
    private TextView tvStatus;
    private TextView tvReceived;
    private Button btnToggle;

    private final Runnable poll = new Runnable() {
        public void run() {
            refresh();
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        tvAddress = (TextView) findViewById(R.id.tvAddress);
        tvUptime = (TextView) findViewById(R.id.tvUptime);
        tvStatus = (TextView) findViewById(R.id.tvStatus);
        tvReceived = (TextView) findViewById(R.id.tvReceived);
        btnToggle = (Button) findViewById(R.id.btnToggle);

        btnToggle.setOnClickListener(new View.OnClickListener() {
            public void onClick(View v) {
                Intent i = new Intent(MainActivity.this, ServerService.class);
                if (ServerService.running) {
                    stopService(i);
                    // Service.onDestroy sets running=false; reflect it right away in the UI
                    ui.postDelayed(new Runnable() {
                        public void run() {
                            refresh();
                        }
                    }, 150);
                } else {
                    startService(i);
                    ui.postDelayed(new Runnable() {
                        public void run() {
                            refresh();
                        }
                    }, 300);
                }
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(poll);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(poll);
        super.onPause();
    }

    // Note: no onDestroy stop. The server keeps running in the background service.

    private void refresh() {
        if (ServerService.running) {
            String ip = ServerService.getLocalIp(this);
            tvAddress.setText(ip == null ? "No Wi-Fi / network found"
                    : "http://" + ip + ":" + ServerService.PORT);
            tvUptime.setText("Uptime: " + ServerService.formatUptime());
            btnToggle.setText("Stop server");
        } else {
            tvAddress.setText("Server is stopped");
            tvUptime.setText("");
            btnToggle.setText("Start server");
        }
        tvStatus.setText(ServerService.status);
        String t = ServerService.lastText;
        if (!t.equals(tvReceived.getText().toString())) {
            tvReceived.setText(t);
        }
    }
}