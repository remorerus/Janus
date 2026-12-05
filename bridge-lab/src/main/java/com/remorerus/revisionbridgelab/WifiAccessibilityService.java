package com.remorerus.revisionbridgelab;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.net.wifi.WifiManager;
import android.os.Handler;
import android.os.Looper;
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
    private static final String KEY_CLICK_SENT = "toggle_click_sent";
    private final Handler handler = new Handler(Looper.getMainLooper());
    private static volatile WifiAccessibilityService instance;
    private static volatile String lastUiDiagnostic = "Accessibility ещё не получила событие системного интерфейса";
    private static volatile String lastLoggedUiDiagnostic = "";
    private static volatile boolean interrupted;
    public static String getLastUiDiagnostic() { return lastUiDiagnostic; }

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

    public static boolean isInterrupted() {
        return interrupted;
    }

    public static void queueNetwork(Context context, String ssid) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .putString(KEY_TARGET, ssid)
                .remove(KEY_TOGGLE)
                .remove(KEY_CLICK_SENT)
                .putLong(KEY_EXPIRES, System.currentTimeMillis() + 90_000L)
                .putInt(KEY_SCROLLS, 0)
                .apply();
    }

    public static void queueWifiToggle(Context context, boolean enabled) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .remove(KEY_TARGET)
                .putBoolean(KEY_TOGGLE, enabled)
                .remove(KEY_CLICK_SENT)
                .putLong(KEY_EXPIRES, System.currentTimeMillis() + 25_000L)
                .putInt(KEY_SCROLLS, 0)
                .apply();
    }

    public static void clearPending(Context context) {
        context.getSharedPreferences(PREFS, MODE_PRIVATE).edit()
                .remove(KEY_TARGET).remove(KEY_TOGGLE).remove(KEY_EXPIRES)
                .remove(KEY_SCROLLS).remove(KEY_CLICK_SENT).apply();
    }

    @Override public void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        interrupted = false;
        lastUiDiagnostic = "Accessibility service connected";
        BridgeDiag.log("A11Y_CONNECTED", "enabled=" + isEnabled(this) + " connected=true");
        Log.i(TAG, "Optional Wi-Fi Accessibility helper connected");
    }

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event == null) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root == null) return;
        CharSequence packageName = root.getPackageName();
        String pkg = packageName == null ? "" : packageName.toString();
        if (!"com.android.settings".equals(pkg) && !"com.android.systemui".equals(pkg)) return;
        if (interrupted) {
            interrupted = false;
            BridgeDiag.log("A11Y_RESUMED", "eventDelivery=true");
        }
        lastUiDiagnostic = "package=" + pkg + ", event=" + event.getEventType();
        if (!lastUiDiagnostic.equals(lastLoggedUiDiagnostic)) {
            lastLoggedUiDiagnostic = lastUiDiagnostic;
            BridgeDiag.log("A11Y_UI_EVENT", lastUiDiagnostic);
        }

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
            if (isWifiState(desired)) {
                clearPending(this);
                Log.i(TAG, "Wi-Fi state verified: enabled=" + desired);
            } else if (prefs.getBoolean(KEY_CLICK_SENT, false)) {
                scheduleToggleVerification(desired, expires);
            } else if (setWifiSwitch(root, desired)) {
                prefs.edit().putBoolean(KEY_CLICK_SENT, true).apply();
                lastUiDiagnostic += ", click=dispatched";
                Log.i(TAG, "Wi-Fi switch click dispatched; waiting for actual state change");
                scheduleToggleVerification(desired, expires);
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
                || label.contains("вайфай") || label.contains("вайфи") || label.contains("wlan"))
                && !label.contains("hotspot") && !label.contains("tether");
    }

    private boolean isWifiState(boolean desired) {
        try {
            WifiManager wifi = (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            return wifi != null && wifi.isWifiEnabled() == desired;
        } catch (SecurityException e) {
            Log.w(TAG, "Cannot verify Wi-Fi state yet", e);
            return false;
        }
    }

    private void scheduleToggleVerification(boolean desired, long expires) {
        handler.postDelayed(() -> {
            android.content.SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
            if (!prefs.contains(KEY_TOGGLE)) return;
            if (isWifiState(desired)) {
                clearPending(this);
                Log.i(TAG, "Wi-Fi state change verified: enabled=" + desired);
            } else if (System.currentTimeMillis() >= expires) {
                clearPending(this);
                lastUiDiagnostic += ", toggleTimeout=true";
                Log.w(TAG, "Wi-Fi toggle timed out; requested state was not reached. " + lastUiDiagnostic);
            } else {
                scheduleToggleVerification(desired, expires);
            }
        }, 500);
    }

    private static boolean setWifiSwitch(AccessibilityNodeInfo root, boolean desired) {
        if (root == null) return false;
        return findWifiLabelAndToggle(root, root, desired);
    }

    /*
     * Android Settings and the Internet quick panel expose the Wi-Fi label and
     * its Switch as siblings in an accessibility row. Search outward from the
     * label to the nearest shared container instead of assuming the label is
     * an ancestor of the Switch (or that both are within only three levels).
     */
    private static boolean findWifiLabelAndToggle(AccessibilityNodeInfo node,
                                                   AccessibilityNodeInfo root,
                                                   boolean desired) {
        if (node == null) return false;
        if (isWifiLabel(node)) {
            // Wi-Fi label and switch are siblings in the same accessibility row.
            // Search the nearest row only; never scan the whole screen for an unrelated toggle.
            AccessibilityNodeInfo row = node.getParent();
            if (row == null) row = node;
            for (int depth = 0; row != null && depth < 3; depth++) {
                AccessibilityNodeInfo toggle = findCheckableDescendant(row);
                if (toggle != null) {
                    lastUiDiagnostic = "Wi-Fi label found; rowDepth=" + depth + ", class=" + toggle.getClassName() + ", checked=" + toggle.isChecked() + ", desired=" + desired;
                    if (toggle.isChecked() == desired) return true;
                    if (toggle.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                }
                if (row != node && row.isClickable()) {
                    lastUiDiagnostic = "Wi-Fi row click; depth=" + depth + ", class=" + row.getClassName();
                    if (row.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return true;
                }
                row = row.getParent();
            }
            lastUiDiagnostic = "Wi-Fi label found but no switch/clickable row in nearest 3 levels";
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            if (findWifiLabelAndToggle(node.getChild(i), root, desired)) return true;
        }
        return false;
    }

    private static AccessibilityNodeInfo findCheckableDescendant(AccessibilityNodeInfo node) {
        if (node == null) return null;
        if (node.isCheckable()) return node;
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo found = findCheckableDescendant(node.getChild(i));
            if (found != null) return found;
        }
        return null;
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
        interrupted = true;
        lastUiDiagnostic = "Accessibility event delivery interrupted by Android";
        BridgeDiag.log("A11Y_INTERRUPTED", "enabled=" + isEnabled(this)
                + " connected=" + (instance != null));
        Log.w(TAG, "Accessibility event delivery interrupted by Android");
    }

    @Override public boolean onUnbind(android.content.Intent intent) {
        boolean wasInstance = instance == this;
        if (wasInstance) instance = null;
        interrupted = false;
        lastUiDiagnostic = "Accessibility service unbound";
        BridgeDiag.log("A11Y_UNBOUND", "wasConnected=" + wasInstance
                + " enabled=" + isEnabled(this));
        return super.onUnbind(intent);
    }

    @Override public void onDestroy() {
        boolean wasInstance = instance == this;
        if (wasInstance) instance = null;
        interrupted = false;
        lastUiDiagnostic = "Accessibility service destroyed";
        BridgeDiag.log("A11Y_DESTROY", "wasConnected=" + wasInstance
                + " enabled=" + isEnabled(this));
        super.onDestroy();
    }
}