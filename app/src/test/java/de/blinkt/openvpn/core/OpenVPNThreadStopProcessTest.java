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
import static org.junit.Assert.fail;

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
