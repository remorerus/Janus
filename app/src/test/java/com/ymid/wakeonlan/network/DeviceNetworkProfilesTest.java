package com.ymid.wakeonlan.network;

import android.net.LinkAddress;
import android.net.LinkProperties;

import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

import java.net.InetAddress;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.*;

@RunWith(RobolectricTestRunner.class)
@Config(sdk = 32)
public final class DeviceNetworkProfilesTest {
    @Test public void savedAddressesFromPreviousWifiAreNotProbeCandidates() throws Exception {
        LinkProperties active = new LinkProperties();
        active.addLinkAddress(new LinkAddress(InetAddress.getByName("192.168.137.1"), 24));

        List<String> candidates = DeviceNetworkProfiles.addressesOnActiveNetwork(
                Arrays.asList("192.168.1.106", "192.168.137.42", "10.0.0.20"), active);

        assertEquals(1, candidates.size());
        assertEquals("192.168.137.42", candidates.get(0));
    }

    @Test public void partialSubnetPrefixesAreComparedCorrectly() throws Exception {
        LinkProperties active = new LinkProperties();
        active.addLinkAddress(new LinkAddress(InetAddress.getByName("192.168.137.1"), 26));
        assertTrue(DeviceNetworkProfiles.isAddressOnActiveNetwork("192.168.137.63", active));
        assertFalse(DeviceNetworkProfiles.isAddressOnActiveNetwork("192.168.137.65", active));
    }

    @Test public void sameSubnetAddressMeasuredBeforeWifiSwitchIsStillNotCurrent() throws Exception {
        LinkProperties active = new LinkProperties();
        active.addLinkAddress(new LinkAddress(InetAddress.getByName("192.168.137.1"), 24));

        assertTrue(DeviceNetworkProfiles.isAddressOnActiveNetwork("192.168.137.42", active));
        assertFalse(DeviceNetworkProfiles.isAddressOnActiveNetwork("192.168.1.106", active));
        assertFalse(DeviceNetworkProfiles.isAddressOnActiveNetwork("192.168.137.42", new LinkProperties()));
    }
}
