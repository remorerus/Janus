package com.ymid.wakeonlan.voice;

import org.junit.Test;

import static org.junit.Assert.assertEquals;

public class WinSshAgentClientTest {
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
