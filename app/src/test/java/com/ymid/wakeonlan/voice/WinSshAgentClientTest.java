package com.ymid.wakeonlan.voice;

import org.junit.Test;
import org.bouncycastle.jce.provider.BouncyCastleProvider;

import java.security.KeyPairGenerator;
import java.security.Security;

import static org.junit.Assert.assertEquals;

public class WinSshAgentClientTest {
    @Test
    public void installsBundledBouncyCastleWithX25519Support() throws Exception {
        WinSshAgentClient.ensureBouncyCastleProvider();
        assertEquals(BouncyCastleProvider.class, Security.getProvider("BC").getClass());
        assertEquals(false, "BC".equals(Security.getProviders()[0].getName()));
        KeyPairGenerator.getInstance("X25519", "BC");
    }

    @Test
    public void appendsSelectedDeviceNameWhenAiuiHasSeparatedIt() {
        assertEquals("открой аимп ссш Студио локал",
                WinSshAgentClient.appendDeviceNameToPhrase("открой аимп ссш", "Студио локал"));
    }

    @Test
    public void doesNotAppendDeviceNameTwice() {
        assertEquals("открой аимп ссш Студио локал",
                WinSshAgentClient.appendDeviceNameToPhrase(
                        "открой аимп ссш Студио локал", "Студио локал"));
    }

    @Test(expected = IllegalArgumentException.class)
    public void rejectsMissingDeviceNameInsteadOfSendingUnscopedPhrase() {
        WinSshAgentClient.appendDeviceNameToPhrase("открой аимп ссш", " ");
    }
}
