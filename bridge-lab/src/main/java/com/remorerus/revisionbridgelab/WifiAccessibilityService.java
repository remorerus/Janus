package com.remorerus.revisionbridgelab;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.provider.Settings;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.util.Locale;

/** Optional, user-enabled helper limited to Android Wi-Fi Settings/System UI. */
public final class WifiAccessibilityService extends AccessibilityService {
    private static final String TAG = "RevisionBridgeWifiA11y";
    private static final String PREFS = "revision_bridge_wifi_a11y";
    private static final String KEY_TARGET = "target_ssid";
    private static final String KEY_TOGGLE = "wifi_enabled";
    private static final String KEY_EXPIRES = "expires_at";
    private static final String KEY_SCROLLS = "scroll_steps";
    private static volatile WifiAccessibilityService instance;

    public static boolean isEnabled(Context context) {
        try {
            String enabled = Settings.Secure.getString(context.getContentResolver(),
                    Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
            if (enabled == null) return false;
            String expected = new ComponentName(context, WifiAccessibilityService.class).flattenToString();
            for (String item : enabled.split(":")) {
                if (expected.equalsIgnoreCase(item.trim())) return true;
            }
        } catch (RuntimeException e) {
            Log.w(TAG, "Cannot read Accessibility state", e);
        }
        return false;
    }

    public static boolean isConnected() {
        return instance != null;
    }

    public static void queueNetwork(Context context, String ssid) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_TARGET, ssid)
                .remove(KEY_TOGGLE)
                .putLong(KEY_EXPIRES, System.currentTimeMillis() + 90_000L)
                .putInt(KEY_SCROLLS, 0)
                .apply();
    }

    public static void queueWifiToggle(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .remove(KEY_TARGET)
                .putBoolean(KEY_TOGGLE, enabled)
                .putLong(KEY_EXPIRES, System.currentTimeMillis() + 25_000L)
                .putInt(KEY_SCROLLS, 0)
                .apply();
    }

    private static void clearPending(Context context) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .remove(KEY_TARGET).remove(KEY_TOGGLE).remove(KEY_EXPIRES)
                .remove(KEY_SCROLLS).apply();
    }

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        Log.i(TAG, "Optional Wi-Fi Accessibility helper connected");
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        CharSequence packageName = root.getPackageName();
        String pkg = packageName == null ? "" : packageName.toString();
        if (!"com.android.settings".equals(pkg) && !"com.android.systemui".equals(pkg)) return;

        android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        long expires = prefs.getLong(KEY_EXPIRES, 0L);
        if (expires == 0L) return;
        if (System.currentTimeMillis() > expires) {
            clearPending(this);
            Log.w(TAG, "Pending Wi-Fi UI action expired");
            return;
        }

        if (prefs.contains(KEY_TOGGLE)) {
            boolean desired = prefs.getBoolean(KEY_TOGGLE, false);
            if (setWifiSwitch(root, desired, false)) {
                clearPending(this);
                Log.i(TAG, "Wi-Fi switch action sent; state will be verified by bridge status");
            }
            return;
        }

        String target = prefs.getString(KEY_TARGET, null);
        if (target == null || target.isEmpty()) return;
        if (clickSsid(root, normalize(target))) {
            clearPending(this);
            Log.i(TAG, "Selected matching saved-network row: " + target);
            return;
        }

        int steps = prefs.getInt(KEY_SCROLLS, 0);
        if (steps < 12 && scrollForward(root)) {
            prefs.edit().putInt(KEY_SCROLLS, steps + 1).apply();
        }
    }

    private static String normalize(CharSequence value) {
        return value == null ? "" : value.toString().trim()
                .replace('\u00a0', ' ').toLowerCase(Locale.ROOT);
    }

    private static boolean matchesLabel(CharSequence value, String target) {
        String label = normalize(value);
        if (label.equals(target)) return true;
        if (!label.startsWith(target) || label.length() <= target.length()) return false;
        char next = label.charAt(target.length());
        if (",:([\u2013\u2014\u00b7".indexOf(next) >= 0 || Character.isWhitespace(next)) {
            String suffix = label.substring(target.length()).trim();
            return suffix.isEmpty() || suffix.startsWith("connected")
                    || suffix.startsWith("saved") || suffix.startsWith("secured")
                    || suffix.startsWith("подключено") || suffix.startsWith("сохранено")
                    || suffix.startsWith("защищено");
        }
        return false;
    }

    private static boolean clickSsid(AccessibilityNodeInfo node, String target) {
        if (node == null) return false;
        if (matchesLabel(node.getText(), target) || matchesLabel(node.getContentDescription(), target)) {
            AccessibilityNodeInfo clickable = node;
            int depth = 0;
            while (clickable != null && !clickable.isClickable() && depth++ < 10) {
                clickable = clickable.getParent();
            }
            if (clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (clickSsid(node.getChild(i), target)) return true;
        }
        return false;
    }

    private static boolean isWifiLabel(AccessibilityNodeInfo node) {
        String label = normalize(node.getText()) + " " + normalize(node.getContentDescription());
        return (label.contains("wi-fi") || label.contains("wifi")
                || label.contains("вайфай") || label.contains("вайфи"))
                && !label.contains("hotspot") && !label.contains("tether");
    }

    private static boolean setWifiSwitch(AccessibilityNodeInfo node, boolean desired, boolean inWifiRow) {
        if (node == null) return false;
        boolean wifiRow = inWifiRow || isWifiLabel(node);
        if (wifiRow && node.isCheckable()) {
            if (node.isChecked() == desired) return true;
            if (node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (setWifiSwitch(node.getChild(i), desired, wifiRow)) return true;
        }
        return false;
    }

    private static boolean scrollForward(AccessibilityNodeInfo node) {
        if (node == null) return false;
        if (node.isScrollable() && node.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) return true;
        for (int i = 0; i < node.getChildCount(); i++) {
            if (scrollForward(node.getChild(i))) return true;
        }
        return false;
    }

    @Override public void onInterrupt() {
        Log.w(TAG, "Accessibility event delivery interrupted by Android");
    }

    @Override public boolean onUnbind(android.content.Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }
}