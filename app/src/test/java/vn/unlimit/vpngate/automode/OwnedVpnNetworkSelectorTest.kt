package vn.unlimit.vpngate.automode

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OwnedVpnNetworkSelectorTest {
    private val mine = 12001
    private val other = 12002

    @Test
    fun selectsExactlyOneNetworkOwnedByThisApp() {
        val candidates = listOf(
            OwnedVpnNetworkSelector.Candidate(false, null),
            OwnedVpnNetworkSelector.Candidate(true, other),
            OwnedVpnNetworkSelector.Candidate(true, mine),
        )
        assertEquals(2, OwnedVpnNetworkSelector.selectIndex(candidates, mine))
    }

    @Test
    fun zeroOwnedNetworksIsUnknown() {
        assertNull(OwnedVpnNetworkSelector.selectIndex(
            listOf(OwnedVpnNetworkSelector.Candidate(false, null),
                OwnedVpnNetworkSelector.Candidate(true, other)), mine))
    }

    @Test
    fun multipleOwnedNetworksAreAmbiguous() {
        assertNull(OwnedVpnNetworkSelector.selectIndex(
            listOf(OwnedVpnNetworkSelector.Candidate(true, mine),
                OwnedVpnNetworkSelector.Candidate(true, mine)), mine))
    }

    @Test
    fun unknownVpnOwnerFailsClosedEvenWhenAnotherOwnedNetworkExists() {
        assertNull(OwnedVpnNetworkSelector.selectIndex(
            listOf(OwnedVpnNetworkSelector.Candidate(true, mine),
                OwnedVpnNetworkSelector.Candidate(true, null)), mine))
    }

    @Test
    fun unreadableNetworkCapabilitiesFailClosed() {
        assertNull(OwnedVpnNetworkSelector.selectIndex(
            listOf(OwnedVpnNetworkSelector.Candidate(false, null),
                OwnedVpnNetworkSelector.Candidate(null, null)), mine))
    }
}
