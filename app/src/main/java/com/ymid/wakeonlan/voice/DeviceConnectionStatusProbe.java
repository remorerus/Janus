package com.ymid.wakeonlan.voice;

import android.content.Context;

import com.google.common.base.Strings;
import com.ymid.wakeonlan.network.DeviceNetworkProfiles;
import com.ymid.wakeonlan.persistence.models.Device;
import com.ymid.wakeonlan.security.AndroidKeyStoreKeyProvider;
import com.ymid.wakeonlan.security.KeystoreEcdsaSignature;
import com.ymid.wakeonlan.security.SshKeyManager;
import com.ymid.wakeonlan.security.TofuHostKeyVerifier;

import net.schmizz.sshj.DefaultConfig;
import net.schmizz.sshj.SSHClient;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.LinkedHashSet;

/** Shared, truthful service probes for device cards and the glasses home widget. */
public final class DeviceConnectionStatusProbe {
    private DeviceConnectionStatusProbe() { }

    /**
     * 1=SSH public-key authentication succeeded, 2=TCP port is reachable but SSH
     * authentication failed, 0=unreachable, -1=SSH credentials/key are not configured.
     */
    public static int probeSsh(Context context, Device target, String activeAddress) {
        if (context == null || target == null) return -1;
        String username = target.sshUsername == null ? "" : target.sshUsername.trim();
        String alias = target.sshKeyAlias == null ? "" : target.sshKeyAlias.trim();
        if (username.isEmpty() || alias.isEmpty()
                || SshKeyManager.getOpenSshPublicKey(alias) == null) return -1;

        int port = target.sshPort == null || target.sshPort < 1 ? 22 : target.sshPort;
        LinkedHashSet<String> hosts = new LinkedHashSet<>();
        if (!Strings.isNullOrEmpty(activeAddress)) hosts.add(activeAddress.trim());
        if (!Strings.isNullOrEmpty(target.sshAddress)) hosts.add(target.sshAddress.trim());
        hosts.addAll(DeviceNetworkProfiles.statusAddresses(target));
        if (hosts.isEmpty()) return -1;

        boolean tcpReachable = false;
        for (String host : hosts) {
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(host, port), 1000);
                tcpReachable = true;
            } catch (Exception ignored) {
                continue;
            }

            TofuHostKeyVerifier verifier = new TofuHostKeyVerifier(context);
            DefaultConfig config = new DefaultConfig();
            config.setKeyAlgorithms(KeystoreEcdsaSignature.replaceIn(config.getKeyAlgorithms()));
            try (SSHClient client = new SSHClient(config)) {
                client.addHostKeyVerifier(verifier);
                client.setConnectTimeout(1400);
                client.connect(host, port);
                client.authPublickey(username, new AndroidKeyStoreKeyProvider(alias));
                return 1;
            } catch (Exception ignored) {
                // A reachable port alone is not an authenticated SSH session.
            }
        }
        return tcpReachable ? 2 : 0;
    }

    /** 1=HMAC-verified paired agent, 2=PC holds a key but this app lacks it, 3=key rejected. */
    public static int probeWindowsAgent(Context context, Device target, String activeAddress) {
        if (context == null || target == null) return -1;
        try {
            return WindowsAgentClient.probeForDevice(context.getApplicationContext(), target, activeAddress);
        } catch (Exception ignored) {
            return 0;
        }
    }
}
