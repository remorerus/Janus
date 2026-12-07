import { existsSync, readFileSync, readdirSync } from "node:fs";

const read = (path) => readFileSync(path, "utf8");
const collectSourceFiles = (dir) => readdirSync(dir, { withFileTypes: true }).flatMap((entry) => {
  const path = dir + "/" + entry.name;
  return entry.isDirectory() ? collectSourceFiles(path) : /\.(java|kt|xml)$/.test(entry.name) ? [path] : [];
});
const service = read("app/src/main/java/com/ymid/wakeonlan/voice/VoiceBridgeAccessibilityService.java");
const recovery = read("app/src/main/java/com/ymid/wakeonlan/voice/VoiceBridgeRecoveryService.java");
const agent = read("aiui/revision-voice/pages/device-action/index.ink");
const bridgeSettings = read("aiui/revision-voice/pages/bridge-settings/index.ink");
const agentId = read("aiui/revision-voice/.aix/agent-id").trim();

const failures = [];
const check = (condition, message) => { if (!condition) failures.push(message); };

check(service.includes("private static final int PORT = 38761;"), "Android main Voice Bridge must listen on 38761");
check(agent.includes("const BRIDGE = 'http://127.0.0.1:38761';"), "AIUI voice agent must call 127.0.0.1:38761");
check(agentId === "1ed8094566e1419186ef12da523676ba", "AIUI Agent ID changed; expected the existing 1.9.25 agent");

const routes = [
  ["/health", "health"],
  ["/devices", "device list"],
  ["/status", "device status"],
  ["/command", "wake/shutdown command"],
  ["/app/open", "open companion app"],
  ["/wifi", "open Wi-Fi settings"],
  ["/wifi/toggle", "Wi-Fi on/off"],
  ["/wifi/status", "Wi-Fi status"],
  ["/wifi/networks", "Wi-Fi scan"],
  ["/wifi/trusted", "trusted Wi-Fi list"],
  ["/wifi/connect", "Wi-Fi connect"],
  ["/windows/status", "Windows Agent status"],
  ["/windows/execute", "Windows Agent execution"],
  ["/windows/ssh/execute", "SSH command execution"]
];

for (const [route, label] of routes) {
  check(service.includes('"'+route+'".equals(path)'), "Android bridge route missing: " + route + " (" + label + ")");
  const agentRoute = route === "/status" ? "'/status?deviceId='" : "'" + route + "'";
  check(agent.includes(agentRoute), "AIUI agent route missing: " + route + " (" + label + ")");
}
check(service.includes('path.startsWith("/windows/command/")'), "Android bridge Windows command route missing");
check(agent.includes("'/windows/command/' +"), "AIUI Windows command path builder missing");
check(service.includes('"/accessibility/settings".equals(path)'), "Main bridge recovery settings route missing");
check(recovery.includes('"/accessibility/settings".equals(path)'), "Recovery bridge settings route missing");
check(bridgeSettings.includes("http://127.0.0.1:' + port + path"), "AIUI recovery page must use localhost ports");
check(bridgeSettings.includes("[38761, 38762]"), "AIUI recovery page must prefer 38761 and use 38762 only as fallback");
check(service.includes("getRequestExecutor().execute("), "Main HTTP listener must dispatch requests concurrently");
check(service.includes("new ArrayBlockingQueue<>(16)"), "HTTP request queue must remain bounded");
check(recovery.includes("VoiceBridgeAccessibilityService.ensureServerRunning()"), "Recovery foreground service must supervise the main bridge");
check(agent.includes("return { ssid: 'STUDIO', error: '' };"), "Built-in Studio alias must resolve to the actual SSID STUDIO");
check(agent.includes("ssid.toLowerCase() === candidate.toLowerCase()"), "Studio/STUDIO trusted SSID case resolution is missing");
const appManifest = read("aiui/revision-voice/app.json");
check(!/"widgets"\s*:/.test(appManifest), "AIUI voice project must not register widgets");
check(!agent.includes("show_widget") && !agent.includes("widgets/"), "AIUI voice agent must not contain widget actions or paths");
const androidManifest = read("app/src/main/AndroidManifest.xml");
check(!androidManifest.includes("android.appwidget.action.APPWIDGET_UPDATE"), "Android app must not register home-screen widgets");
check(!androidManifest.includes(".widget.DeviceWidgetProvider"), "Android app must not declare a home-screen widget provider");
check(!androidManifest.includes(".widget.WidgetConfigureActivity"), "Android app must not declare a widget configuration activity");
check(!androidManifest.includes("android.permission.SYSTEM_ALERT_WINDOW"), "RE:Vision must not request permission for system overlay windows");
const androidSource = collectSourceFiles("app/src/main").map(read).join("\n");
check(!/SYSTEM_ALERT_WINDOW|TYPE_APPLICATION_OVERLAY/.test(androidSource), "RE:Vision must not contain system overlay implementation");
check(!/extends\s+(AppWidgetProvider|TileService|ControlsProviderService)/.test(androidSource), "RE:Vision must not contain Android widgets, Quick Settings tiles, or Quick Access providers");

check(androidManifest.includes(".ui.MainActivity"), "Android app must expose the full RE:Vision manual interface");
check(androidManifest.includes(".ui.MainActivityLauncherOff"), "RE:Vision launcher alias must be registered");
check(androidManifest.includes(".ui.SettingsActivity"), "Android app must expose manual settings");
check(androidManifest.includes(".ui.modify.AddDeviceActivity"), "Android app must expose device creation");
check(androidManifest.includes(".ui.modify.EditDeviceActivity"), "Android app must expose device editing");
check(androidManifest.includes(".security.AuthenticatedDeviceActionActivity"), "Manual device actions and editing must remain routed through the existing action handler");
check(!androidManifest.includes(".voice.VoiceOnlyActivity"), "The voice-only setup screen must not replace the full RE:Vision interface");
check(androidManifest.includes(".voice.VoiceBridgeAccessibilityService"), "Android voice AccessibilityService must remain registered");
check(androidManifest.includes(".voice.VoiceBridgeRecoveryService"), "Android voice recovery service must remain registered");
check(androidManifest.includes(".receivers.BootCompletedReceiver"), "Voice recovery must restart after device boot");
check(androidManifest.includes(".receivers.PackageReplacedReceiver"), "Voice recovery must restart after app update");
for (const prohibitedComponent of [
  ".quicksettings.DeviceOneTileService",
  ".quicksettings.DeviceTwoTileService",
  ".quicksettings.DeviceThreeTileService",
  ".quickaccess.QuickAccessProviderService",
  ".widget.DeviceWidgetProvider",
  ".widget.WidgetConfigureActivity",
  ".receivers.WakeDeviceReceiver",
  ".receivers.ShutdownDeviceReceiver",
  "DeepLinkHandlerActivity"
]) {
  check(!androidManifest.includes(prohibitedComponent), "RE:Vision must not register an unnecessary system component: " + prohibitedComponent);
}
check(!androidManifest.includes("android.permission.USE_BIOMETRIC"), "RE:Vision must not request biometric permission for editing or settings");
check(!androidManifest.includes("android.permission.USE_FINGERPRINT"), "RE:Vision must not request fingerprint permission for editing or settings");
const actionHandler = read("app/src/main/java/com/ymid/wakeonlan/security/AuthenticatedDeviceActionActivity.java");
check(actionHandler.includes("private static boolean isAuthRequired(Context context)") && actionHandler.includes("return false;"), "Device editing/actions must not require an additional PIN or biometric prompt");
for (const widgetPath of [
  "app/src/main/java/com/ymid/wakeonlan/widget",
  "app/src/main/java/com/ymid/wakeonlan/quicksettings",
  "app/src/main/java/com/ymid/wakeonlan/quickaccess",
  "app/src/main/res/drawable/widget_background.xml",
  "app/src/main/res/layout/widget_device.xml",
  "app/src/main/res/xml/widget_device_info.xml",
  "aiui/revision-voice/widgets"
]) {
  check(!existsSync(widgetPath), "Widget source/resource must be removed: " + widgetPath);
}


check(read("app/src/main/java/com/ymid/wakeonlan/ui/list/status/pool/StatusTestType.java").includes("LIST") && !/TILE|QUICK_ACCESS/.test(read("app/src/main/java/com/ymid/wakeonlan/ui/list/status/pool/StatusTestType.java")), "Status tester must not retain widget or Quick Access polling modes");
check(existsSync("app/src/main/java/com/ymid/wakeonlan/ui/TrustedWifiDialogFragment.java"), "Normal in-app trusted Wi-Fi settings must remain available");

if (failures.length) {
  console.error("RE:Vision Voice Bridge contract validation failed:");
  for (const failure of failures) console.error(" - " + failure);
  process.exit(1);
}
console.log("RE:Vision clean voice-only contract OK: no widgets, Quick Settings, Quick Access, or system overlays; Wi-Fi voice routes and normal in-app network settings remain available.");
