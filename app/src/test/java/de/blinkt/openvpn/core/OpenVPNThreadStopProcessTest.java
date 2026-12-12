package de.blinkt.openvpn.core;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class OpenVPNThreadStopProcessTest {

    @Test
    public void destroyProcessBeforeSuccessfulStartIsSafe() {
        OpenVPNThread.destroyProcess(null);
    }

    @Test
    public void destroyProcessRequestsTermination() {
        TrackingProcess process = new TrackingProcess();

        OpenVPNThread.destroyProcess(process);

        assertTrue(process.destroyCalled);
    }

    private static final class TrackingProcess extends Process {
        private boolean destroyCalled;

        @Override
        public OutputStream getOutputStream() {
            return new ByteArrayOutputStream();
        }

        @Override
        public InputStream getInputStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public InputStream getErrorStream() {
            return new ByteArrayInputStream(new byte[0]);
        }

        @Override
        public int waitFor() {
            return 0;
        }

        @Override
        public int exitValue() {
            return 0;
        }

        @Override
        public void destroy() {
            destroyCalled = true;
        }
    }
}
