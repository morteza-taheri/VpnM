package de.blinkt.openvpn.core;

import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

public class OpenVPNThreadStopProcessTest {

    @Test
    public void destroyProcessBeforeSuccessfulStartIsSafe() {
        OpenVPNThread.destroyProcess(null);
    }

    @Test
    public void stopRequestedBeforeProcessPublicationDestroysTheLateProcess() {
        OpenVPNThread runner = new OpenVPNThread(null, new String[0], "", "");
        TrackingProcess process = new TrackingProcess();

        runner.stopProcess();
        publishProcess(runner, process);

        assertTrue(process.destroyCalled);
    }

    private static void publishProcess(OpenVPNThread runner, Process process) {
        runner.setProcessForTesting(process);
    }

    @Test
    public void destroyProcessRequestsTermination() {
        TrackingProcess process = new TrackingProcess();

        OpenVPNThread.destroyProcess(process);

        assertTrue(process.destroyCalled);
    }

    @Test
    public void cancelledStdinFutureIsReportedAsExecutionFailure() {
        FutureTask<OutputStream> future = new FutureTask<>(ByteArrayOutputStream::new);
        future.cancel(true);

        try {
            OpenVPNThread.awaitOpenVPNStdin(future);
            fail("Expected a checked startup failure");
        } catch (ExecutionException expected) {
            assertTrue(expected.getCause() instanceof CancellationException);
        } catch (InterruptedException unexpected) {
            Thread.currentThread().interrupt();
            fail("Unexpected interruption");
        }
    }

    @Test
    public void managementCommandLogPayloadIsRedacted() {
        assertEquals("MANAGEMENT: CMD [redacted]",
                OpenVPNThread.sanitizeManagementCommandLog(
                        "MANAGEMENT: CMD 'password \"Auth\" super-secret'"));
        assertEquals("TLS: Initial packet from peer",
                OpenVPNThread.sanitizeManagementCommandLog("TLS: Initial packet from peer"));
        assertEquals("timestamp flags MANAGEMENT: CMD [redacted]",
                OpenVPNThread.sanitizeManagementCommandLog(
                        "timestamp flags MANAGEMENT: CMD 'password \"Auth\" super-secret'"));
    }

    @Test
    public void logPatternCapturesAllHexFlagsAndRequiresDecimalTimestampSeparator() {
        java.util.regex.Matcher matcher = OpenVPNThread.LOG_PATTERN.matcher(
                "1380308330.240114 F8000002 Send to HTTP proxy");
        assertTrue(matcher.matches());
        assertEquals("F8000002", matcher.group(3));
        assertEquals(0xF8000002L, OpenVPNThread.parseLogFlags(matcher.group(3)));

        assertFalse(OpenVPNThread.LOG_PATTERN.matcher(
                "1380308330x240114 F8000002 Send to HTTP proxy").matches());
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
