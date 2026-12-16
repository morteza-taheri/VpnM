package de.blinkt.openvpn.core;

import org.junit.Test;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.StringReader;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertTrue;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.fail;

public class OpenVPNThreadStopProcessTest {


    @Test
    public void boundedNativeLogReaderAcceptsExactLimitAndAllLineEndings() throws Exception {
        BufferedReader reader = new BufferedReader(new StringReader("abcd\r\nefgh\rijkl\n"));
        assertEquals("abcd", OpenVPNThread.readBoundedLine(reader, 4));
        assertEquals("efgh", OpenVPNThread.readBoundedLine(reader, 4));
        assertEquals("ijkl", OpenVPNThread.readBoundedLine(reader, 4));
        assertEquals(null, OpenVPNThread.readBoundedLine(reader, 4));
    }

    @Test
    public void boundedNativeLogReaderRejectsOversizedLineBeforeReturningIt() throws Exception {
        BufferedReader reader = new BufferedReader(new StringReader("abcde\n"));
        try {
            OpenVPNThread.readBoundedLine(reader, 4);
            fail("Expected oversized native log line to be rejected");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("exceeded"));
        }
    }

    @Test
    public void boundedNativeLogReaderReturnsFinalUnterminatedLine() throws Exception {
        BufferedReader reader = new BufferedReader(new StringReader("tail"));
        assertEquals("tail", OpenVPNThread.readBoundedLine(reader, 4));
        assertEquals(null, OpenVPNThread.readBoundedLine(reader, 4));
    }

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
    public void api26EscalatesToForcedTerminationWhenGracefulStopTimesOut() {
        TrackingProcess process = new TrackingProcess();
        process.timedWaitResult = false;

        OpenVPNThread.destroyProcess(process, 26);

        assertTrue(process.destroyCalled);
        assertTrue(process.timedWaitCalled);
        assertTrue(process.destroyForciblyCalled);
    }

    @Test
    public void api26DoesNotForceKillWhenGracefulStopCompletes() {
        TrackingProcess process = new TrackingProcess();
        process.timedWaitResult = true;

        OpenVPNThread.destroyProcess(process, 26);

        assertTrue(process.destroyCalled);
        assertTrue(process.timedWaitCalled);
        assertFalse(process.destroyForciblyCalled);
    }

    @Test
    public void api24UsesCompatibleBestEffortTerminationOnly() {
        TrackingProcess process = new TrackingProcess();

        OpenVPNThread.destroyProcess(process, 24);

        assertTrue(process.destroyCalled);
        assertFalse(process.timedWaitCalled);
        assertFalse(process.destroyForciblyCalled);
    }

    @Test
    public void api26EscalatesWhenGracefulWaitIsInterruptedAndRestoresInterrupt() {
        TrackingProcess process = new TrackingProcess();
        process.interruptTimedWait = true;

        try {
            OpenVPNThread.destroyProcess(process, 26);

            assertTrue(process.destroyCalled);
            assertTrue(process.timedWaitCalled);
            assertTrue(process.destroyForciblyCalled);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            // Do not leak the test's interrupt flag into the JUnit worker.
            Thread.interrupted();
        }
    }

    @Test
    public void stopBeforeProcessPublicationUnblocksStdinWaiter() {
        OpenVPNThread runner = new OpenVPNThread(null, new String[0], "", "");
        runner.stopProcess();

        try {
            runner.getOpenVPNStdin();
            fail("Expected stop request to cancel the pending stdin hand-off");
        } catch (ExecutionException expected) {
            assertTrue(expected.getCause() instanceof CancellationException);
        } catch (InterruptedException unexpected) {
            Thread.currentThread().interrupt();
            fail("Unexpected interruption");
        }
    }

    @Test
    public void failedNativeProcessStartupCompletesStdinFutureExceptionally() {
        OpenVPNThread.StdinFuture future =
                new OpenVPNThread.StdinFuture(ByteArrayOutputStream::new);
        IOException startupFailure = new IOException("executable could not be started");

        future.fail(startupFailure);

        try {
            OpenVPNThread.awaitOpenVPNStdin(future);
            fail("Expected native process startup failure to reach the service");
        } catch (ExecutionException expected) {
            assertEquals(startupFailure, expected.getCause());
        } catch (InterruptedException unexpected) {
            Thread.currentThread().interrupt();
            fail("Unexpected interruption");
        }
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
        private boolean timedWaitCalled;
        private boolean destroyForciblyCalled;
        private boolean timedWaitResult;
        private boolean interruptTimedWait;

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
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            timedWaitCalled = true;
            if (interruptTimedWait)
                throw new InterruptedException("simulated interruption");
            return timedWaitResult;
        }

        @Override
        public Process destroyForcibly() {
            destroyForciblyCalled = true;
            return this;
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
