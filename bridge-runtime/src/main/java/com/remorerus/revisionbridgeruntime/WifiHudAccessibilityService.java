package com.remorerus.revisionbridgeruntime;

import android.accessibilityservice.AccessibilityService;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.LinearLayout;
import android.widget.TextView;

/** Visual Wi-Fi HUD. Deliberately independent from both Voice Bridge and the Lab scene. */
public final class WifiHudAccessibilityService extends AccessibilityService {
    private static final String TAG = "BridgeRuntimeWifiHUD";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private WindowManager windowManager;
    private View panel;
    private TextView ssidText, statusText;
    private SignalView signalView;
    private LockView lockView;
    private boolean receiverRegistered;
    private String homePackage, lastForegroundPackage;

    private final Runnable refresh = new Runnable() {
        @Override public void run() { updateHud(); handler.postDelayed(this, 30_000L); }
    };
    private final Runnable visibilityRefresh = () -> {
        String foreground = lastForegroundPackage;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null && root.getPackageName() != null) foreground = root.getPackageName().toString();
        updateVisibility(foreground);
    };
    private final BroadcastReceiver wifiReceiver = new BroadcastReceiver() {
        @Override public void onReceive(Context c, Intent i) {
            handler.removeCallbacks(refresh);
            handler.postDelayed(refresh, 350L);
        }
    };

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        resolveHomePackage();
        createHud();
        scheduleVisibility(null);
        handler.removeCallbacks(refresh);
        handler.post(refresh);
        Log.i(TAG, "Independent Wi-Fi HUD connected");
    }
    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        int type = event.getEventType();
        if (type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
                || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED)
            scheduleVisibility(event.getPackageName());
    }
    @Override public void onInterrupt() { Log.w(TAG, "Accessibility events interrupted"); }
    @Override public boolean onUnbind(Intent intent) { stopHud(); return super.onUnbind(intent); }
    @Override public void onDestroy() { stopHud(); super.onDestroy(); }

    private int dp(float value) { return Math.round(value * getResources().getDisplayMetrics().density); }

    private void resolveHomePackage() {
        homePackage = null;
        try {
            Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME);
            android.content.pm.ResolveInfo info = getPackageManager().resolveActivity(
                    home, android.content.pm.PackageManager.MATCH_DEFAULT_ONLY);
            if (info != null && info.activityInfo != null) homePackage = info.activityInfo.packageName;
        } catch (RuntimeException e) { Log.w(TAG, "Could not resolve HOME launcher", e); }
        Log.i(TAG, "HUD HOME package=" + homePackage);
    }

    private void createHud() {
        if (panel != null) return;
        windowManager = (WindowManager) getSystemService(WINDOW_SERVICE);
        if (windowManager == null) return;
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setGravity(Gravity.CENTER_VERTICAL);
        root.setPadding(dp(12), dp(7), dp(12), dp(7));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xD9001905);
        bg.setCornerRadius(dp(12));
        bg.setStroke(dp(2), Color.rgb(0, 255, 48));
        root.setBackground(bg);

        signalView = new SignalView(this);
        root.addView(signalView, new LinearLayout.LayoutParams(dp(36), dp(24)));
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, WindowManager.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(9); lp.rightMargin = dp(7);
        root.addView(labels, lp);

        ssidText = new TextView(this);
        ssidText.setTextColor(Color.rgb(45,255,72));
        ssidText.setTextSize(16);
        ssidText.setTypeface(Typeface.DEFAULT, Typeface.BOLD);
        ssidText.setSingleLine(true);
        ssidText.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(ssidText);

        statusText = new TextView(this);
        statusText.setTextColor(Color.rgb(45,255,72));
        statusText.setTextSize(10);
        statusText.setSingleLine(true);
        statusText.setEllipsize(TextUtils.TruncateAt.END);
        labels.addView(statusText);

        lockView = new LockView(this);
        root.addView(lockView, new LinearLayout.LayoutParams(dp(22), dp(24)));

        int width = Math.round(getResources().getDisplayMetrics().widthPixels * 0.78f);
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                width, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
        params.y = dp(12);
        try {
            windowManager.addView(root, params);
            panel = root;
            panel.setVisibility(View.GONE);
        } catch (RuntimeException e) {
            Log.e(TAG, "Could not attach Wi-Fi HUD", e);
            panel = null; windowManager = null; ssidText = null; statusText = null;
            signalView = null; lockView = null; return;
        }
        IntentFilter filter = new IntentFilter();
        filter.addAction(WifiManager.NETWORK_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.RSSI_CHANGED_ACTION);
        filter.addAction(WifiManager.WIFI_STATE_CHANGED_ACTION);
        filter.addAction(WifiManager.SUPPLICANT_STATE_CHANGED_ACTION);
        try {
            if (Build.VERSION.SDK_INT >= 33) registerReceiver(wifiReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
            else registerReceiver(wifiReceiver, filter);
            receiverRegistered = true;
        } catch (RuntimeException e) { Log.w(TAG, "Could not register Wi-Fi broadcasts", e); }
    }

    private void scheduleVisibility(CharSequence packageName) {
        if (packageName != null && packageName.length() > 0) lastForegroundPackage = packageName.toString();
        handler.removeCallbacks(visibilityRefresh);
        handler.postDelayed(visibilityRefresh, 180L);
    }
    private void updateVisibility(String foreground) {
        if (panel == null) return;
        boolean show = homePackage != null && homePackage.equals(foreground);
        int target = show ? View.VISIBLE : View.GONE;
        if (panel.getVisibility() != target) {
            panel.setVisibility(target);
            Log.i(TAG, "HUD visible=" + show + ", foreground=" + foreground);
        }
    }

    @SuppressWarnings("deprecation")
    private void updateHud() {
        if (Looper.myLooper() != Looper.getMainLooper()) { handler.post(this::updateHud); return; }
        if (panel == null || ssidText == null || statusText == null) return;
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            boolean enabled = wifi != null && wifi.isWifiEnabled();
            WifiInfo info = wifi == null ? null : wifi.getConnectionInfo();
            ConnectivityManager cm = (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            Network active = cm == null ? null : cm.getActiveNetwork();
            NetworkCapabilities caps = cm == null || active == null ? null : cm.getNetworkCapabilities(active);
            boolean connected = enabled && caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI);
            String ssid = info == null ? "" : info.getSSID();
            if (ssid == null || ssid.isEmpty() || "<unknown ssid>".equalsIgnoreCase(ssid)) ssid = "";
            else if (ssid.length() > 1 && ssid.startsWith("\"") && ssid.endsWith("\""))
                ssid = ssid.substring(1, ssid.length()-1);
            ssidText.setText(connected && !ssid.isEmpty() ? ssid : "Wi-Fi");
            statusText.setText(!enabled ? "Wi-Fi выключен"
                    : !connected ? "Включён · нет подключения"
                    : ssid.isEmpty() ? "Подключено · имя сети недоступно" : "Подключено");
            boolean known = connected && info != null && wifi != null;
            int level = known ? WifiManager.calculateSignalLevel(info.getRssi(), 5) : 0;
            signalView.setSignal(connected ? level : 0, known);
            boolean secured = false;
            if (Build.VERSION.SDK_INT >= 31 && info != null) {
                try { secured = info.getCurrentSecurityType() != 0; } catch (RuntimeException ignored) { }
            }
            lockView.setSecured(connected && secured);
        } catch (RuntimeException e) {
            Log.w(TAG, "Wi-Fi status refresh failed", e);
            ssidText.setText("Wi-Fi");
            statusText.setText("Не удалось прочитать состояние сети");
            signalView.setSignal(0, false);
            lockView.setSecured(false);
        }
    }

    private void stopHud() {
        handler.removeCallbacks(refresh);
        handler.removeCallbacks(visibilityRefresh);
        lastForegroundPackage = null;
        if (receiverRegistered) {
            try { unregisterReceiver(wifiReceiver); } catch (RuntimeException ignored) { }
            receiverRegistered = false;
        }
        if (windowManager != null && panel != null) {
            try { windowManager.removeViewImmediate(panel); } catch (RuntimeException e) { Log.w(TAG, "HUD remove failed", e); }
        }
        panel = null; windowManager = null; ssidText = null; statusText = null; signalView = null; lockView = null;
    }

    private final class SignalView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private int level; private boolean known;
        SignalView(Context c) { super(c); }
        void setSignal(int value, boolean isKnown) { level = Math.max(-1, Math.min(4, value)); known = isKnown; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float bar=dp(3), gap=dp(1.5f), bottom=getHeight()-dp(2);
            for (int i=0;i<4;i++) {
                float h=dp(5+i*4), left=dp(1)+i*(bar+gap);
                paint.setColor(known && level>=0 && i<=level ? Color.rgb(45,255,72) : 0x5545FF48);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawRoundRect(left,bottom-h,left+bar,bottom,dp(1),dp(1),paint);
            }
            paint.setColor(Color.rgb(45,255,72)); paint.setTextSize(dp(10));
            paint.setTypeface(Typeface.DEFAULT_BOLD); paint.setStyle(Paint.Style.FILL);
            canvas.drawText(known && level>=0 ? String.valueOf(level+1) : "–",dp(23),dp(15),paint);
        }
    }
    private final class LockView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG); private boolean secured;
        LockView(Context c) { super(c); }
        void setSecured(boolean value) { secured=value; invalidate(); }
        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas); if (!secured) return;
            float cx=getWidth()/2f, top=dp(4), bodyTop=dp(12), bodyBottom=dp(21);
            paint.setColor(Color.rgb(45,255,72)); paint.setStrokeWidth(dp(1.6f));
            paint.setStrokeCap(Paint.Cap.ROUND); paint.setStyle(Paint.Style.STROKE);
            canvas.drawArc(new RectF(cx-dp(5),top,cx+dp(5),bodyTop+dp(2)),180,-180,false,paint);
            paint.setStyle(Paint.Style.FILL);
            canvas.drawRoundRect(new RectF(cx-dp(7),bodyTop,cx+dp(7),bodyBottom),dp(2),dp(2),paint);
            paint.setColor(0xFF003B0A); canvas.drawCircle(cx,bodyTop+dp(4),dp(1.3f),paint);
            canvas.drawRect(cx-dp(0.8f),bodyTop+dp(4),cx+dp(0.8f),bodyBottom-dp(2),paint);
        }
    }
}
