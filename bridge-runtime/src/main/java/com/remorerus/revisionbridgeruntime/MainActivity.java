package com.remorerus.revisionbridgeruntime;
import android.app.Activity;
import android.content.Intent;
import android.os.Bundle;
import android.provider.Settings;
import android.view.Gravity;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
public final class MainActivity extends Activity {
    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        if (checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION}, 41);
        }
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setPadding(24, 24, 24, 24);
        TextView title = new TextView(this);
        title.setText("RE:Vision Bridge Runtime\n\nНезависимый системный Wi-Fi HUD.\nВключи службу «Bridge Lab — Wi-Fi HUD» в специальных возможностях.");
        title.setTextSize(18);
        root.addView(title);
        Button open = new Button(this);
        open.setText("Открыть специальные возможности");
        open.setOnClickListener(v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        root.addView(open);
        setContentView(root);
    }
}
