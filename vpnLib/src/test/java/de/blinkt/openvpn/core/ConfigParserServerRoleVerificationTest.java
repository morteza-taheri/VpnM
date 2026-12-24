package de.blinkt.openvpn.core;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import de.blinkt.openvpn.VpnProfile;
import java.io.StringReader;
import org.junit.Test;

/** Regression tests for server-role and endpoint-identity policy on imported TLS clients. */
public class ConfigParserServerRoleVerificationTest {

    private VpnProfile parse(String config) throws Exception {
        ConfigParser parser = new ConfigParser();
        parser.parseConfig(new StringReader(config));
        return parser.convertProfile();
    }

    @Test
    public void clientDirectiveRequiresServerCertificateRoleButWarnsWithoutEndpointIdentity() throws Exception {
        VpnProfile profile = parse(
                "client\n" +
                "dev tun\n" +
                "proto tcp-client\n" +
                "remote vpn.example 443\n");

        assertTrue(profile.mExpectTLSCert);
        assertFalse(profile.mCheckRemoteCN);
        // EKU/server-role checking alone does not identify the intended endpoint.
        assertTrue(profile.mServerIdentityWarning);
    }

    @Test
    public void tlsClientDirectiveRequiresServerCertificateRole() throws Exception {
        VpnProfile profile = parse(
                "tls-client\n" +
                "dev tun\n" +
                "proto tcp-client\n" +
                "remote vpn.example 443\n");

        assertTrue(profile.mExpectTLSCert);
        assertTrue(profile.mServerIdentityWarning);
    }

    @Test
    public void explicitEndpointNameConstraintIsPreservedAlongsideServerRole() throws Exception {
        VpnProfile profile = parse(
                "client\n" +
                "dev tun\n" +
                "proto tcp-client\n" +
                "remote vpn.example 443\n" +
                "verify-x509-name vpn.example name\n");

        assertTrue(profile.mExpectTLSCert);
        assertTrue(profile.mCheckRemoteCN);
        assertFalse(profile.mServerIdentityWarning);
    }
}
