package com.ymid.wakeonlan.voice;

import android.content.Context;
import android.util.Base64;

import com.ymid.wakeonlan.BuildConfig;
import com.ymid.wakeonlan.persistence.models.Device;
import com.ymid.wakeonlan.security.AndroidKeyStoreKeyProvider;
import com.ymid.wakeonlan.security.TofuHostKeyVerifier;

import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.Session;

import org.json.JSONObject;

import org.bouncycastle.jce.provider.BouncyCastleProvider;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.security.Provider;
import java.security.Security;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Executes a saved phrase through Windows OpenSSH and the Win SSH Agent command runner. */
public final class WinSshAgentClient {
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int COMMAND_TIMEOUT_MS = 20000;
    private static final String RUNNER = "C:\\Program Files\\REVision SSH Agent\\run-ssh-command.ps1";

    private WinSshAgentClient() {}

    public static JSONObject executePhrase(Context context, Device device, String phrase) throws Exception {
        ensureBouncyCastleProvider();
        if (device == null) throw new IllegalArgumentException("STUDIO device is not configured.");
        if (phrase == null || phrase.trim().isEmpty()) throw new IllegalArgumentException("Voice phrase is empty.");

        String savedHost = device.sshAddress == null || device.sshAddress.trim().isEmpty()
                ? device.statusIp : device.sshAddress;
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        String targetName = device.name == null ? "" : device.name.trim();
        String routeMode = BuildConfig.SSH_ROUTE_MODE;

        if ("A".equals(routeMode)) {
            // SSH-A: control case. Use only the address already saved in the device card.
            addHost(hosts, savedHost);
        } else {
            // SSH-B / SSH-C: discover the already-paired PC by stable Windows Agent ID.
            // UDP discovery itself is unauthenticated, so the advertised identity is never
            // enough: the paired HMAC proof must succeed before its IP becomes an SSH route.
            List<JSONObject> discoveredAgents;
            try {
                discoveredAgents = WindowsAgentClient.discover(context);
            } catch (Exception discoveryError) {
                discoveredAgents = java.util.Collections.emptyList();
            }

            String wanted = normalizeName(device.name);
            com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
            String matchedId = null;
            String matchedHost = null;
            String matchedName = null;

            for (JSONObject discovered : discoveredAgents) {
                String agentId = discovered.optString("deviceId", "").trim();
                if (agentId.isEmpty()) continue;

                com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity paired =
                        registry.get(agentId);
                if (paired == null || !paired.enabled) continue;

                String agentName = normalizeName(discovered.optString("name", ""));
                String pairedName = normalizeName(paired.displayName);
                boolean sameNamedPc = wanted.equals(agentName)
                        || wanted.equals(pairedName)
                        || (wanted.contains("studio") && agentName.contains("studio"))
                        || hasVoiceAlias(paired.voiceAliasesJson, wanted);
                if (!sameNamedPc) continue;

                String baseUrl = discovered.optString("baseUrl", "").trim();
                if (baseUrl.isEmpty()) {
                    String address = discovered.optString("address", "").trim();
                    int agentPort = discovered.optInt("port", 47821);
                    if (!address.isEmpty()) baseUrl = "http://" + address + ":" + agentPort;
                }
                if (baseUrl.isEmpty()) continue;

                // WindowsAgentClient.status() validates the stable deviceId against the
                // locally stored pairing secret using /v1/pairing/verify (HMAC-SHA256).
                JSONObject pairedStatus = WindowsAgentClient.status(context, baseUrl);
                if (!pairedStatus.optBoolean("clientAuthenticated", false)) {
                    throw new IllegalStateException("SSH discovery found the paired PC, but its Windows Agent HMAC pairing proof failed. No fallback route was used.");
                }

                String address = discovered.optString("address", "").trim();
                if (address.isEmpty()) {
                    try { address = new java.net.URL(baseUrl).getHost(); }
                    catch (Exception ignored) { }
                }
                if (address.isEmpty()) continue;

                if (matchedId != null && !matchedId.equals(agentId)) {
                    throw new IllegalStateException("More than one paired Windows Agent matches this device name. Refine the device name or voice alias.");
                }
                matchedId = agentId;
                matchedHost = address;
                matchedName = paired.displayName;
            }

            if (matchedId != null) {
                addHost(hosts, matchedHost);
                if (matchedName != null && !matchedName.trim().isEmpty())
                    targetName = matchedName.trim();
            } else if ("C".equals(routeMode)) {
                // SSH-C: fallback is permitted only when stable-ID discovery found no
                // matching paired Agent. A detected HMAC mismatch above is a hard stop.
                addHost(hosts, savedHost);
            } else {
                // SSH-B deliberately has no saved-IP fallback.
                throw new IllegalStateException("SSH-B could not discover the paired Windows Agent by stable ID. Saved IP fallback is disabled.");
            }
        }

        if (hosts.isEmpty()) throw new IllegalStateException("SSH address is missing for route mode " + routeMode + ".");
        if (device.sshUsername == null || device.sshUsername.trim().isEmpty())
            throw new IllegalStateException("SSH Windows username is missing.");
        if (device.sshKeyAlias == null || device.sshKeyAlias.trim().isEmpty())
            throw new IllegalStateException("SSH key is not generated. Generate the key in RE:Vision device settings.");
        int port = device.sshPort == null || device.sshPort < 1 ? 22 : device.sshPort;

        // AIUI keeps the selected target separate from command text. Append the paired
        // Agent display name for routing; Windows Agent strips this exact suffix before
        // catalog matching, so saved Phrase fields remain short and device-independent.
        String commandPhrase = appendDeviceNameToPhrase(phrase, targetName);
        String encodedPhrase = Base64.encodeToString(commandPhrase.getBytes(StandardCharsets.UTF_8),
                Base64.NO_WRAP | Base64.URL_SAFE);
        String remoteCommand = "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File \""
                + RUNNER + "\" -PhraseBase64 " + encodedPhrase;

        Exception lastError = null;
        for (String candidateHost : hosts) {
            TofuHostKeyVerifier verifier = new TofuHostKeyVerifier(context);
            DefaultConfig config = new DefaultConfig();
            config.setKeyAlgorithms(com.ymid.wakeonlan.security.KeystoreEcdsaSignature.replaceIn(config.getKeyAlgorithms()));
            try (SSHClient client = new SSHClient(config)) {
                client.addHostKeyVerifier(verifier);
                client.setConnectTimeout(CONNECT_TIMEOUT_MS);
                client.connect(candidateHost, port);
                client.authPublickey(device.sshUsername.trim(), new AndroidKeyStoreKeyProvider(device.sshKeyAlias));
                try (Session session = client.startSession()) {
                    Session.Command command = session.exec(remoteCommand);
                    command.join(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    Integer exit = command.getExitStatus();
                    if (exit == null)
                        throw new IllegalStateException("Win SSH Agent command timed out after "
                                + COMMAND_TIMEOUT_MS + " ms.");
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    ByteArrayOutputStream errorOutput = new ByteArrayOutputStream();
                    copyLimited(command.getInputStream(), output);
                    copyLimited(command.getErrorStream(), errorOutput);
                    String result = output.toString(StandardCharsets.UTF_8.name()).trim();
                    String errorText = errorOutput.toString(StandardCharsets.UTF_8.name()).trim();
                    if (exit != 0) {
                        String detail = !errorText.isEmpty() ? errorText : result;
                        throw new IllegalStateException(detail.isEmpty()
                                ? "Win SSH Agent command failed with exit code " + exit : detail);
                    }
                    JSONObject response = new JSONObject();
                    response.put("ok", true);
                    response.put("accepted", true);
                    response.put("phrase", phrase.trim());
                    response.put("matchedPhrase", commandPhrase);
                    response.put("device", device.name);
                    response.put("output", result);
                    response.put("connectedHost", candidateHost);
                    response.put("sshRouteMode", routeMode);
                    response.put("sshPairedAgentId", "A".equals(routeMode) ? JSONObject.NULL : (matchedAgentIdForResponse(device, context)));
                    return response;
                }
            } catch (Exception error) {
                TofuHostKeyVerifier.Mismatch mismatch = verifier.getMismatch();
                if (mismatch != null) {
                    throw new IllegalStateException("SSH host key changed for " + mismatch.getHost()
                            + ". Stored fingerprint: " + mismatch.getStoredFingerprint()
                            + "; presented fingerprint: " + mismatch.getPresentedFingerprint(), error);
                }
                lastError = error;
            }
        }
        throw lastError == null ? new IllegalStateException("No SSH route is available.") : lastError;
    }

    private static void addHost(LinkedHashSet<String> hosts, String host) {
        if (host != null && !host.trim().isEmpty()) hosts.add(host.trim());
    }

    private static boolean hasVoiceAlias(String aliasesJson, String wanted) {
        if (wanted == null || wanted.isEmpty()) return false;
        try {
            org.json.JSONArray aliases = new org.json.JSONArray(aliasesJson == null ? "[]" : aliasesJson);
            for (int i = 0; i < aliases.length(); i++) {
                if (wanted.equals(normalizeName(aliases.optString(i, "")))) return true;
            }
        } catch (Exception ignored) { }
        return false;
    }

    private static String matchedAgentIdForResponse(Device device, Context context) {
        try {
            String wanted = normalizeName(device == null ? "" : device.name);
            for (com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity paired :
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context).getAll()) {
                if (paired != null && paired.enabled && (wanted.equals(normalizeName(paired.displayName))
                        || hasVoiceAlias(paired.voiceAliasesJson, wanted))) return paired.deviceId;
            }
        } catch (Exception ignored) { }
        return "";
    }

    /** Android ships an older BC provider under the same name; SSHJ needs the bundled BC X25519 implementation. */
    static synchronized void ensureBouncyCastleProvider() throws Exception {
        Provider current = Security.getProvider(BouncyCastleProvider.PROVIDER_NAME);
        if (current == null || !current.getClass().equals(BouncyCastleProvider.class)) {
            Security.removeProvider(BouncyCastleProvider.PROVIDER_NAME);
            // Keep Android's default keystore/signature providers ahead of BC; SSHJ addresses BC explicitly by name.
            Security.addProvider(new BouncyCastleProvider());
        }
        // Fail here with a precise crypto diagnostic instead of a later opaque SSH exit.
        KeyPairGenerator.getInstance("X25519", BouncyCastleProvider.PROVIDER_NAME);
    }

    static String appendDeviceNameToPhrase(String phrase, String deviceName) {
        String command = phrase == null ? "" : phrase.trim();
        String target = deviceName == null ? "" : deviceName.trim();
        if (command.isEmpty()) throw new IllegalArgumentException("Voice phrase is empty.");
        if (target.isEmpty()) throw new IllegalArgumentException("SSH target device name is missing.");

        String normalizedCommand = normalizeName(command);
        String normalizedTarget = normalizeName(target);
        if (normalizedCommand.endsWith(normalizedTarget)) return command;
        String combined = command + " " + target;
        if (combined.length() > 160)
            throw new IllegalArgumentException("Voice phrase plus device name exceeds 160 characters.");
        return combined;
    }

    private static String normalizeName(String value) {
        return value == null ? "" : value.toLowerCase(java.util.Locale.ROOT)
                .replace('ё', 'е').replaceAll("[^a-zа-я0-9]", "");
    }

    private static void copyLimited(InputStream input, ByteArrayOutputStream output) throws Exception {
        byte[] buffer = new byte[2048];
        int count;
        while ((count = input.read(buffer)) != -1) {
            if (output.size() + count > 16384) throw new IllegalStateException("Win SSH Agent output is too large.");
            output.write(buffer, 0, count);
        }
    }
}
