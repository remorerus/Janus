package com.ymid.wakeonlan.voice;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

public class WindowsAgentClientAddressTest {

    @Test
    public void ipv4FromNetworkOrder_usesNormalDottedDecimalOrder() {
        assertEquals("192.168.1.50",
                WindowsAgentClient.ipv4FromNetworkOrder(0xC0A80132));
    }

    @Test
    public void ipv4FromNetworkOrder_handlesAddressesWithHighBitSet() {
        assertEquals("192.168.1.1",
                WindowsAgentClient.ipv4FromNetworkOrder(0xC0A80101));
    }
}
