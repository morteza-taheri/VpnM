/*
 * Copyright (c) 2012-2016 Arne Schwabe
 * Distributed under the GNU GPL v2 with additional terms. For full terms see the file doc/LICENSE.txt
 */

package de.blinkt.openvpn.core;

import android.annotation.SuppressLint;
import android.os.Build;
import android.util.Log;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.FileWriter;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedList;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import de.blinkt.openvpn.R;

public class OpenVPNThread implements Runnable {
    private static final String DUMP_PATH_STRING = "Dump path: ";
    static final int MAX_NATIVE_LOG_LINE_LENGTH = 64 * 1024;
    @SuppressLint("SdCardPath")
    private static final String TAG = "OpenVPN";
    // 1380308330.240114 18000002 Send to HTTP proxy: 'X-Online-Host: bla.blabla.com'
    static final Pattern LOG_PATTERN = Pattern.compile("(\\d+)\\.(\\d+) ([0-9a-fA-F]+) (.*)");
    public static final int M_FATAL = (1 << 4);
    public static final int M_NONFATAL = (1 << 5);
    public static final int M_WARN = (1 << 6);
    public static final int M_DEBUG = (1 << 7);
    private final StdinFuture mStreamFuture;

    /**
     * Completes the service-side stdin hand-off on both success and startup
     * failure. A plain FutureTask otherwise remains pending forever when
     * ProcessBuilder.start() fails before the child publishes its stdin stream.
     */
    static final class StdinFuture extends FutureTask<OutputStream> {
        StdinFuture(Callable<OutputStream> streamSupplier) {
            super(streamSupplier);
        }

        void fail(Throwable failure) {
            setException(failure);
        }
    }
    private OutputStream mOutputStream;

    private String[] mArgv;
    private volatile Process mProcess;
    private volatile boolean mStopRequested = false;
    private String mNativeDir;
    private String mTmpDir;
    private OpenVPNService mService;
    private String mDumpPath;
    private volatile boolean mNoProcessExitStatus = false;

    public OpenVPNThread(OpenVPNService service, String[] argv, String nativelibdir, String tmpdir) {
        mArgv = argv;
        mNativeDir = nativelibdir;
        mTmpDir = tmpdir;
        mService = service;
        mStreamFuture = new StdinFuture(() -> mOutputStream);
    }

    public void stopProcess() {
        // Publish cancellation before reading the process reference. If startup
        // has not published its Process yet, setProcess() observes this flag and
        // destroys the newly-created child immediately.
        mStopRequested = true;
        // Do not leave the service command thread blocked in getOpenVPNStdin()
        // if cancellation wins the race with ProcessBuilder.start().
        mStreamFuture.cancel(true);
        destroyProcess(mProcess);
    }

    void setProcessForTesting(Process process) {
        mProcess = process;
        if (mStopRequested) {
            destroyProcess(process);
        }
    }

    // Package-private seam keeps process termination policy testable without
    // launching a real OpenVPN executable or requiring an Android device.
    static void destroyProcess(Process process) {
        destroyProcess(process, Build.VERSION.SDK_INT);
    }

    static void destroyProcess(Process process, int sdkInt) {
        if (process == null)
            return;

        // First request a graceful termination on every supported Android API.
        process.destroy();

        // Process.destroyForcibly() and timed waitFor() are available from API 26.
        // Older Android releases retain best-effort destroy() semantics.
        if (sdkInt >= Build.VERSION_CODES.O) {
            try {
                if (!process.waitFor(250, TimeUnit.MILLISECONDS))
                    process.destroyForcibly();
            } catch (InterruptedException interrupted) {
                // A caller interruption must not prevent escalation of a child
                // that may otherwise outlive its service session.
                process.destroyForcibly();
                Thread.currentThread().interrupt();
            }
        }
    }

    void setReplaceConnection()
    {
        mNoProcessExitStatus=true;
    }

    @Override
    public void run() {
        try {
            Log.i(TAG, "Starting openvpn");
            startOpenVPNThreadArgs(mArgv);
            Log.i(TAG, "OpenVPN process exited");
        } catch (Exception e) {
            // Unblock startOpenVPN(), which waits for the stdin stream before
            // writing the generated profile. Without exceptional completion a
            // failed exec (ENOENT, EACCES, etc.) leaves that command blocked.
            mStreamFuture.fail(e);
            VpnStatus.logException("Starting OpenVPN Thread", e);
            Log.e(TAG, "OpenVPNThread Got " + e.toString());
        } finally {
            if (!mStreamFuture.isDone()) {
                mStreamFuture.fail(new IOException(
                        "OpenVPN process exited before its stdin stream became available"));
            }
            int exitvalue = 0;
            try {
                if (mProcess != null)
                    exitvalue = mProcess.waitFor();
            } catch (IllegalThreadStateException ite) {
                VpnStatus.logError("Illegal Thread state: " + ite.getLocalizedMessage());
            } catch (InterruptedException ie) {
                VpnStatus.logError("InterruptedException: " + ie.getLocalizedMessage());
                // waitFor() clears the interrupted flag when it throws. Ensure a
                // child that outlived the interrupted wait is still asked to stop.
                try {
                    destroyProcess(mProcess);
                } catch (RuntimeException stopFailure) {
                    VpnStatus.logException("Stopping interrupted OpenVPN process", stopFailure);
                }
                Thread.currentThread().interrupt();
            }
            if (exitvalue != 0) {
                VpnStatus.logError("Process exited with exit value " + exitvalue);
            }

            if (!mNoProcessExitStatus)
                VpnStatus.updateStateString("NOPROCESS", "No process running.", R.string.state_noprocess, ConnectionStatus.LEVEL_NOTCONNECTED);

            if (mDumpPath != null) {
                try {
                    BufferedWriter logout = new BufferedWriter(new FileWriter(mDumpPath + ".log"));
                    SimpleDateFormat timeformat = new SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.GERMAN);
                    for (LogItem li : VpnStatus.getlogbuffer()) {
                        String time = timeformat.format(new Date(li.getLogtime()));
                        logout.write(time + " " + li.getString(mService) + "\n");
                    }
                    logout.close();
                    VpnStatus.logError(R.string.minidump_generated);
                } catch (IOException e) {
                    VpnStatus.logError("Writing minidump log: " + e.getLocalizedMessage());
                }
            }

            if (!mNoProcessExitStatus)
                mService.openvpnStopped(this);
            Log.i(TAG, "Exiting");
        }
    }

    private void startOpenVPNThreadArgs(String[] argv) {
        LinkedList<String> argvlist = new LinkedList<String>();

        Collections.addAll(argvlist, argv);

        ProcessBuilder pb = new ProcessBuilder(argvlist);
        // Hack O rama

        String lbpath = genLibraryPath(argv, pb);

        pb.environment().put("LD_LIBRARY_PATH", lbpath);
        pb.environment().put("TMPDIR", mTmpDir);

        pb.redirectErrorStream(true);
        try {
            setProcessForTesting(pb.start());
            // Close the output, since we don't need it

            // Own both child-process pipes in this scope. The service receives stdin
            // through mStreamFuture, while this runner remains responsible for closing
            // it when stdout reaches EOF or log processing fails.
            try (OutputStream out = mProcess.getOutputStream();
                 BufferedReader br = new BufferedReader(new InputStreamReader(
                         mProcess.getInputStream(), StandardCharsets.UTF_8))) {
                mOutputStream = out;
                mStreamFuture.run();

                while (true) {
                    String logline = readBoundedLine(br, MAX_NATIVE_LOG_LINE_LENGTH);
                    if (logline == null)
                        return;

                    if (logline.startsWith(DUMP_PATH_STRING))
                        mDumpPath = logline.substring(DUMP_PATH_STRING.length());

                    Matcher m = LOG_PATTERN.matcher(logline);
                    if (m.matches()) {
                        long flags = parseLogFlags(m.group(3));
                        String msg = sanitizeManagementCommandLog(m.group(4));
                        int logLevel = (int) (flags & 0x0F);

                        VpnStatus.LogLevel logStatus = VpnStatus.LogLevel.INFO;

                        if ((flags & M_FATAL) != 0)
                            logStatus = VpnStatus.LogLevel.ERROR;
                        else if ((flags & M_NONFATAL) != 0)
                            logStatus = VpnStatus.LogLevel.WARNING;
                        else if ((flags & M_WARN) != 0)
                            logStatus = VpnStatus.LogLevel.WARNING;
                        else if ((flags & M_DEBUG) != 0)
                            logStatus = VpnStatus.LogLevel.VERBOSE;

                        if (msg.startsWith("MANAGEMENT: CMD"))
                            logLevel = Math.max(4, logLevel);

                        VpnStatus.logMessageOpenVPN(logStatus, logLevel, msg);
                        VpnStatus.addExtraHints(msg);
                    } else {
                        VpnStatus.logInfo("P:" + sanitizeManagementCommandLog(logline));
                    }

                    if (Thread.interrupted()) {
                        throw new InterruptedException("OpenVpn process was killed form java code");
                    }
                }
            }
        } catch (InterruptedException | IOException e) {
            VpnStatus.logException("Error reading from output of OpenVPN process", e);
            mStreamFuture.cancel(true);
            stopProcess();
        }


    }

    private String genLibraryPath(String[] argv, ProcessBuilder pb) {
        // Hack until I find a good way to get the real library path
        String applibpath = argv[0].replaceFirst("/cache/.*$", "/lib");

        String lbpath = pb.environment().get("LD_LIBRARY_PATH");
        if (lbpath == null)
            lbpath = applibpath;
        else
            lbpath = applibpath + ":" + lbpath;

        if (!applibpath.equals(mNativeDir)) {
            lbpath = mNativeDir + ":" + lbpath;
        }
        return lbpath;
    }


    /**
     * Reads one native stdout line while enforcing the limit before growing
     * the resulting String. Oversized lines throw IOException; the caller
     * treats this as a process I/O failure and terminates the VPN process.
     */
    static String readBoundedLine(BufferedReader reader, int maxLength) throws IOException {
        if (maxLength < 0)
            throw new IllegalArgumentException("maxLength must not be negative");

        StringBuilder line = new StringBuilder(Math.min(maxLength, 256));
        boolean sawCharacter = false;
        while (true) {
            int next = reader.read();
            if (next == -1)
                return sawCharacter ? line.toString() : null;
            sawCharacter = true;
            if (next == '\n')
                return line.toString();
            if (next == '\r') {
                reader.mark(1);
                int following = reader.read();
                if (following != '\n' && following != -1)
                    reader.reset();
                return line.toString();
            }
            if (line.length() >= maxLength)
                throw new IOException("OpenVPN native log line exceeded the configured limit");
            line.append((char) next);
        }
    }

    static String sanitizeManagementCommandLog(String message) {
        if (message == null)
            return null;
        int commandStart = message.indexOf("MANAGEMENT: CMD");
        if (commandStart >= 0)
            return message.substring(0, commandStart) + "MANAGEMENT: CMD [redacted]";
        return message;
    }

    static long parseLogFlags(String hexFlags) {
        return Long.parseLong(hexFlags, 16);
    }

    static OutputStream awaitOpenVPNStdin(Future<OutputStream> streamFuture)
            throws ExecutionException, InterruptedException {
        try {
            return streamFuture.get();
        } catch (CancellationException cancelled) {
            // Process startup can fail before the stdin FutureTask is completed.
            // Surface that as the checked startup failure handled by OpenVPNService
            // instead of letting CancellationException escape its command thread.
            throw new ExecutionException("OpenVPN process ended before stdin became available", cancelled);
        }
    }

    public OutputStream getOpenVPNStdin() throws ExecutionException, InterruptedException {
        return awaitOpenVPNStdin(mStreamFuture);
    }
}
