package com.ymid.wakeonlan.voice;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Base64;

import com.google.common.base.Strings;

import androidx.security.crypto.EncryptedSharedPreferences;
import androidx.security.crypto.MasterKey;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import android.net.DhcpInfo;
import android.net.wifi.WifiManager;
import java.security.SecureRandom;
import java.util.Locale;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Client for the paired RE:Vision Windows Agent.
 * Prototype transport is HTTP on a trusted private LAN; do not expose it to public networks.
 */
public final class WindowsAgentClient {
    private static final String PREFS = "revision_windows_agent";
    private static final String KEY_BASE = "base_url";
    private static final String KEY_SECRET = "client_secret";
    private static final String KEY_DEVICE_ID = "device_id";
    private static final int TIMEOUT_MS = 5000;

    private WindowsAgentClient() {}

    private static SharedPreferences prefs(Context context) throws Exception {
        MasterKey masterKey = new MasterKey.Builder(context.getApplicationContext())
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM).build();
        return EncryptedSharedPreferences.create(
                context.getApplicationContext(), PREFS, masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM);
    }

    public static JSONObject pair(Context context, String host, String code) throws Exception {
        String base = normalizeBase(host);
        SharedPreferences existing = prefs(context);
        String existingBase = existing.getString(KEY_BASE, null);
        String existingSecret = existing.getString(KEY_SECRET, null);
        JSONObject targetIdentity = null;
        try { targetIdentity = request(base, "GET", "/v1/discovery", "", null); }
        catch (Exception ignored) { }

        // A multi-device pairing may live only in the SQLCipher registry (not the legacy
        // SharedPreferences slot). Reuse it only after the current PC verifies its HMAC.
        if (targetIdentity != null) {
            String targetId = targetIdentity.optString("deviceId", "").trim();
            if (!targetId.isEmpty()) {
                try {
                    com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity registryPair =
                            new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).get(targetId);
                    JSONObject status = request(base, "GET", "/v1/status", "", null);
                    if (registryPair != null && registryPair.enabled
                            && !Strings.isNullOrEmpty(registryPair.clientSecret)
                            && status.optBoolean("paired", false)
                            && targetId.equals(status.optString("deviceId", ""))
                            && verifyPairingAtBase(base, registryPair.clientSecret, targetId)) {
                        saveVerifiedRoute(context, targetIdentity, base, registryPair.clientSecret);
                        JSONObject alreadyPaired = new JSONObject(targetIdentity.toString());
                        alreadyPaired.put("paired", true);
                        alreadyPaired.put("alreadyPaired", true);
                        alreadyPaired.put("clientAuthenticated", true);
                        return alreadyPaired;
                    }
                } catch (Exception ignored) { }
            }
        }

        // Preserve the current pairing. If the same physical PC received a new IP,
        // its stable discovery ID lets us update only the endpoint without pairing again.
        if (existingBase != null && existingSecret != null) {
            String existingId = existing.getString(KEY_DEVICE_ID, null);
            JSONObject oldIdentity = null;
            try {
                oldIdentity = request(existingBase, "GET", "/v1/discovery", "", null);
                if (existingId == null) existingId = oldIdentity.optString("deviceId", null);
                // Migrate the existing STUDIO pairing into the registry without asking for its code again.
                if (!oldIdentity.optString("deviceId", "").isEmpty()) {
                    com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                            new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
                    if (registry.get(oldIdentity.optString("deviceId")) == null)
                        saveRegistryPair(context, oldIdentity, existingBase, existingSecret);
                }
            } catch (Exception ignored) { }
            String targetId = targetIdentity == null ? null : targetIdentity.optString("deviceId", null);
            boolean sameDevice = existingId != null && !existingId.isEmpty()
                    ? existingId.equals(targetId)
                    : existingBase.equals(base);
            if (sameDevice) {
                boolean currentSecretAccepted = false;
                try {
                    JSONObject status = request(base, "GET", "/v1/status", "", null);
                    if (status.optBoolean("paired", false) && targetId != null && !targetId.isEmpty()) {
                        currentSecretAccepted = verifyPairingAtBase(base, existingSecret, targetId);
                    }
                } catch (Exception ignored) { }
                if (currentSecretAccepted) {
                    saveRegistryPair(context, targetIdentity, base, existingSecret);
                    SharedPreferences.Editor keep = existing.edit().putString(KEY_BASE, base);
                    if (targetId != null && !targetId.isEmpty()) keep.putString(KEY_DEVICE_ID, targetId);
                    if (!keep.commit()) throw new IllegalStateException("Не удалось обновить адрес существующего устройства.");
                    JSONObject alreadyPaired = targetIdentity == null ? new JSONObject() : targetIdentity;
                    alreadyPaired.put("paired", true);
                    alreadyPaired.put("alreadyPaired", true);
                    alreadyPaired.put("clientAuthenticated", true);
                    return alreadyPaired;
                }
                // Do not label a server-side leftover secret as this app's pairing.
                // Existing secrets are preserved; no automatic unpair/reset is attempted.
            } else {
                // Keep the legacy pairing intact; the newly paired PC is stored separately in the registry.
            }
        }

        if (targetIdentity == null || targetIdentity.optString("deviceId", "").trim().isEmpty()) {
            throw new IllegalStateException("Windows Agent не сообщил постоянный ID. Обнови Windows Agent до версии с поддержкой обнаружения устройств.");
        }
        if (code == null || !code.trim().matches("[A-Fa-f0-9]{8}")) {
            throw new IllegalArgumentException("Код сопряжения должен содержать 8 шестнадцатеричных символов.");
        }
        // The Windows Agent is the authority for the pairing secret. It creates the
        // 32-byte key and returns it in PairResponse; never save a locally generated key.
        JSONObject body = new JSONObject();
        body.put("code", code.trim().toUpperCase(Locale.ROOT));
        JSONObject response = request(base, "POST", "/v1/pair", body.toString(), null);
        String secret = response.optString("clientSecret", null);
        if (secret == null || secret.isEmpty()) {
            throw new IllegalStateException("Windows Agent не вернул ключ сопряжения.");
        }
        byte[] secretBytes;
        try {
            secretBytes = Base64.decode(secret, Base64.DEFAULT);
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("Windows Agent вернул некорректный ключ сопряжения.", e);
        }
        if (secretBytes.length != 32) {
            throw new IllegalStateException("Windows Agent вернул ключ неверной длины.");
        }
        saveRegistryPair(context, targetIdentity, base, secret);
        // Keep backward compatibility with the original STUDIO PC profile. Never replace it
        // when pairing an additional computer.
        if (existingBase == null || existingBase.isEmpty()) {
            SharedPreferences.Editor editor = prefs(context).edit();
            editor.putString(KEY_BASE, base);
            editor.putString(KEY_SECRET, secret);
            if (targetIdentity != null) {
                String deviceId = targetIdentity.optString("deviceId", "");
                if (!deviceId.isEmpty()) editor.putString(KEY_DEVICE_ID, deviceId);
            }
            if (!editor.commit()) throw new IllegalStateException("Не удалось сохранить защищённые данные сопряжения.");
        }
        return response;
    }

    /**
     * Finds RE:Vision Windows Agents on the current private LAN. Discovery is
     * unauthenticated and returns only public identity/endpoint metadata; it
     * never reads, changes or replaces an existing pairing secret.
     */
    public static List<JSONObject> discover(Context context) throws Exception {
        Map<String, JSONObject> found = new LinkedHashMap<>();
        List<InetAddress> targets = new ArrayList<>();
        targets.add(InetAddress.getByName("255.255.255.255"));
        try {
            WifiManager wifi = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            DhcpInfo dhcp = wifi == null ? null : wifi.getDhcpInfo();
            if (dhcp != null && dhcp.ipAddress != 0 && dhcp.netmask != 0) {
                int broadcast = (dhcp.ipAddress & dhcp.netmask) | ~dhcp.netmask;
                byte[] address = new byte[] {
                        (byte) (broadcast & 0xff),
                        (byte) ((broadcast >> 8) & 0xff),
                        (byte) ((broadcast >> 16) & 0xff),
                        (byte) ((broadcast >> 24) & 0xff)
                };
                InetAddress subnetBroadcast = InetAddress.getByAddress(address);
                if (!targets.contains(subnetBroadcast)) targets.add(subnetBroadcast);
            }
        } catch (Exception ignored) { }

        byte[] request = "REVISION_DISCOVER_V1".getBytes(StandardCharsets.UTF_8);
        long deadline = System.currentTimeMillis() + 2800L;
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setBroadcast(true);
            socket.setSoTimeout(250);
            for (InetAddress target : targets) {
                DatagramPacket packet = new DatagramPacket(request, request.length, target, 47822);
                socket.send(packet);
            }
            while (System.currentTimeMillis() < deadline) {
                byte[] buffer = new byte[4096];
                DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
                try {
                    socket.receive(packet);
                } catch (SocketTimeoutException timeout) {
                    continue;
                }
                try {
                    String raw = new String(packet.getData(), packet.getOffset(),
                            packet.getLength(), StandardCharsets.UTF_8);
                    JSONObject item = new JSONObject(raw);
                    if (!"revision-discovery-v1".equals(item.optString("protocol"))) continue;
                    String deviceId = item.optString("deviceId", "").trim();
                    String name = item.optString("name", "").trim();
                    int port = item.optInt("port", 47821);
                    if (deviceId.isEmpty() || name.isEmpty() || port < 1 || port > 65535) continue;
                    String address = packet.getAddress().getHostAddress();
                    item.put("address", address);
                    item.put("baseUrl", "http://" + address + ":" + port);
                    found.put(deviceId, item);
                } catch (Exception ignored) { }
            }
        }
        return new ArrayList<>(found.values());
    }


    /**
     * Resolves the already-paired Agent on the Wi-Fi network currently used by
     * the glasses. UDP broadcast is preferred; an HTTP sweep of the active Wi-Fi
     * subnet is the fallback for routers/APs that do not forward limited broadcasts.
     * A candidate is accepted only when its stable deviceId matches the saved pairing.
     */
    private static JSONObject findAgentOnCurrentWifi(Context context, String expectedDeviceId) {
        if (expectedDeviceId == null || expectedDeviceId.trim().isEmpty()) return null;
        // Probe the active Wi-Fi subnet first: on the same LAN this normally
        // finds the Agent immediately and avoids waiting for broadcast timeouts.
        ExecutorService pool = Executors.newFixedThreadPool(32);
        ExecutorCompletionService<JSONObject> completion = new ExecutorCompletionService<>(pool);
        int submitted = 0;
        try {
            WifiManager wifi = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            DhcpInfo dhcp = wifi == null ? null : wifi.getDhcpInfo();
            if (dhcp == null || dhcp.ipAddress == 0 || dhcp.netmask == 0) return null;
            // DhcpInfo stores IPv4 integers in little-endian byte order; convert
            // before doing subnet arithmetic or the scan would walk the wrong octets.
            int local = Integer.reverseBytes(dhcp.ipAddress);
            int mask = Integer.reverseBytes(dhcp.netmask);
            int network = local & mask;
            int broadcast = network | ~mask;
            long hostCount = (long) broadcast - (long) network - 1L;
            if (hostCount < 1 || hostCount > 1024) return null;

            for (int candidate = network + 1; candidate != broadcast; candidate++) {
                if (candidate == local) continue;
                final String host = (candidate & 0xff) + "." + ((candidate >>> 8) & 0xff)
                        + "." + ((candidate >>> 16) & 0xff) + "." + ((candidate >>> 24) & 0xff);
                completion.submit(() -> requestDiscoveryFast(host));
                submitted++;
            }

            long deadline = System.currentTimeMillis() + 4500L;
            for (int i = 0; i < submitted; i++) {
                long remaining = deadline - System.currentTimeMillis();
                if (remaining <= 0) break;
                Future<JSONObject> future = completion.poll(remaining, TimeUnit.MILLISECONDS);
                if (future == null) break;
                try {
                    JSONObject item = future.get();
                    if (item != null && expectedDeviceId.equals(item.optString("deviceId", "")))
                        return item;
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) {
        } finally {
            pool.shutdownNow();
        }

        // Some access points suppress directed subnet traffic but permit UDP broadcast.
        try {
            for (JSONObject item : discover(context)) {
                if (expectedDeviceId.equals(item.optString("deviceId", ""))) return item;
            }
        } catch (Exception ignored) { }
        return null;
    }

    private static JSONObject requestDiscoveryFast(String host) {
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL("http://" + host + ":47821/v1/discovery").openConnection();
            connection.setRequestMethod("GET");
            connection.setConnectTimeout(450);
            connection.setReadTimeout(450);
            connection.setUseCaches(false);
            if (connection.getResponseCode() != HttpURLConnection.HTTP_OK) return null;
            try (InputStream input = connection.getInputStream();
                 ByteArrayOutputStream output = new ByteArrayOutputStream()) {
                byte[] buffer = new byte[1024];
                int count;
                while ((count = input.read(buffer)) != -1 && output.size() < 8192)
                    output.write(buffer, 0, count);
                JSONObject item = new JSONObject(output.toString("UTF-8"));
                if (!"revision-discovery-v1".equals(item.optString("protocol"))) return null;
                item.put("address", host);
                item.put("baseUrl", "http://" + host + ":" + item.optInt("port", 47821));
                return item;
            }
        } catch (Exception ignored) {
            return null;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String currentBaseForLegacyPairing(Context context, SharedPreferences preferences,
            String fallbackBase) {
        try {
            String deviceId = preferences.getString(KEY_DEVICE_ID, null);
            JSONObject current = findAgentOnCurrentWifi(context, deviceId);
            if (current != null) {
                String base = normalizeBase(current.optString("baseUrl", ""));
                if (!base.isEmpty()) {
                    preferences.edit().putString(KEY_BASE, base).commit();
                    return base;
                }
            }
        } catch (Exception ignored) { }
        return fallbackBase;
    }

    public static boolean isConfigured(Context context) {
        try {
            SharedPreferences p = prefs(context);
            return p.getString(KEY_BASE, null) != null && p.getString(KEY_SECRET, null) != null;
        } catch (Exception e) {
            return false;
        }
    }

    /** True when either the multi-device registry or the legacy STUDIO profile has a pairing. */
    public static boolean isAnyConfigured(Context context) {
        try {
            com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
            if (registry.getDefault() != null) return true;
        } catch (Exception ignored) { }
        return isConfigured(context);
    }

    /** Returns the saved STUDIO PC address without exposing the pairing secret. */
    public static String getConfiguredBaseUrl(Context context) {
        try {
            String legacy = prefs(context).getString(KEY_BASE, null);
            if (!Strings.isNullOrEmpty(legacy)) return legacy;
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).getDefault();
            return device == null ? null : device.baseUrl;
        } catch (Exception e) {
            return null;
        }
    }

    public static JSONObject status(Context context) throws Exception {
        String base = prefs(context).getString(KEY_BASE, null);
        if (Strings.isNullOrEmpty(base)) {
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).getDefault();
            base = device == null ? null : device.baseUrl;
        }
        if (Strings.isNullOrEmpty(base))
            throw new IllegalStateException("Windows Agent ещё не сопряжён.");
        return status(context, base);
    }

    public static JSONObject status(Context context, String host) throws Exception {
        String base = normalizeBase(host);
        JSONObject status = request(base, "GET", "/v1/status", "", null);
        String deviceId = status.optString("deviceId", "").trim();
        boolean authenticated = false;
        if (status.optBoolean("paired", false) && !deviceId.isEmpty()) {
            String secret = findLocalPairingSecret(context, deviceId, base);
            if (!Strings.isNullOrEmpty(secret)) {
                try {
                    authenticated = verifyPairingAtBase(base, secret, deviceId);
                    if (authenticated) {
                        JSONObject identity = request(base, "GET", "/v1/discovery", "", null);
                        saveVerifiedRoute(context, identity, base, secret);
                    }
                } catch (Exception ignored) {
                    authenticated = false;
                }
            }
        }
        status.put("clientAuthenticated", authenticated);
        return status;
    }

    /** True when a saved Windows Agent pairing is associated with this device name, alias, or saved endpoint. */
    public static boolean hasPairedDeviceForDevice(Context context,
            com.ymid.wakeonlan.persistence.models.Device target) {
        if (target == null || Strings.isNullOrEmpty(target.name)) return false;
        try {
            String wanted = normalizeDeviceName(target.name);
            java.util.LinkedHashSet<String> targetHosts = new java.util.LinkedHashSet<>();
            String statusHost = endpointHost(target.statusIp);
            String sshHost = endpointHost(target.sshAddress);
            if (!statusHost.isEmpty()) targetHosts.add(statusHost);
            if (!sshHost.isEmpty()) targetHosts.add(sshHost);
            for (String host : com.ymid.wakeonlan.network.DeviceNetworkProfiles.statusAddresses(target)) {
                String value = endpointHost(host);
                if (!value.isEmpty()) targetHosts.add(value);
            }

            int matches = 0;
            for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity item :
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).getAll()) {
                if (item == null || !item.enabled) continue;
                boolean match = wanted.equals(normalizeDeviceName(item.displayName));
                try {
                    org.json.JSONArray aliases = new org.json.JSONArray(
                            item.voiceAliasesJson == null ? "[]" : item.voiceAliasesJson);
                    for (int i = 0; !match && i < aliases.length(); i++) {
                        match = wanted.equals(normalizeDeviceName(aliases.optString(i, "")));
                    }
                } catch (Exception ignored) { }

                if (!match && !targetHosts.isEmpty()) {
                    java.util.LinkedHashSet<String> agentHosts = new java.util.LinkedHashSet<>();
                    String baseHost = endpointHost(item.baseUrl);
                    if (!baseHost.isEmpty()) agentHosts.add(baseHost);
                    try {
                        org.json.JSONArray endpoints = new org.json.JSONArray(
                                item.endpointUrlsJson == null ? "[]" : item.endpointUrlsJson);
                        for (int i = 0; i < endpoints.length(); i++) {
                            String endpoint = endpointHost(endpoints.optString(i, ""));
                            if (!endpoint.isEmpty()) agentHosts.add(endpoint);
                        }
                    } catch (Exception ignored) { }
                    for (String host : targetHosts) {
                        if (agentHosts.contains(host)) { match = true; break; }
                    }
                }
                if (match) matches++;
            }
            return matches == 1;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * Enables/disables this installation's use of an existing pairing.
     * This is deliberately NOT /v1/unpair: the Windows-side pairing and secret remain intact.
     */
    public static String setConnectionEnabledForDevice(Context context,
            com.ymid.wakeonlan.persistence.models.Device target, boolean enabled) throws Exception {
        if (target == null || Strings.isNullOrEmpty(target.name))
            throw new IllegalArgumentException("Не выбрано устройство RE:Vision.");
        com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
        String wanted = normalizeDeviceName(target.name);
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity match = null;
        for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity item : registry.getAll()) {
            if (item != null && wanted.equals(normalizeDeviceName(item.displayName))) {
                if (match != null)
                    throw new IllegalStateException("Найдено несколько сопряжённых Windows Agent с таким именем. Уточни имя компьютера.");
                match = item;
            }
        }
        if (match == null)
            throw new IllegalStateException("Для этого устройства нет сохранённого сопряжения Windows Agent. Сначала выполни первичное сопряжение.");
        match.enabled = enabled;
        registry.update(match);
        if (!enabled)
            return "Windows Agent отключён в RE:Vision. Сопряжение на компьютере и сохранённый ключ не удалены.";
        int result = probeForDevice(context, target, target.statusIp);
        if (result == 1) return "Windows Agent подключён: подпись проверена сохранённым ключом.";
        if (result == 2) return "Компьютер отвечает, но сохранённый ключ RE:Vision отсутствует.";
        if (result == 3) return "Windows Agent отклонил сохранённый ключ. Сопряжение не сброшено.";
        if (result == 0) return "Windows Agent не отвечает по сохранённым адресам. Сопряжение сохранено.";
        return "Windows Agent не связан с этим адресом. Сопряжение сохранено.";
    }

    /**
     * Card status: 1=the current Android installation authenticated with its paired
     * secret; 2=the PC has a pairing but this installation has no matching secret;
     * 3=a local secret exists but the Agent rejected it; 0=offline; -1=unpaired/not
     * associated. Merely receiving GET /v1/status never counts as successful pairing.
     */
    public static int probeForDevice(Context context,
            com.ymid.wakeonlan.persistence.models.Device target, String activeAddress) {
        if (target == null) return -1;
        Context app = context.getApplicationContext();
        java.util.LinkedHashSet<String> bases = new java.util.LinkedHashSet<>();
        addAgentBase(bases, activeAddress);
        // Scan pre-fills statusIp; use that same discovered endpoint for Windows Agent.
        addAgentBase(bases, target.statusIp);
        addAgentBase(bases, target.sshAddress);
        for (String address : com.ymid.wakeonlan.network.DeviceNetworkProfiles.statusAddresses(target))
            addAgentBase(bases, address);

        com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(app);
        java.util.List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> registered =
                registry.getAll();
        String wantedName = normalizeDeviceName(target.name);
        java.util.List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> sameNameAgents =
                new java.util.ArrayList<>();
        for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity item : registered) {
            if (item != null && item.enabled
                    && wantedName.equals(normalizeDeviceName(item.displayName))) sameNameAgents.add(item);
        }
        // Name-based association is safe only when it uniquely identifies one paired PC.
        if (sameNameAgents.size() == 1) {
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity item = sameNameAgents.get(0);
            addAgentBase(bases, item.baseUrl);
            try {
                org.json.JSONArray routes = new org.json.JSONArray(
                        item.endpointUrlsJson == null ? "[]" : item.endpointUrlsJson);
                for (int i = 0; i < routes.length(); i++) addAgentBase(bases, routes.optString(i, ""));
            } catch (Exception ignored) { }
        }
        try {
            SharedPreferences legacy = prefs(app);
            addAgentBase(bases, legacy.getString(KEY_BASE, null));
        } catch (Exception ignored) { }

        boolean statusResponded = false;
        boolean serverPaired = false;
        boolean rejectedSecret = false;
        for (String base : bases) {
            try {
                JSONObject identity = request(base, "GET", "/v1/discovery", "", null);
                if (!"revision-discovery-v1".equals(identity.optString("protocol"))) continue;
                String deviceId = identity.optString("deviceId", "").trim();
                if (deviceId.isEmpty()) continue;
                JSONObject status = request(base, "GET", "/v1/status", "", null);
                if (!deviceId.equals(status.optString("deviceId", ""))) continue;
                statusResponded = true;
                if (!status.optBoolean("paired", false)) continue;
                serverPaired = true;

                String secret = findLocalPairingSecret(app, deviceId, base);
                if (Strings.isNullOrEmpty(secret)) continue;
                try {
                    if (verifyPairingAtBase(base, secret, deviceId)) {
                        saveVerifiedRoute(app, identity, base, secret);
                        return 1;
                    }
                    rejectedSecret = true;
                } catch (Exception error) {
                    // A present key that cannot complete the signed proof is not a verified pairing.
                    rejectedSecret = true;
                }
            } catch (Exception ignored) {
                // Try the remaining known endpoints. No route is trusted without stable-ID validation.
            }
        }

        if (rejectedSecret) return 3;
        if (serverPaired) return 2;
        if (statusResponded) return -1;
        return 0;
    }


    /**
     * Bridge Lab status probe. HMAC credentials are read and used only inside Janus.
     * 1=authenticated, 2=missing local key, 3=key rejected, 4=not paired on PC,
     * 0=unreachable, -1=no enabled pairing.
     */
    public static int probePairedDevice(Context context, String deviceId) {
        if (deviceId == null || deviceId.trim().isEmpty()) return -1;
        try {
            com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity paired =
                    registry.get(deviceId.trim());
            if (paired == null || !paired.enabled) return -1;
            if (Strings.isNullOrEmpty(paired.clientSecret)) return 2;
            java.util.LinkedHashSet<String> routes = new java.util.LinkedHashSet<>();
            addAgentBase(routes, paired.baseUrl);
            try {
                org.json.JSONArray endpoints = new org.json.JSONArray(
                        paired.endpointUrlsJson == null ? "[]" : paired.endpointUrlsJson);
                for (int i = 0; i < endpoints.length(); i++)
                    addAgentBase(routes, endpoints.optString(i, ""));
            } catch (Exception ignored) { }
            boolean statusResponded = false, pairedOnPc = false, rejectedKey = false;
            for (String route : routes) {
                try {
                    JSONObject identity = request(route, "GET", "/v1/discovery", "", null, 900);
                    if (!"revision-discovery-v1".equals(identity.optString("protocol"))) continue;
                    if (!deviceId.trim().equals(identity.optString("deviceId", ""))) continue;
                    JSONObject status = request(route, "GET", "/v1/status", "", null, 900);
                    if (!deviceId.trim().equals(status.optString("deviceId", ""))) continue;
                    statusResponded = true;
                    if (!status.optBoolean("paired", false)) continue;
                    pairedOnPc = true;
                    try {
                        JSONObject verified = authenticatedRequest(route, paired.clientSecret,
                                "/v1/pairing/verify", "", 900);
                        if (verified.optBoolean("authenticated", false)
                                && deviceId.trim().equals(verified.optString("deviceId", ""))) {
                            saveVerifiedRoute(context, identity, route, paired.clientSecret);
                            return 1;
                        }
                        rejectedKey = true;
                    } catch (Exception error) {
                        if (isUnauthorized(error)) rejectedKey = true;
                    }
                } catch (Exception ignored) { }
            }
            if (rejectedKey) return 3;
            if (statusResponded && !pairedOnPc) return 4;
            if (pairedOnPc) return 2;
            return 0;
        } catch (Exception error) { return 0; }
    }

    private static void addAgentBase(java.util.Set<String> bases, String endpoint) {
        if (endpoint == null || endpoint.trim().isEmpty()) return;
        try {
            String value = endpoint.trim();
            if (!value.contains("://")) value = "http://" + value;
            URL url = new URL(value);
            String host = url.getHost();
            if (host.isEmpty()) return;
            int port = url.getPort() > 0 ? url.getPort() : 47821;
            bases.add(normalizeBase("http://" + host + ":" + port));
        } catch (Exception ignored) { }
    }

    private static String findLocalPairingSecret(Context context, String deviceId, String base) {
        if (deviceId == null || deviceId.trim().isEmpty()) return null;
        try {
            com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity paired =
                    registry.get(deviceId);
            if (paired != null && paired.enabled && !Strings.isNullOrEmpty(paired.clientSecret))
                return paired.clientSecret;
        } catch (Exception ignored) { }

        try {
            SharedPreferences legacy = prefs(context);
            String secret = legacy.getString(KEY_SECRET, null);
            String savedId = legacy.getString(KEY_DEVICE_ID, null);
            String savedBase = legacy.getString(KEY_BASE, null);
            boolean sameIdentity = !Strings.isNullOrEmpty(savedId)
                    ? deviceId.equals(savedId)
                    : sameEndpointHost(savedBase, base);
            if (!Strings.isNullOrEmpty(secret) && sameIdentity) return secret;
        } catch (Exception ignored) { }
        return null;
    }

    private static boolean verifyPairingAtBase(String base, String secret, String expectedDeviceId)
            throws Exception {
        JSONObject verified = authenticatedRequest(base, secret, "/v1/pairing/verify", "");
        return verified.optBoolean("authenticated", false)
                && expectedDeviceId.equals(verified.optString("deviceId", ""));
    }

    private static boolean sameEndpointHost(String first, String second) {
        if (Strings.isNullOrEmpty(first) || Strings.isNullOrEmpty(second)) return false;
        return endpointHost(first).equalsIgnoreCase(endpointHost(second));
    }

    private static boolean isUnauthorized(Exception error) {
        String message = error == null ? "" : String.valueOf(error.getMessage());
        return message.contains("HTTP 401") || message.contains("signature_mismatch")
                || message.contains("not_paired");
    }

    public static JSONObject command(Context context, String action) throws Exception {
        if (!action.matches("shutdown|restart|cancel-shutdown|lock")) {
            throw new IllegalArgumentException("Недопустимая команда Windows Agent.");
        }
        SharedPreferences p = prefs(context);
        String base = p.getString(KEY_BASE, null);
        String secret = p.getString(KEY_SECRET, null);
        if (base == null || secret == null) throw new IllegalStateException("Windows Agent ещё не сопряжён.");
        base = currentBaseForLegacyPairing(context, p, base);
        String path = "/v1/command/" + action;
        long timestamp = System.currentTimeMillis() / 1000L;
        byte[] nonceBytes = new byte[16];
        new SecureRandom().nextBytes(nonceBytes);
        String nonce = Base64.encodeToString(nonceBytes, Base64.NO_WRAP | Base64.URL_SAFE);
        String payload = "POST\n" + path + "\n" + timestamp + "\n" + nonce + "\n";
        byte[] key = Base64.decode(secret, Base64.DEFAULT);
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key, "HmacSHA256"));
        String signature = Base64.encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        JSONObject result = request(base, "POST", path, "", new String[]{Long.toString(timestamp), nonce, signature});
        if (result.has("accepted") && !result.optBoolean("accepted")) {
            throw new IllegalStateException("Windows Agent не принял команду.");
        }
        return result;
    }

    /** Persist a verified address only when it changes; card polling must not write Room every few seconds. */
    private static void saveVerifiedRoute(Context context, JSONObject identity, String base, String secret)
            throws Exception {
        String deviceId = identity == null ? "" : identity.optString("deviceId", "").trim();
        if (deviceId.isEmpty()) throw new IllegalStateException("Windows Agent не сообщил постоянный ID устройства.");
        com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity previous = registry.get(deviceId);
        if (previous == null) {
            saveRegistryPair(context, identity, base, secret);
            return;
        }
        if (!previous.enabled) return;
        if (base.equals(previous.baseUrl)) return;

        java.util.LinkedHashSet<String> endpoints = new java.util.LinkedHashSet<>();
        endpoints.add(base);
        try {
            org.json.JSONArray old = new org.json.JSONArray(
                    previous.endpointUrlsJson == null ? "[]" : previous.endpointUrlsJson);
            for (int i = 0; i < old.length(); i++) {
                String endpoint = old.optString(i, "");
                if (!endpoint.isEmpty()) endpoints.add(endpoint);
            }
        } catch (Exception ignored) { }
        org.json.JSONArray updated = new org.json.JSONArray();
        for (String endpoint : endpoints) updated.put(endpoint);
        previous.baseUrl = base;
        previous.endpointUrlsJson = updated.toString();
        previous.lastSeenAt = System.currentTimeMillis();
        registry.update(previous);
    }

    private static void saveRegistryPair(Context context, JSONObject identity, String base, String secret)
            throws Exception {
        if (identity == null) throw new IllegalStateException("Windows Agent не сообщил постоянный ID устройства.");
        String deviceId = identity.optString("deviceId", "").trim();
        if (deviceId.isEmpty()) throw new IllegalStateException("Windows Agent не сообщил постоянный ID устройства.");
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device =
                new com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity();
        device.deviceId = deviceId;
        device.displayName = identity.optString("name", "Windows PC").trim();
        device.baseUrl = base;
        device.clientSecret = secret;
        device.createdAt = System.currentTimeMillis();
        device.lastSeenAt = device.createdAt;
        device.voiceAliasesJson = "[]";
        com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity previous = registry.get(deviceId);
        if (previous != null) {
            device.createdAt = previous.createdAt;
            device.voiceAliasesJson = previous.voiceAliasesJson;
            device.endpointUrlsJson = previous.endpointUrlsJson;
            device.isDefault = previous.isDefault;
            device.enabled = previous.enabled;
        } else {
            device.endpointUrlsJson = new org.json.JSONArray().put(base).toString();
            device.isDefault = registry.getDefault() == null;
        }
        registry.addPairedDevice(device, device.isDefault);
    }

    /**
     * Sends a public SSH key to a discovered Windows Agent for owner approval in its local web manager.
     * No pairing secret or private key is transmitted.
     */
    /**
     * Submit a new Android Keystore public key directly to a pairing already
     * imported into this standalone package. Avoids UDP discovery and does not
     * export or copy the old app's private key.
     */
    public static JSONObject requestSshKeyApprovalForImportedPairing(Context context,
            com.ymid.wakeonlan.persistence.models.Device device, String username, String keyAlias) throws Exception {
        if (device == null) throw new IllegalArgumentException("Карточка устройства не загружена.");
        if (username == null || !username.trim().matches("[A-Za-z0-9._-]{1,64}"))
            throw new IllegalArgumentException("Укажи корректное имя пользователя Windows.");
        String publicKey = com.ymid.wakeonlan.security.SshKeyManager.getOpenSshPublicKey(keyAlias);
        if (publicKey == null || publicKey.trim().isEmpty())
            throw new IllegalStateException("Не удалось прочитать открытый ключ из Android Keystore.");

        com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
        List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> paired = registry.getAll();
        String wanted = normalizeDeviceName(device.name);
        String savedHost = endpointHost(device.sshAddress);
        if (savedHost.isEmpty()) savedHost = endpointHost(device.statusIp);
        List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> matches = new ArrayList<>();
        for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity candidate : paired) {
            if (candidate == null || !candidate.enabled) continue;
            String pairedName = normalizeDeviceName(candidate.displayName);
            boolean sameName = !wanted.isEmpty() && wanted.equals(pairedName);
            boolean sameAddress = !savedHost.isEmpty()
                    && savedHost.equalsIgnoreCase(endpointHost(candidate.baseUrl));
            if (sameName || sameAddress) matches.add(candidate);
        }
        if (matches.isEmpty() && paired.size() == 1 && paired.get(0).enabled) matches.add(paired.get(0));
        if (matches.size() != 1)
            throw new IllegalStateException(matches.isEmpty()
                    ? "Для устройства не найдено сохранённое сопряжение Windows Agent."
                    : "Найдено несколько сопряжений Windows Agent; нельзя выбрать компьютер автоматически.");

        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity target = matches.get(0);
        String base = normalizeBase(target.baseUrl);
        JSONObject body = new JSONObject();
        body.put("deviceName", device.name == null || device.name.trim().isEmpty()
                ? target.displayName : device.name.trim());
        body.put("deviceId", "revision-device-" + Integer.toHexString(
                ((device.name == null ? "" : device.name) + "|" + savedHost).hashCode()));
        body.put("username", username.trim());
        body.put("publicKey", publicKey.trim());
        JSONObject response = request(base, "POST", "/v1/ssh-key-requests", body.toString(), null);
        response.put("agentName", target.displayName);
        response.put("agentAddress", base);
        return response;
    }

    public static JSONObject requestSshKeyApproval(Context context,
            com.ymid.wakeonlan.persistence.models.Device device, String username, String keyAlias) throws Exception {
        if (device == null) throw new IllegalArgumentException("Карточка устройства не загружена.");
        if (username == null || !username.trim().matches("[A-Za-z0-9._-]{1,64}"))
            throw new IllegalArgumentException("Укажи корректное имя пользователя Windows в карточке устройства.");
        if (keyAlias == null || keyAlias.trim().isEmpty())
            throw new IllegalStateException("SSH-ключ ещё не создан.");
        String publicKey = com.ymid.wakeonlan.security.SshKeyManager.getOpenSshPublicKey(keyAlias);
        if (publicKey == null || publicKey.trim().isEmpty())
            throw new IllegalStateException("Не удалось прочитать открытый ключ из Android Keystore.");
        List<JSONObject> found = discover(context);
        String wanted = normalizeDeviceName(device.name);
        String savedHost = endpointHost(device.sshAddress);
        if (savedHost.isEmpty()) savedHost = endpointHost(device.statusIp);
        List<JSONObject> matches = new ArrayList<>();
        for (JSONObject candidate : found) {
            String address = candidate.optString("address", "").trim();
            String agentName = normalizeDeviceName(candidate.optString("name", ""));
            boolean sameName = !wanted.isEmpty() && (wanted.equals(agentName) ||
                    (wanted.contains("studio") && agentName.contains("studio")));
            boolean sameAddress = !savedHost.isEmpty() && savedHost.equals(address);
            if (sameName || sameAddress) matches.add(candidate);
        }
        if (matches.isEmpty() && found.size() == 1) matches.add(found.get(0));
        if (matches.isEmpty())
            throw new IllegalStateException("Windows Agent не найден. Проверь, что компьютер включён и очки находятся в той же локальной сети.");
        if (matches.size() > 1)
            throw new IllegalStateException("Найдено несколько Windows Agent. Уточни имя или IP компьютера в карточке устройства.");
        JSONObject target = matches.get(0);
        String base = normalizeBase(target.optString("baseUrl", ""));
        JSONObject body = new JSONObject();
        body.put("deviceName", device.name == null || device.name.trim().isEmpty() ? "RE:Vision" : device.name.trim());
        body.put("deviceId", "revision-device-" + Integer.toHexString((device.name + "|" + savedHost).hashCode()));
        body.put("username", username.trim());
        body.put("publicKey", publicKey.trim());
        JSONObject response = request(base, "POST", "/v1/ssh-key-requests", body.toString(), null);
        response.put("agentName", target.optString("name", "Windows PC"));
        response.put("agentAddress", target.optString("address", ""));
        return response;
    }

    /** Executes an allow-listed command on a specifically selected paired computer. */
    public static JSONObject command(Context context, String deviceId, String action) throws Exception {
        if (deviceId == null || deviceId.trim().isEmpty())
            throw new IllegalArgumentException("Не указан ID компьютера.");
        if (!action.matches("shutdown|restart|cancel-shutdown|lock"))
            throw new IllegalArgumentException("Недопустимая команда Windows Agent.");
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).get(deviceId);
        if (device == null || !device.enabled)
            throw new IllegalStateException("Компьютер не найден или отключён в списке устройств.");
        return authenticatedRequestForDevice(context, device,
                "/v1/command/" + action, "");
    }

    /** Executes a voice phrase on the selected paired computer, never on an arbitrary LAN host. */
    public static JSONObject executePhrase(Context context, String deviceId, String phrase) throws Exception {
        if (deviceId == null || deviceId.trim().isEmpty())
            throw new IllegalArgumentException("Не указан ID компьютера.");
        if (phrase == null || phrase.trim().isEmpty() || phrase.trim().length() > 160)
            throw new IllegalArgumentException("Не распознана голосовая фраза для запуска команды.");
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).get(deviceId);
        if (device == null || !device.enabled)
            throw new IllegalStateException("Компьютер не найден или отключён в списке устройств.");
        JSONObject body = new JSONObject();
        body.put("phrase", phrase.trim());
        return authenticatedRequestForDevice(context, device,
                "/v1/command/execute", body.toString());
    }

    public static JSONObject executePhrase(Context context, String deviceId, String phrase,
            java.util.List<String> alternatives) throws Exception {
        if (deviceId == null || deviceId.trim().isEmpty())
            throw new IllegalArgumentException("Не указан ID компьютера.");
        if (phrase == null || phrase.trim().isEmpty() || phrase.trim().length() > 160)
            throw new IllegalArgumentException("Не распознана голосовая фраза для запуска команды.");
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).get(deviceId);
        if (device == null || !device.enabled)
            throw new IllegalStateException("Компьютер не найден или отключён в списке устройств.");
        JSONObject body = new JSONObject();
        body.put("phrase", phrase.trim());
        org.json.JSONArray arr = new org.json.JSONArray();
        java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
        unique.add(phrase.trim());
        if (alternatives != null) for (String item : alternatives) {
            if (item != null && !item.trim().isEmpty() && item.trim().length() <= 160 && unique.size() < 5)
                unique.add(item.trim());
        }
        for (String item : unique) arr.put(item);
        body.put("alternatives", arr);
        return authenticatedRequestForDevice(context, device, "/v1/command/execute", body.toString());
    }

    /**
     * Resolves a Windows Agent from the device name already known to RE:Vision.
     * First use the paired-agent display name/aliases; if the spoken name is a
     * saved scanner entry, associate it with the paired agent by its current
     * discovered identity or matching saved endpoint. Pairing secrets remain
     * keyed only by the Windows Agent's stable deviceId.
     */
    private static com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity resolveRegisteredDevice(
            Context context, String requestedName) throws Exception {
        com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
        String wanted = normalizeDeviceName(requestedName);
        if (wanted.isEmpty()) {
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity defaultDevice = registry.getDefault();
            if (defaultDevice != null) return defaultDevice;
            throw new IllegalStateException("Не указано имя компьютера и не выбрано устройство по умолчанию.");
        }

        java.util.List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> paired = registry.getAll();
        java.util.List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> exact =
                new java.util.ArrayList<>();
        for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device : paired) {
            if (!device.enabled) continue;
            boolean match = wanted.equals(normalizeDeviceName(device.displayName));
            try {
                org.json.JSONArray aliases = new org.json.JSONArray(device.voiceAliasesJson);
                for (int i = 0; !match && i < aliases.length(); i++)
                    match = wanted.equals(normalizeDeviceName(aliases.optString(i, "")));
            } catch (Exception ignored) { }
            if (match) exact.add(device);
        }
        if (exact.size() == 1) return exact.get(0);
        if (exact.size() > 1)
            throw new IllegalStateException("Имя компьютера неоднозначно. Уточни имя устройства.");

        // The spoken label may be the friendly name stored by RE:Vision's own
        // network scanner, while the Windows Agent advertises the Windows host name.
        java.util.List<com.ymid.wakeonlan.persistence.models.Device> scanned =
                com.ymid.wakeonlan.persistence.repository.DeviceRepository.getInstance(context).getAll();
        java.util.List<com.ymid.wakeonlan.persistence.models.Device> scannedMatches =
                new java.util.ArrayList<>();
        for (com.ymid.wakeonlan.persistence.models.Device item : scanned) {
            if (item != null && wanted.equals(normalizeDeviceName(item.name))) scannedMatches.add(item);
        }
        if (scannedMatches.size() > 1)
            throw new IllegalStateException("В списке RE:Vision несколько устройств с таким именем.");

        // Also consult the live scan screen. This lets a spoken hostname resolve
        // immediately after RE:Vision discovers it, without manually entering an IP
        // or adding the scan result to the saved-device list first.
        java.util.List<String> liveScanIps = new java.util.ArrayList<>();
        for (com.ymid.wakeonlan.ui.scan.model.NetworkScanDevice scanItem
                : com.ymid.wakeonlan.ui.scan.NetworkScanCache.snapshot()) {
            if (scanItem != null && scanItem.getName() != null && scanItem.getName().isPresent()
                    && wanted.equals(normalizeDeviceName(scanItem.getName().get()))) {
                String ip = scanItem.getIpAddress();
                if (ip != null && !ip.trim().isEmpty() && !liveScanIps.contains(ip.trim()))
                    liveScanIps.add(ip.trim());
            }
        }
        if (liveScanIps.size() > 1)
            throw new IllegalStateException("Сканирование RE:Vision нашло несколько компьютеров с таким именем.");

        java.util.LinkedHashSet<String> scannedEndpointHosts = new java.util.LinkedHashSet<>(liveScanIps);
        for (com.ymid.wakeonlan.persistence.models.Device saved : scannedMatches) {
            String statusHost = endpointHost(saved.statusIp);
            String sshHost = endpointHost(saved.sshAddress);
            if (!statusHost.isEmpty()) scannedEndpointHosts.add(statusHost);
            if (!sshHost.isEmpty()) scannedEndpointHosts.add(sshHost);
        }

        java.util.List<JSONObject> discovered = new java.util.ArrayList<>();
        try { discovered = discover(context); } catch (Exception ignored) { }

        java.util.List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> resolved =
                new java.util.ArrayList<>();
        for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity pairedDevice : paired) {
            if (!pairedDevice.enabled) continue;
            JSONObject live = null;
            for (JSONObject candidate : discovered) {
                if (pairedDevice.deviceId.equals(candidate.optString("deviceId", ""))) {
                    live = candidate;
                    break;
                }
            }

            boolean match = live != null
                    && wanted.equals(normalizeDeviceName(live.optString("name", "")));

            if (!match && !liveScanIps.isEmpty()) {
                String currentAgentHost = live != null
                        ? endpointHost(live.optString("address", ""))
                        : endpointHost(pairedDevice.baseUrl);
                match = liveScanIps.contains(currentAgentHost);
            }

            if (!match && !scannedMatches.isEmpty()) {
                com.ymid.wakeonlan.persistence.models.Device saved = scannedMatches.get(0);
                String savedName = normalizeDeviceName(saved.name);
                String agentName = normalizeDeviceName(pairedDevice.displayName);
                String discoveredName = live == null ? "" : normalizeDeviceName(live.optString("name", ""));
                match = savedName.equals(agentName) || savedName.equals(discoveredName);

                if (!match) {
                    String savedStatusHost = endpointHost(saved.statusIp);
                    String savedSshHost = endpointHost(saved.sshAddress);
                    String liveHost = live == null ? "" : endpointHost(live.optString("address", ""));
                    String pairedHost = endpointHost(pairedDevice.baseUrl);
                    match = (!savedStatusHost.isEmpty()
                                    && (savedStatusHost.equals(liveHost) || savedStatusHost.equals(pairedHost)))
                            || (!savedSshHost.isEmpty()
                                    && (savedSshHost.equals(liveHost) || savedSshHost.equals(pairedHost)));
                }
            }

            // UDP discovery is subnet-local. If the RE:Vision scanner knows a
            // candidate address, verify the stable Windows Agent ID directly over
            // HTTP on 47821. Only an exact ID match can refresh this paired endpoint.
            if (!match && !scannedEndpointHosts.isEmpty()) {
                match = refreshEndpointForDevice(context, pairedDevice, scannedEndpointHosts);
            } else if (match && !scannedEndpointHosts.isEmpty()) {
                refreshEndpointForDevice(context, pairedDevice, scannedEndpointHosts);
            }

            if (match) resolved.add(pairedDevice);
        }

        if (resolved.size() == 1) return resolved.get(0);
        if (resolved.size() > 1)
            throw new IllegalStateException("Имя устройства соответствует нескольким сопряжённым компьютерам.");
        if (!scannedMatches.isEmpty() || !liveScanIps.isEmpty())
            throw new IllegalStateException("Устройство «" + requestedName
                    + "» найдено сканированием RE:Vision, но для него не найден соответствующий сопряжённый Windows Agent.");
        throw new IllegalStateException("Устройство «" + requestedName
                + "» не найдено среди устройств RE:Vision и обнаруженных Windows Agent.");
    }

    private static boolean refreshEndpointForDevice(Context context,
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device,
            java.util.Set<String> candidateHosts) {
        for (String host : candidateHosts) {
            try {
                String base = normalizeBase("http://" + host + ":47821");
                JSONObject identity = request(base, "GET", "/v1/discovery", "", null);
                if (!device.deviceId.equals(identity.optString("deviceId", ""))) continue;

                org.json.JSONArray endpoints = new org.json.JSONArray();
                endpoints.put(base);
                try {
                    org.json.JSONArray old = new org.json.JSONArray(
                            device.endpointUrlsJson == null ? "[]" : device.endpointUrlsJson);
                    for (int i = 0; i < old.length(); i++) {
                        String previous = old.optString(i, "");
                        if (!previous.isEmpty() && !previous.equals(base)) endpoints.put(previous);
                    }
                } catch (Exception ignored) { }
                device.baseUrl = base;
                device.endpointUrlsJson = endpoints.toString();
                device.lastSeenAt = System.currentTimeMillis();
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).update(device);
                return true;
            } catch (Exception ignored) {
                // A stale scanner result or a host without Windows Agent is not a match.
            }
        }
        return false;
    }

    private static String endpointHost(String endpoint) {
        if (endpoint == null || endpoint.trim().isEmpty()) return "";
        try {
            String value = endpoint.trim();
            if (!value.contains("://")) value = "http://" + value;
            return new URL(value).getHost().toLowerCase(Locale.ROOT);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean isLegacyStudioAlias(String value) {
        String normalized = normalizeDeviceName(value);
        return normalized.equals("studio") || normalized.equals("studiopc")
                || normalized.equals("студия") || normalized.equals("студиописи");
    }

    private static String normalizeDeviceName(String value) {
        if (value == null) return "";
        String normalized = value.toLowerCase(java.util.Locale.ROOT)
                .replace('ё', 'е').replaceAll("[^a-zа-я0-9]", "");
        // Treat the spoken Cyrillic alias "студио локал" as the same RE:Vision
        // device name as its Latin display form "Studio Local".
        return normalized.replace("студиолокал", "studiolocal");
    }

    public static JSONObject executePhraseForDeviceName(Context context, String deviceName, String phrase) throws Exception {
        if (deviceName == null || deviceName.trim().isEmpty()) return executePhraseOnDefault(context, phrase);
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device;
        try {
            device = resolveRegisteredDevice(context, deviceName);
        } catch (IllegalStateException notFound) {
            if (isLegacyStudioAlias(deviceName)
                    && isConfigured(context)) return executePhrase(context, phrase);
            throw notFound;
        }
        if (device == null) throw new IllegalStateException("Компьютер по умолчанию не настроен.");
        return executePhrase(context, device.deviceId, phrase);
    }

    public static JSONObject executePhraseForDeviceName(Context context, String deviceName, String phrase,
            java.util.List<String> alternatives) throws Exception {
        if (deviceName == null || deviceName.trim().isEmpty())
            return executePhraseOnDefault(context, phrase, alternatives);
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device;
        try {
            device = resolveRegisteredDevice(context, deviceName);
        } catch (IllegalStateException notFound) {
            if (isLegacyStudioAlias(deviceName) && isConfigured(context))
                return executeLegacyPhrase(context, phrase, alternatives);
            throw notFound;
        }
        return executePhrase(context, device.deviceId, phrase, alternatives);
    }

    public static JSONObject commandForDeviceName(Context context, String deviceName, String action) throws Exception {
        if (deviceName == null || deviceName.trim().isEmpty()) {
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity defaultDevice =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).getDefault();
            if (defaultDevice != null) return command(context, defaultDevice.deviceId, action);
            return command(context, action);
        }
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device;
        try {
            device = resolveRegisteredDevice(context, deviceName);
        } catch (IllegalStateException notFound) {
            if (isLegacyStudioAlias(deviceName) && isConfigured(context))
                return command(context, action);
            throw notFound;
        }
        return command(context, device.deviceId, action);
    }

    /**
     * Resolve the current LAN address for the Windows Agent paired to a saved RE:Vision
     * device. The resolver checks live discovery and stable Agent identity before returning
     * an address; it never trusts a hostname or a stale IP by itself.
     */
    public static String currentAddressForDevice(Context context,
            com.ymid.wakeonlan.persistence.models.Device target) {
        if (target == null || Strings.isNullOrEmpty(target.name)) return "";
        try {
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity paired =
                    resolveRegisteredDevice(context, target.name);
            if (paired != null && paired.enabled) {
                String address = endpointHost(paired.baseUrl);
                if (!address.isEmpty()) return address;
            }
        } catch (Exception ignored) {
            // The saved endpoint remains available as a last-known fallback in the caller.
        }
        return "";
    }

    /**
     * Resolve and authenticate the live Windows Agent route for a saved RE:Vision device.
     * A discovered IP is returned as current only after its stable device ID and HMAC
     * pairing proof both match the locally stored pairing.
     */
    public static JSONObject liveStatusForDevice(Context context,
            com.ymid.wakeonlan.persistence.models.Device target) {
        JSONObject result = new JSONObject();
        try {
            result.put("status", -1);
            result.put("address", "");
            if (context == null || target == null || Strings.isNullOrEmpty(target.name)) return result;

            com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
            String wanted = normalizeDeviceName(target.name);
            java.util.LinkedHashSet<String> targetHosts = new java.util.LinkedHashSet<>();
            String statusHost = endpointHost(target.statusIp);
            String sshHost = endpointHost(target.sshAddress);
            if (!statusHost.isEmpty()) targetHosts.add(statusHost);
            if (!sshHost.isEmpty()) targetHosts.add(sshHost);
            for (String host : com.ymid.wakeonlan.network.DeviceNetworkProfiles.statusAddresses(target)) {
                String normalized = endpointHost(host);
                if (!normalized.isEmpty()) targetHosts.add(normalized);
            }

            java.util.List<com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity> matches =
                    new java.util.ArrayList<>();
            for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity item : registry.getAll()) {
                if (item == null || !item.enabled) continue;
                boolean match = wanted.equals(normalizeDeviceName(item.displayName));
                try {
                    org.json.JSONArray aliases = new org.json.JSONArray(
                            item.voiceAliasesJson == null ? "[]" : item.voiceAliasesJson);
                    for (int i = 0; !match && i < aliases.length(); i++) {
                        match = wanted.equals(normalizeDeviceName(aliases.optString(i, "")));
                    }
                } catch (Exception ignored) { }

                if (!match && !targetHosts.isEmpty()) {
                    java.util.LinkedHashSet<String> pairedHosts = new java.util.LinkedHashSet<>();
                    String host = endpointHost(item.baseUrl);
                    if (!host.isEmpty()) pairedHosts.add(host);
                    try {
                        org.json.JSONArray endpoints = new org.json.JSONArray(
                                item.endpointUrlsJson == null ? "[]" : item.endpointUrlsJson);
                        for (int i = 0; i < endpoints.length(); i++) {
                            host = endpointHost(endpoints.optString(i, ""));
                            if (!host.isEmpty()) pairedHosts.add(host);
                        }
                    } catch (Exception ignored) { }
                    for (String candidate : targetHosts) {
                        if (pairedHosts.contains(candidate)) { match = true; break; }
                    }
                }
                if (match) matches.add(item);
            }

            if (matches.isEmpty()) {
                try {
                    com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity resolved =
                            resolveRegisteredDevice(context, target.name);
                    if (resolved != null && resolved.enabled) matches.add(resolved);
                } catch (Exception ignored) { }
            }
            if (matches.size() != 1) {
                result.put("status", matches.isEmpty() ? -1 : -2);
                return result;
            }

            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity paired = matches.get(0);
            JSONObject live = null;
            try {
                for (JSONObject item : discover(context)) {
                    if (paired.deviceId.equals(item.optString("deviceId", ""))) {
                        live = item;
                        break;
                    }
                }
            } catch (Exception ignored) { }

            // Some access points suppress UDP broadcast. Search the active Wi-Fi subnet,
            // and accept a candidate only when its advertised stable ID matches the pairing.
            if (live == null) live = findAgentOnCurrentWifi(context, paired.deviceId);

            if (live != null) {
                String base = normalizeBase(live.optString("baseUrl", ""));
                JSONObject status = request(base, "GET", "/v1/status", "", null);
                if (!paired.deviceId.equals(status.optString("deviceId", ""))) {
                    result.put("status", 0);
                    return result;
                }
                if (!status.optBoolean("paired", false)) {
                    result.put("status", -1);
                    return result;
                }
                if (Strings.isNullOrEmpty(paired.clientSecret)) {
                    result.put("status", 2);
                    return result;
                }
                if (!verifyPairingAtBase(base, paired.clientSecret, paired.deviceId)) {
                    result.put("status", 3);
                    return result;
                }
                saveVerifiedRoute(context, live, base, paired.clientSecret);
                com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity updated =
                        registry.get(paired.deviceId);
                String verifiedAddress = updated == null ? endpointHost(base) : endpointHost(updated.baseUrl);
                result.put("status", 1);
                result.put("address", verifiedAddress);
                return result;
            }

            // If live discovery did not answer, still verify known saved routes.
            int fallbackState = probeForDevice(context, target, "");
            result.put("status", fallbackState);
            if (fallbackState == 1) {
                com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity updated =
                        registry.get(paired.deviceId);
                if (updated != null) result.put("address", endpointHost(updated.baseUrl));
            }
            return result;
        } catch (Exception error) {
            try {
                result.put("status", 0);
                result.put("error", error.getClass().getSimpleName());
            } catch (Exception ignored) { }
            return result;
        }
    }

    public static JSONObject statusForDeviceName(Context context, String deviceName) throws Exception {
        if (deviceName == null || deviceName.trim().isEmpty()) {
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity defaultDevice =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).getDefault();
            return defaultDevice == null ? status(context) : status(context, defaultDevice.baseUrl);
        }
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device =
                resolveRegisteredDevice(context, deviceName);
        return status(context, device.baseUrl);
    }

    /** Executes on the configured default paired device; legacy STUDIO pairing remains supported. */
    public static JSONObject executePhraseOnDefault(Context context, String phrase) throws Exception {
        return executePhraseOnDefault(context, phrase, java.util.Collections.emptyList());
    }

    public static JSONObject executePhraseOnDefault(Context context, String phrase,
            java.util.List<String> alternatives) throws Exception {
        com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device =
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).getDefault();
        if (device != null) return executePhrase(context, device.deviceId, phrase, alternatives);
        return executeLegacyPhrase(context, phrase, alternatives);
    }

    private static JSONObject executeLegacyPhrase(Context context, String phrase,
            java.util.List<String> alternatives) throws Exception {
        if (phrase == null || phrase.trim().isEmpty() || phrase.trim().length() > 160)
            throw new IllegalArgumentException("Не распознана голосовая фраза для запуска команды.");
        SharedPreferences p = prefs(context);
        String base = p.getString(KEY_BASE, null);
        String secret = p.getString(KEY_SECRET, null);
        if (base == null || secret == null) throw new IllegalStateException("Windows Agent ещё не сопряжён.");
        base = currentBaseForLegacyPairing(context, p, base);
        JSONObject body = new JSONObject();
        body.put("phrase", phrase.trim());
        org.json.JSONArray arr = new org.json.JSONArray();
        java.util.LinkedHashSet<String> unique = new java.util.LinkedHashSet<>();
        unique.add(phrase.trim());
        if (alternatives != null) for (String item : alternatives) {
            if (item != null && !item.trim().isEmpty() && item.trim().length() <= 160 && unique.size() < 5)
                unique.add(item.trim());
        }
        for (String item : unique) arr.put(item);
        body.put("alternatives", arr);
        return authenticatedRequest(base, secret, "/v1/command/execute", body.toString(), 22000);
    }

    /**
     * Refreshes LAN routes from the Agent's stable deviceId, then tries known routes
     * in order. Discovery never changes the saved pairing secret or trusts a new device.
     */
    private static JSONObject authenticatedRequestForDevice(Context context,
            com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity device,
            String path, String body) throws Exception {
        // Fast path: try previously verified routes first. A normal voice command
        // should not trigger a subnet sweep when the saved endpoint is still alive.
        java.util.LinkedHashSet<String> routes = new java.util.LinkedHashSet<>();
        try {
            org.json.JSONArray saved = new org.json.JSONArray(device.endpointUrlsJson == null ? "[]" : device.endpointUrlsJson);
            for (int i = 0; i < saved.length(); i++) {
                String value = saved.optString(i, "");
                if (!value.isEmpty()) routes.add(value);
            }
        } catch (Exception ignored) { }
        if (device.baseUrl != null && !device.baseUrl.isEmpty()) {
            routes.remove(device.baseUrl);
            routes.add(device.baseUrl);
            // Keep the current primary endpoint first.
            java.util.LinkedHashSet<String> ordered = new java.util.LinkedHashSet<>();
            ordered.add(device.baseUrl);
            ordered.addAll(routes);
            routes = ordered;
        }
        Exception last = null;
        // Named-window focus may traverse multiple Windows virtual desktops.
        // Keep discovery/status probes short, but let commands return their verified result.
        int requestTimeout = ("/v1/command/execute".equals(path)
                || "/v1/command/execute-direct".equals(path)) ? 22000 : TIMEOUT_MS;
        for (String route : routes) {
            try {
                JSONObject result = authenticatedRequest(route, device.clientSecret, path, body, requestTimeout);
                device.baseUrl = route;
                device.lastSeenAt = System.currentTimeMillis();
                new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).update(device);
                return result;
            } catch (Exception error) { last = error; }
        }

        // Only recover/discover after all saved routes failed. Discovery still
        // verifies the stable deviceId before an updated endpoint is trusted.
        JSONObject currentAgent = findAgentOnCurrentWifi(context, device.deviceId);
        if (currentAgent != null) {
            String discovered = currentAgent.optString("baseUrl", "");
            if (!discovered.isEmpty() && !routes.contains(discovered)) {
                try {
                    JSONObject result = authenticatedRequest(discovered, device.clientSecret, path, body, requestTimeout);
                    java.util.LinkedHashSet<String> updatedRoutes = new java.util.LinkedHashSet<>();
                    updatedRoutes.add(discovered);
                    updatedRoutes.addAll(routes);
                    org.json.JSONArray updated = new org.json.JSONArray();
                    for (String route : updatedRoutes) updated.put(route);
                    device.endpointUrlsJson = updated.toString();
                    device.baseUrl = discovered;
                    device.lastSeenAt = System.currentTimeMillis();
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).update(device);
                    return result;
                } catch (Exception error) { last = error; }
            }
        }
        throw last == null
                ? new IllegalStateException("Windows Agent не найден в локальной сети.")
                : last;
    }

    private static JSONObject authenticatedRequest(String base, String secret, String path, String body)
            throws Exception {
        return authenticatedRequest(base, secret, path, body, TIMEOUT_MS);
    }

    private static JSONObject authenticatedRequest(String base, String secret, String path, String body,
            int timeoutMs) throws Exception {
        long timestamp = System.currentTimeMillis() / 1000L;
        byte[] nonceBytes = new byte[16];
        new SecureRandom().nextBytes(nonceBytes);
        String nonce = Base64.encodeToString(nonceBytes, Base64.NO_WRAP | Base64.URL_SAFE);
        String payload = "POST\n" + path + "\n" + timestamp + "\n" + nonce + "\n" + body;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Base64.decode(secret, Base64.DEFAULT), "HmacSHA256"));
        String signature = Base64.encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        return request(base, "POST", path, body,
                new String[]{Long.toString(timestamp), nonce, signature}, timeoutMs);
    }

    public static JSONObject executePhrase(Context context, String phrase) throws Exception {
        if (phrase == null || phrase.trim().isEmpty() || phrase.trim().length() > 160) {
            throw new IllegalArgumentException("Не распознана голосовая фраза для запуска команды.");
        }
        SharedPreferences p = prefs(context);
        String base = p.getString(KEY_BASE, null);
        String secret = p.getString(KEY_SECRET, null);
        if (base == null || secret == null) throw new IllegalStateException("Windows Agent ещё не сопряжён.");
        JSONObject body = new JSONObject();
        body.put("phrase", phrase.trim());
        String bodyText = body.toString();
        String path = "/v1/command/execute";
        long timestamp = System.currentTimeMillis() / 1000L;
        byte[] nonceBytes = new byte[16];
        new SecureRandom().nextBytes(nonceBytes);
        String nonce = Base64.encodeToString(nonceBytes, Base64.NO_WRAP | Base64.URL_SAFE);
        String payload = "POST\n" + path + "\n" + timestamp + "\n" + nonce + "\n" + bodyText;
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(Base64.decode(secret, Base64.DEFAULT), "HmacSHA256"));
        String signature = Base64.encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
        return request(base, "POST", path, bodyText,
                new String[]{Long.toString(timestamp), nonce, signature});
    }

    public static void unpair(Context context) throws Exception {
        SharedPreferences p = prefs(context);
        String base = p.getString(KEY_BASE, null);
        String secret = p.getString(KEY_SECRET, null);
        if (base != null && secret != null) {
            String path = "/v1/unpair";
            long timestamp = System.currentTimeMillis() / 1000L;
            byte[] nonceBytes = new byte[16];
            new SecureRandom().nextBytes(nonceBytes);
            String nonce = Base64.encodeToString(nonceBytes, Base64.NO_WRAP | Base64.URL_SAFE);
            String payload = "POST\n" + path + "\n" + timestamp + "\n" + nonce + "\n";
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(Base64.decode(secret, Base64.DEFAULT), "HmacSHA256"));
            String signature = Base64.encodeToString(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
            request(base, "POST", path, "", new String[]{Long.toString(timestamp), nonce, signature});
        }
        prefs(context).edit().remove(KEY_BASE).remove(KEY_SECRET).remove(KEY_DEVICE_ID).commit();
    }

    /** Validates and canonicalizes a saved private-LAN Windows Agent endpoint. */
    public static String normalizeEndpoint(String input) throws Exception {
        return normalizeBase(input);
    }

    private static String normalizeBase(String input) throws Exception {
        if (input == null) throw new IllegalArgumentException("Укажи IP-адрес STUDIO PC.");
        String value = input.trim();
        if (!value.matches("(?i)^https?://[^/\\s:]+(?::[0-9]{1,5})?$")) {
            throw new IllegalArgumentException("Укажи адрес вида http://192.168.1.10:47821");
        }
        URL url = new URL(value);
        if (!"http".equalsIgnoreCase(url.getProtocol()) && !"https".equalsIgnoreCase(url.getProtocol())) {
            throw new IllegalArgumentException("Недопустимый протокол.");
        }
        InetAddress address = InetAddress.getByName(url.getHost());
        byte[] b = address.getAddress();
        boolean privateV4 = b.length == 4 && ((b[0] & 255) == 10 ||
                ((b[0] & 255) == 172 && (b[1] & 0xf0) == 16) ||
                ((b[0] & 255) == 192 && (b[1] & 255) == 168));
        boolean loopback = address.isLoopbackAddress();
        if (!privateV4 && !loopback && !address.isSiteLocalAddress()) {
            throw new IllegalArgumentException("Разрешены только адреса частной локальной сети.");
        }
        return value.replaceAll("/+$", "");
    }

    private static JSONObject request(String base, String method, String path, String body, String[] auth) throws Exception {
        return request(base, method, path, body, auth, TIMEOUT_MS);
    }

    private static JSONObject request(String base, String method, String path, String body, String[] auth,
            int timeoutMs) throws Exception {
        HttpURLConnection connection = (HttpURLConnection) new URL(base + path).openConnection();
        try {
            connection.setRequestMethod(method);
            connection.setConnectTimeout(Math.min(TIMEOUT_MS, timeoutMs));
            connection.setReadTimeout(timeoutMs);
            connection.setRequestProperty("Accept", "application/json");
            if (auth != null) {
                connection.setRequestProperty("X-Revision-Time", auth[0]);
                connection.setRequestProperty("X-Revision-Nonce", auth[1]);
                connection.setRequestProperty("X-Revision-Signature", auth[2]);
            }
            if ("POST".equals(method)) {
                connection.setDoOutput(true);
                connection.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                connection.setFixedLengthStreamingMode(bytes.length);
                try (OutputStream out = connection.getOutputStream()) { out.write(bytes); }
            }
            int status = connection.getResponseCode();
            InputStream stream = status >= 200 && status < 300 ? connection.getInputStream() : connection.getErrorStream();
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            if (stream != null) {
                try (InputStream in = stream) {
                    byte[] buffer = new byte[2048];
                    int count;
                    while ((count = in.read(buffer)) != -1) {
                        if (bytes.size() + count > 16384) throw new IllegalStateException("Ответ Windows Agent слишком велик.");
                        bytes.write(buffer, 0, count);
                    }
                }
            }
            String text = bytes.toString(StandardCharsets.UTF_8.name());
            if (status < 200 || status >= 300) throw new IllegalStateException("Windows Agent: HTTP " + status + (text.isEmpty() ? "" : " — " + text));
            return text.isEmpty() ? new JSONObject() : new JSONObject(text);
        } finally {
            connection.disconnect();
        }
    }
}
