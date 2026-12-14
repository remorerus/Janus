package com.ymid.wakeonlan.voice;

import android.content.Context;
import android.util.Base64;

import com.ymid.wakeonlan.persistence.models.Device;
import com.ymid.wakeonlan.security.AndroidKeyStoreKeyProvider;
import com.ymid.wakeonlan.security.TofuHostKeyVerifier;

import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;
import net.schmizz.sshj.connection.channel.direct.Session;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/** Executes a saved phrase through Windows OpenSSH and the Win SSH Agent command runner. */
public final class WinSshAgentClient {
    private static final int CONNECT_TIMEOUT_MS = 5000;
    private static final int COMMAND_TIMEOUT_MS = 15000;
    private static final String RUNNER = "C:\\Program Files\\REVision Windows Agent\\run-ssh-command.ps1";

    private WinSshAgentClient() {}

    public static JSONObject executePhrase(Context context, Device device, String phrase) throws Exception {
        if (device == null) throw new IllegalArgumentException("STUDIO device is not configured.");
        if (phrase == null || phrase.trim().isEmpty()) throw new IllegalArgumentException("Voice phrase is empty.");
        String host = device.sshAddress == null || device.sshAddress.trim().isEmpty()
                ? device.statusIp : device.sshAddress;
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        if (host != null && !host.trim().isEmpty()) hosts.add(host.trim());
        // Resolve the same named, already paired Windows Agent and add its current LAN
        // address as an SSH route. The SSH username and Android Keystore key remain unchanged.
        try {
            String wanted = normalizeName(device.name);
            com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry registry =
                    new com.ymid.wakeonlan.persistence.WindowsAgentDeviceRegistry(context);
            for (JSONObject discovered : WindowsAgentClient.discover(context)) {
                String agentId = discovered.optString("deviceId", "");
                com.ymid.wakeonlan.persistence.entities.WindowsAgentDeviceEntity paired =
                        registry.get(agentId);
                if (paired == null || !paired.enabled) continue;
                String agentName = normalizeName(discovered.optString("name", ""));
                boolean sameNamedPc = wanted.equals(agentName)
                        || (wanted.contains("studio") && agentName.contains("studio"));
                if (sameNamedPc) {
                    String address = discovered.optString("address", "").trim();
                    if (!address.isEmpty()) hosts.add(address);
                }
            }
        } catch (Exception ignored) { }
        if (hosts.isEmpty()) throw new IllegalStateException("SSH address is missing.");
        if (device.sshUsername == null || device.sshUsername.trim().isEmpty())
            throw new IllegalStateException("SSH Windows username is missing.");
        if (device.sshKeyAlias == null || device.sshKeyAlias.trim().isEmpty())
            throw new IllegalStateException("SSH key is not generated. Generate the key in RE:Vision device settings.");
        int port = device.sshPort == null || device.sshPort < 1 ? 22 : device.sshPort;

        String encodedPhrase = Base64.encodeToString(phrase.trim().getBytes(StandardCharsets.UTF_8),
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
                    ByteArrayOutputStream output = new ByteArrayOutputStream();
                    copyLimited(command.getInputStream(), output);
                    command.join(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                    Integer exit = command.getExitStatus();
                    String result = output.toString(StandardCharsets.UTF_8.name()).trim();
                    if (exit != null && exit != 0) {
                        throw new IllegalStateException(result.isEmpty()
                                ? "Win SSH Agent command failed with exit code " + exit : result);
                    }
                    JSONObject response = new JSONObject();
                    response.put("ok", true);
                    response.put("accepted", true);
                    response.put("phrase", phrase.trim());
                    response.put("output", result);
                    response.put("connectedHost", candidateHost);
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

    /**
     * Runs one of the existing built-in Windows system actions over the selected
     * device's SSH connection. The loopback Windows Agent endpoint preserves the
     * active-console lock implementation; no SSH catalog/UI command is created.
     */
    public static JSONObject executeSystemAction(Context context, Device device, String action) throws Exception {
        if (device == null) throw new IllegalArgumentException("Компьютер не выбран.");
        if (!"lock".equals(action) && !"restart".equals(action))
            throw new IllegalArgumentException("Недопустимое системное действие Windows.");

        if (device.sshUsername == null || device.sshUsername.trim().isEmpty())
            throw new IllegalStateException("Для выбранного компьютера не указано имя SSH-пользователя.");
        if (device.sshKeyAlias == null || device.sshKeyAlias.trim().isEmpty())
            throw new IllegalStateException("Для выбранного компьютера не создан SSH-ключ.");
        int port = device.sshPort == null || device.sshPort < 1 ? 22 : device.sshPort;

        // The Android app signs the exact body with the selected PC's paired Agent secret.
        // Only the short-lived signature is sent through SSH; the secret is never exposed.
        JSONObject authorization = WindowsAgentClient.sshSystemActionAuthorization(
                context, device.name, action);

        // Prefer the current address advertised by this exact paired Agent ID. Never
        // use a similarly named PC's discovery result as an SSH fallback.
        String host = "";
        String pairedDeviceId = authorization.optString("deviceId", "");
        try {
            for (JSONObject discovered : WindowsAgentClient.discover(context)) {
                if (pairedDeviceId.equals(discovered.optString("deviceId", ""))) {
                    host = discovered.optString("address", "").trim();
                    if (!host.isEmpty()) break;
                }
            }
        } catch (Exception ignored) { }
        if (host.isEmpty()) {
            host = device.sshAddress == null || device.sshAddress.trim().isEmpty()
                    ? device.statusIp : device.sshAddress;
        }
        if (host == null || host.trim().isEmpty())
            throw new IllegalStateException("Для выбранного компьютера не найден SSH-адрес.");

        String path = authorization.getString("path");
        String bodyBase64 = Base64.encodeToString(
                authorization.getString("body").getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
        String timestamp = authorization.getString("timestamp");
        String nonce = authorization.getString("nonce");
        String signature = authorization.getString("signature");

        String script = "$body = [Text.Encoding]::UTF8.GetString([Convert]::FromBase64String('"
                + bodyBase64 + "')); "
                + "$headers = @{ 'X-Revision-Time' = '" + timestamp
                + "'; 'X-Revision-Nonce' = '" + nonce
                + "'; 'X-Revision-Signature' = '" + signature + "' }; "
                + "$result = Invoke-RestMethod -Uri 'http://127.0.0.1:47821" + path
                + "' -Method Post -Headers $headers -ContentType 'application/json' -Body $body -TimeoutSec 10; "
                + "if ($result.accepted -ne $true) { throw ('Windows Agent did not accept " + action
                + ": ' + $result.error) }; $result | ConvertTo-Json -Compress";
        String encodedScript = Base64.encodeToString(
                script.getBytes(StandardCharsets.UTF_16LE), Base64.NO_WRAP);
        String remoteCommand = "powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -EncodedCommand "
                + encodedScript;

        TofuHostKeyVerifier verifier = new TofuHostKeyVerifier(context);
        DefaultConfig config = new DefaultConfig();
        config.setKeyAlgorithms(com.ymid.wakeonlan.security.KeystoreEcdsaSignature.replaceIn(config.getKeyAlgorithms()));
        try (SSHClient client = new SSHClient(config)) {
            client.addHostKeyVerifier(verifier);
            client.setConnectTimeout(CONNECT_TIMEOUT_MS);
            client.connect(host.trim(), port);
            client.authPublickey(device.sshUsername.trim(), new AndroidKeyStoreKeyProvider(device.sshKeyAlias));
            try (Session session = client.startSession()) {
                Session.Command command = session.exec(remoteCommand);
                ByteArrayOutputStream output = new ByteArrayOutputStream();
                copyLimited(command.getInputStream(), output);
                command.join(COMMAND_TIMEOUT_MS, TimeUnit.MILLISECONDS);
                Integer exit = command.getExitStatus();
                String resultText = output.toString(StandardCharsets.UTF_8.name()).trim();
                if (exit == null || exit != 0)
                    throw new IllegalStateException(resultText.isEmpty()
                            ? "SSH системное действие завершилось с ошибкой."
                            : resultText);
                JSONObject response = new JSONObject(resultText);
                if (!response.optBoolean("accepted", false))
                    throw new IllegalStateException("Windows Agent не подтвердил системное действие.");
                response.put("ok", true);
                response.put("connectedHost", host.trim());
                response.put("device", device.name == null ? "" : device.name);
                response.put("deviceId", authorization.optString("deviceId", ""));
                return response;
            }
        } catch (Exception error) {
            TofuHostKeyVerifier.Mismatch mismatch = verifier.getMismatch();
            if (mismatch != null) {
                throw new IllegalStateException("SSH host key changed for " + mismatch.getHost()
                        + ". Stored fingerprint: " + mismatch.getStoredFingerprint()
                        + "; presented fingerprint: " + mismatch.getPresentedFingerprint(), error);
            }
            throw error;
        }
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
