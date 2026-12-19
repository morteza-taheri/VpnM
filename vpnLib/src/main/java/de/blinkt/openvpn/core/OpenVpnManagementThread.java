/*
 * Copyright (c) 2012-2016 Arne Schwabe
 * Distributed under the GNU GPL v2 with additional terms. For full terms see the file doc/LICENSE.txt
 */

package de.blinkt.openvpn.core;

import android.content.Context;
import android.content.Intent;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.ParcelFileDescriptor;
import androidx.annotation.NonNull;

import android.system.Os;
import android.util.Log;

import org.jetbrains.annotations.NotNull;

import de.blinkt.openvpn.R;
import de.blinkt.openvpn.VpnProfile;

import java.io.FileDescriptor;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.util.*;

public class OpenVpnManagementThread implements Runnable, OpenVPNManagement {

    public static final int ORBOT_TIMEOUT_MS = 20 * 1000;
    private static final String TAG = "openvpn";
    // Management messages can contain remote-controlled log/info text. Bound
    // unterminated and complete lines before passing them to command parsing.
    static final int MAX_MANAGEMENT_LINE_LENGTH = 64 * 1024;
    private final Handler mResumeHandler;
    private volatile LocalSocket mSocket;
    private VpnProfile mProfile;
    private OpenVPNService mOpenVPNService;
    // Bound descriptors received from the native peer but not yet consumed by PROTECTFD.
    // Linux SCM_RIGHTS permits at most 253 descriptors in one message; retain that
    // as the per-session ceiling so a peer cannot grow this queue without bound.
    static final int MAX_PENDING_MANAGEMENT_FDS = 253;
    private LinkedList<FileDescriptor> mFDList = new LinkedList<>();
    private volatile LocalServerSocket mServerSocket;
    private final Object mSocketLifecycleLock = new Object();
    private volatile boolean mWaitingForRelease = false;
    private long mLastHoldRelease = 0;
    private LocalSocket mServerSocketOwner;
    private int maxAccMessageSize = 1200;

    private volatile pauseReason lastPauseReason = pauseReason.noNetwork;
    private volatile PausedStateCallback mPauseCallback;
    private volatile boolean mShuttingDown;
    private final Runnable mResumeHoldRunnable = () -> {
        if (!mShuttingDown && shouldBeRunning()) {
            releaseHoldCmd();
        }
    };
    private final Runnable mDeferredHoldReleaseRunnable = this::sendHoldReleaseCommands;
    private final Runnable orbotStatusTimeOutRunnable = new Runnable() {
        @Override
        public void run() {
            OrbotHelper.get(mOpenVPNService).removeStatusCallback(statusCallback);
            if (!mShuttingDown) {
                sendProxyCMD(Connection.ProxyType.SOCKS5, "127.0.0.1",
                        Integer.toString(OrbotHelper.SOCKS_PROXY_PORT_DEFAULT), false);
            }
        }
    };
    private OrbotHelper.StatusCallback statusCallback = new OrbotHelper.StatusCallback() {

        @Override
        public void onStatus(Intent statusIntent) {
            if (statusIntent == null || statusIntent.getExtras() == null) {
                VpnStatus.logDebug("Got Orbot status without extras");
                return;
            }

            StringBuilder extraKeys = new StringBuilder();
            for (String key : statusIntent.getExtras().keySet()) {
                if (extraKeys.length() > 0)
                    extraKeys.append(", ");
                // Log only key names. Status values are supplied by another app
                // and are not needed for diagnosing callback delivery.
                extraKeys.append(key);
            }
            VpnStatus.logDebug("Got Orbot status extras: " + extraKeys);
        }

        @Override
        public void onNotYetInstalled() {
            VpnStatus.logDebug("Orbot not yet installed");
        }

        @Override
        public void onOrbotReady(Intent intent, String socksHost, int socksPort) {
            mResumeHandler.removeCallbacks(orbotStatusTimeOutRunnable);
            OrbotHelper.get(mOpenVPNService).removeStatusCallback(this);
            if (!mShuttingDown) {
                sendProxyCMD(Connection.ProxyType.SOCKS5, socksHost, Integer.toString(socksPort), false);
            }
        }

        @Override
        public void onDisabled(Intent intent) {
            VpnStatus.logWarning("Orbot integration for external applications is disabled. Waiting %ds before connecting to the default port. Enable external app integration in Orbot or use Socks v5 config instead of Orbot to avoid this delay.");
        }
    };
    private transient Connection mCurrentProxyConnection;

    public OpenVpnManagementThread(VpnProfile profile, OpenVPNService openVpnService) {
        mProfile = profile;
        mOpenVPNService = openVpnService;
        mResumeHandler = new Handler(openVpnService.getMainLooper());

    }

    private boolean stopOpenVPN() {
        // Retire socket ownership atomically with listener publication. This
        // closes the startup window where stop() could miss a listener that
        // was still being bound and had not yet been assigned to mServerSocket.
        final LocalSocket managementSocketOwner;
        final LocalServerSocket serverSocket;
        final LocalSocket acceptedSocket;
        synchronized (mSocketLifecycleLock) {
            mShuttingDown = true;
            managementSocketOwner = mServerSocketOwner;
            mServerSocketOwner = null;
            serverSocket = mServerSocket;
            mServerSocket = null;
            acceptedSocket = mSocket;
            mSocket = null;
        }

        boolean sendCMD = false;
        try {
            mResumeHandler.removeCallbacks(mResumeHoldRunnable);
            mResumeHandler.removeCallbacks(mDeferredHoldReleaseRunnable);
            mResumeHandler.removeCallbacks(orbotStatusTimeOutRunnable);
            OrbotHelper.get(mOpenVPNService).removeStatusCallback(statusCallback);
            if (acceptedSocket != null) {
                // Serialize SIGINT with other management writes on this session.
                synchronized (this) {
                    try {
                        java.io.OutputStream outputStream = acceptedSocket.getOutputStream();
                        outputStream.write("signal SIGINT\n".getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        outputStream.flush();
                        sendCMD = true;
                    } catch (IOException | RuntimeException writeFailure) {
                        // The peer may already have exited or the socket may be closed.
                        VpnStatus.logDebug("Could not send OpenVPN management shutdown signal: "
                                + writeFailure.getClass().getSimpleName());
                    }
                }
            }
        } finally {
            // Socket ownership was detached above. Always close every owned FD,
            // even if callback removal or management signaling unexpectedly fails.
            // Closing a LocalSocket from another thread does not reliably
            // unblock a thread currently blocked in InputStream.read() on all
            // Android releases. Shut down the read side first so the management
            // reader observes EOF and can finish its finally cleanup promptly.
            shutdownSocketInputQuietly(acceptedSocket);
            closeSocketQuietly(acceptedSocket);
            closeServerSocketQuietly(serverSocket);
            closeSocketQuietly(managementSocketOwner);
        }
        return sendCMD;
    }

    public boolean openManagementInterface(@NonNull Context c) {
        // Bind on a local reference, but publish ownership under the same lock
        // used by stopOpenVPN(). A concurrent stop can close this socket even
        // while bind retries are in progress.
        final String socketName = c.getCacheDir().getAbsolutePath() + "/mgmtsocket";
        final LocalSocket localSocket = new LocalSocket();
        synchronized (mSocketLifecycleLock) {
            if (mShuttingDown) {
                closeSocketQuietly(localSocket);
                return false;
            }
            mServerSocketOwner = localSocket;
        }

        int tries = 8;
        while (tries > 0 && !localSocket.isBound()) {
            synchronized (mSocketLifecycleLock) {
                if (mShuttingDown || mServerSocketOwner != localSocket) {
                    closeSocketQuietly(localSocket);
                    return false;
                }
            }
            try {
                localSocket.bind(new LocalSocketAddress(socketName,
                        LocalSocketAddress.Namespace.FILESYSTEM));
            } catch (IOException e) {
                tries--;
                if (tries == 0) {
                    VpnStatus.logException("Could not bind management socket after retries", e);
                    closeManagementSocketOwner(localSocket);
                    return false;
                }

                try {
                    //noinspection BusyWait
                    Thread.sleep(300);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    closeManagementSocketOwner(localSocket);
                    return false;
                }
            }
        }

        if (!localSocket.isBound()) {
            VpnStatus.logError("Could not bind OpenVPN management socket");
            closeManagementSocketOwner(localSocket);
            return false;
        }

        synchronized (mSocketLifecycleLock) {
            if (mShuttingDown || mServerSocketOwner != localSocket) {
                closeSocketQuietly(localSocket);
                return false;
            }
            try {
                // Create the listener wrapper only after checking shutdown
                // under the publication lock; the LocalSocket remains the FD owner.
                // LocalServerSocket(FileDescriptor) does not own or close the
                // supplied descriptor. Retain the LocalSocket as the real owner
                // until accept completes or shutdown retires this listener.
                mServerSocket = new LocalServerSocket(localSocket.getFileDescriptor());
                return true;
            } catch (IOException e) {
                VpnStatus.logException(e);
                mServerSocketOwner = null;
                closeSocketQuietly(localSocket);
                return false;
            }
        }
    }
    /**
     * Closes the LocalSocket that owns the descriptor used by the listener wrapper.
     */
    private void closeManagementSocketOwner(LocalSocket expectedSocket) {
        boolean shouldClose;
        synchronized (mSocketLifecycleLock) {
            shouldClose = mServerSocketOwner == expectedSocket;
            if (shouldClose)
                mServerSocketOwner = null;
        }
        if (shouldClose)
            closeSocketQuietly(expectedSocket);
    }

    /**
     * @param cmd command to write to management socket
     * @return true if command have been sent
     */
    public synchronized boolean managmentCommand(String cmd) {
        // stopOpenVPN() publishes shutdown before acquiring this monitor to
        // send SIGINT. Reject every ordinary command that starts after that
        // publication; the stop path writes SIGINT directly under this monitor.
        if (mShuttingDown)
            return false;
        try {
            LocalSocket socket = mSocket;
            if (socket != null) {
                java.io.OutputStream outputStream = socket.getOutputStream();
                outputStream.write(cmd.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                outputStream.flush();
                return true;
            }
        } catch (IOException e) {
            // Ignore socket stack traces
        }
        return false;
    }

    @Override
    public void run() {
        byte[] buffer = new byte[2048];
        //	mSocket.setSoTimeout(5); // Setting a timeout cannot be that bad

        String pendingInput = "";
        LocalServerSocket listener = null;
        LocalSocket listenerOwner = null;
        try {
            // Capture both the listener wrapper and its actual FD owner before
            // accept. The wrapper created from a supplied FileDescriptor does
            // not own that descriptor.
            synchronized (mSocketLifecycleLock) {
                if (mShuttingDown)
                    return;
                listener = mServerSocket;
                listenerOwner = mServerSocketOwner;
            }
            if (listener == null || listenerOwner == null)
                return;
            LocalSocket acceptedSocket = listener.accept();
            synchronized (mSocketLifecycleLock) {
                if (mShuttingDown) {
                    closeSocketQuietly(acceptedSocket);
                    return;
                }
                mSocket = acceptedSocket;
            }
            InputStream instream = acceptedSocket.getInputStream();


            // Retire this exact listener and close its actual FD owner. A
            // LocalServerSocket built from a supplied FileDescriptor cannot
            // close that descriptor itself.
            closeManagementListener(listener, listenerOwner);

            managmentCommand("version 3\n");

            while (true) {

                int numbytesread = instream.read(buffer);
                if (numbytesread == -1)
                    return;

                FileDescriptor[] fds = null;
                try {
                    fds = acceptedSocket.getAncillaryFileDescriptors();
                } catch (IOException e) {
                    // Losing ancillary data makes the FIFO association between
                    // PROTECTFD requests and received descriptors unknowable.
                    // Do not continue the management stream in a desynchronized state.
                    VpnStatus.logException("Could not receive management descriptors; stopping session", e);
                    stopOpenVPN();
                    return;
                }
                if (fds != null && !enqueueAncillaryFileDescriptors(fds)) {
                    VpnStatus.logError("OpenVPN exceeded the pending management descriptor limit; stopping this session");
                    stopOpenVPN();
                    return;
                }

                String input = new String(buffer, 0, numbytesread, "UTF-8");

                pendingInput += input;

                pendingInput = processInput(pendingInput);
            }
        } catch (IOException e) {
            String message = e.getMessage();
            if (!"socket closed".equals(message) && !"Connection reset by peer".equals(message))
                VpnStatus.logException(e);
        } finally {
            // A runner that exits while its session is still live has lost the
            // only management reader. Retire the session as well as its sockets
            // so the native child cannot remain alive without a management path.
            // Keep a local accepted-socket reference for cleanup if stopOpenVPN()
            // itself encounters an unexpected runtime failure.
            final LocalSocket acceptedSocket = mSocket;
            try {
                if (!mShuttingDown) {
                    // Notify the service before local shutdown so it can destroy
                    // the exact native child, not merely send a best-effort SIGINT.
                    mOpenVPNService.onManagementReaderExit(this);
                    stopOpenVPN();
                }
            } catch (RuntimeException cleanupError) {
                VpnStatus.logException("Failed to retire OpenVPN management session after reader exit", cleanupError);
            } finally {
                closeSocketQuietly(acceptedSocket);
                closeManagementListener(listener, listenerOwner);
                closePendingFileDescriptors();
            }
        }
    }

    private void shutdownSocketInputQuietly(LocalSocket socket) {
        if (socket == null)
            return;
        try {
            socket.shutdownInput();
        } catch (IOException ignored) {
            // The socket may already be closed or not yet connected.
        }
    }

    private void closeSocketQuietly(LocalSocket socket) {
        if (socket == null)
            return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // The peer or stop path may already have closed it.
        }
    }

    private void closeServerSocketQuietly(LocalServerSocket socket) {
        if (socket == null)
            return;
        try {
            socket.close();
        } catch (IOException ignored) {
            // The listener may already have been closed after accept().
        }
    }

    /**
     * Retires only the listener/owner pair captured by this management runner.
     * Closing the LocalServerSocket wrapper alone is insufficient because its
     * FileDescriptor constructor does not own the supplied descriptor.
     */
    private void closeManagementListener(LocalServerSocket listener, LocalSocket owner) {
        synchronized (mSocketLifecycleLock) {
            if (mServerSocket == listener)
                mServerSocket = null;
            if (mServerSocketOwner == owner)
                mServerSocketOwner = null;
        }
        closeServerSocketQuietly(listener);
        closeSocketQuietly(owner);
    }

    static boolean isPendingFileDescriptorCountAllowed(int pendingCount, int incomingCount) {
        return pendingCount >= 0 && incomingCount >= 0
                && incomingCount <= MAX_PENDING_MANAGEMENT_FDS
                && pendingCount <= MAX_PENDING_MANAGEMENT_FDS - incomingCount;
    }

    /**
     * Queue only a bounded number of descriptors received over SCM_RIGHTS.
     * If the peer exceeds the limit, close the entire incoming batch; the
     * runner's finally block will retire descriptors already queued.
     */
    private boolean enqueueAncillaryFileDescriptors(FileDescriptor[] received) {
        int incomingCount = 0;
        for (FileDescriptor fd : received) {
            if (fd != null)
                incomingCount++;
        }
        if (!isPendingFileDescriptorCountAllowed(mFDList.size(), incomingCount)) {
            for (FileDescriptor fd : received) {
                if (fd != null)
                    fdClose(fd);
            }
            return false;
        }
        for (FileDescriptor fd : received) {
            if (fd != null)
                mFDList.addLast(fd);
        }
        return true;
    }

    /** Closes descriptors received over SCM_RIGHTS that OpenVPN never requested. */
    private void closePendingFileDescriptors() {
        FileDescriptor fd;
        while (!mFDList.isEmpty()) {
            fd = mFDList.pollFirst();
            if (fd != null)
                fdClose(fd);
        }
    }

    //! Hack O Rama 2000!
    private boolean protectFileDescriptor(FileDescriptor fd) {
        if (fd == null) {
            VpnStatus.logError("OpenVPN requested PROTECTFD without an ancillary descriptor");
            if (!mShuttingDown)
                failProtectFdAndRetireSession();
            return false;
        }

        // Serialize the actual protect() operation with stopOpenVPN() publishing
        // mShuttingDown under the same lifecycle lock. A command that loses this
        // race must never protect a late descriptor after the session is retired.
        synchronized (mSocketLifecycleLock) {
            if (mShuttingDown) {
                fdClose(fd);
                return false;
            }
            try {
                Method getInt = FileDescriptor.class.getDeclaredMethod("getInt$");
                int fdint = (Integer) getInt.invoke(fd);

                // You can even get more evil by parsing toString() and extract the int from that :)

                boolean protectedSocket = mOpenVPNService.protect(fdint);
                if (!protectedSocket) {
                    VpnStatus.logError("Android VpnService.protect() rejected an OpenVPN socket");
                    failProtectFdAndRetireSession();
                }
                return protectedSocket;
            } catch (NoSuchMethodException | InvocationTargetException | IllegalAccessException | RuntimeException e) {
                VpnStatus.logException("Failed to protect OpenVPN socket descriptor (" + fd + ")", e);
                failProtectFdAndRetireSession();
                return false;
            } finally {
                // The received descriptor is ours even if reflection or protect() fails.
                fdClose(fd);
            }
        }
    }

    /**
     * Publish the service-level failure and retire the management stream immediately.
     * The service callback is queued on another handler, so merely posting it would
     * leave a window in which this reader could process another native command.
     */
    private void failProtectFdAndRetireSession() {
        mOpenVPNService.onProtectFdFailure(this);
        stopOpenVPN();
    }
    static String protectFdNeedOkStatus(boolean protectedSocket) {
        return protectedSocket ? "ok" : "cancel";
    }

    private void fdClose(FileDescriptor fd) {
        if (fd == null)
            return;
        try {
            Os.close(fd);
        } catch (Exception e) {
            VpnStatus.logException("Failed to close fd (" + fd + ")", e);
        }
    }

    private String processInput(String pendingInput) {
        // A command may synchronously retire this management session (for
        // example PROTECTFD failure). Do not execute any later command that
        // happened to share the same socket read buffer.
        while (shouldContinueManagementInput(mShuttingDown)) {
            int newline = pendingInput.indexOf('\n');
            if (newline < 0) {
                if (!isManagementPartialLineLengthAllowed(pendingInput)) {
                    rejectOversizedManagementLine();
                    return "";
                }
                return pendingInput;
            }

            int lineLength = newline;
            if (lineLength > 0 && pendingInput.charAt(lineLength - 1) == '\r')
                lineLength--;
            if (!isManagementLineLengthAllowed(lineLength)) {
                rejectOversizedManagementLine();
                return "";
            }

            String command = pendingInput.substring(0, lineLength);
            pendingInput = pendingInput.substring(newline + 1);
            try {
                processCommand(command);
            } catch (RuntimeException malformedCommand) {
                // A malformed or unexpected management line must not kill the
                // reader thread and strand the process/socket lifecycle.
                // Do not include the raw line: PASSWORD/credential messages may
                // contain sensitive material.
                VpnStatus.logException("Failed to process OpenVPN management command", malformedCommand);
            }
        }
        return "";
    }

    static boolean shouldContinueManagementInput(boolean shuttingDown) {
        return !shuttingDown;
    }

    static boolean isManagementLineLengthAllowed(int length) {
        return length >= 0 && length <= MAX_MANAGEMENT_LINE_LENGTH;
    }

    /**
     * A CR may be the first half of a CRLF delimiter split across socket reads.
     * Permit exactly one extra trailing CR until the LF arrives; any subsequent
     * non-LF character makes the partial line oversized.
     */
    static boolean isManagementPartialLineLengthAllowed(String pendingInput) {
        if (pendingInput == null)
            return false;
        int length = pendingInput.length();
        if (isManagementLineLengthAllowed(length))
            return true;
        return length == MAX_MANAGEMENT_LINE_LENGTH + 1
                && pendingInput.charAt(length - 1) == '\r';
    }

    private void rejectOversizedManagementLine() {
        VpnStatus.logError("OpenVPN management line exceeded the configured safety limit; stopping this session");
        stopOpenVPN();
    }

    private void processCommand(String command) {
        // Ignore buffered events after this management session has begun shutdown.
        // In particular, do not process a late NEED-OK/OPENTUN or register new Orbot callbacks.
        if (mShuttingDown)
            return;
        //Log.i(TAG, "Line from managment" + command);

        if (command.startsWith(">") && command.contains(":")) {
            String[] parts = command.split(":", 2);
            String cmd = parts[0].substring(1);
            String argument = parts[1];

            switch (cmd) {
                case "INFO":
                /* Ignore greeting from management */
                    return;
                case "PASSWORD":
                    processPWCommand(argument);
                    break;
                case "HOLD":
                    handleHold(argument);
                    break;
                case "NEED-OK":
                    processNeedCommand(argument);
                    break;
                case "BYTECOUNT":
                    processByteCount(argument);
                    break;
                case "STATE":
                    if (!mShuttingDown)
                        processState(argument);
                    break;
                case "PROXY":
                    processProxyCMD(argument);
                    break;
                case "LOG":
                    processLogMessage(argument);
                    break;
                case "PK_SIGN":
                    processSignCommand(argument);
                    break;
                case "INFOMSG":
                    processInfoMessage(argument);
                    break;
                case "ACC":
                    processAccMessage(argument);
                    break;
                default:
                    VpnStatus.logWarning("MGMT: Got unrecognized command: " + cmd);
                    break;
            }
        } else if (command.startsWith("SUCCESS:")) {
            /* Ignore this kind of message too */
            return;
        } else if (command.startsWith("PROTECTFD: ")) {
            FileDescriptor fdtoprotect = mFDList.pollFirst();
            if (fdtoprotect != null) {
                protectFileDescriptor(fdtoprotect);
            } else {
                VpnStatus.logError("OpenVPN sent PROTECTFD without an ancillary descriptor");
                // Use the same synchronous stream retirement as every other
                // PROTECTFD failure. Posting only the service callback would
                // leave this reader free to process buffered native commands.
                failProtectFdAndRetireSession();
            }
        } else {
            Log.i(TAG, "Got unrecognized line from management (content omitted)");
            VpnStatus.logWarning("MGMT: Got unrecognized line from management (content omitted)");
        }
    }

    private void processInfoMessage(String info)
    {
        if (info.startsWith("OPEN_URL:") || info.startsWith("CR_TEXT:")
            || info.startsWith("WEB_AUTH:"))
        {
            mOpenVPNService.trigger_sso(info);
        }
        else
        {
            VpnStatus.logDebug("Info message from server:" + info);
        }
    }

    private void processAccMessage(String argument)
    {
        try {
            @NotNull AccMessage acc = AppCustomControl.parseAccMessage(argument);
            mOpenVPNService.receiveAccMessage(acc);
        } catch (Exception e) {
            VpnStatus.logException("Error parsing ACC message", e);
        }
    }

    private void processLogMessage(String argument) {
        String[] args = argument.split(",", 4);
        // 0 unix time stamp
        // 1 log level N,I,E etc.
                /*
                  (b) zero or more message flags in a single string:
          I -- informational
          F -- fatal error
          N -- non-fatal error
          W -- warning
          D -- debug, and
                 */
        // 2 log message


        VpnStatus.LogLevel level = switch (args[1]) {
            case "I" -> VpnStatus.LogLevel.INFO;
            case "W" -> VpnStatus.LogLevel.WARNING;
            case "D" -> VpnStatus.LogLevel.VERBOSE;
            case "F" -> VpnStatus.LogLevel.ERROR;
            default -> VpnStatus.LogLevel.INFO;
        };

        int ovpnlevel = Integer.parseInt(args[2]) & 0x0F;
        String msg = args[3];

        if (msg.startsWith("MANAGEMENT: CMD"))
            ovpnlevel = Math.max(4, ovpnlevel);
        msg = OpenVPNThread.sanitizeManagementCommandLog(msg);

        VpnStatus.logMessageOpenVPN(level, ovpnlevel, msg);
    }

    boolean shouldBeRunning() {
        if (mPauseCallback == null)
            return false;
        else
            return mPauseCallback.shouldBeRunning();
    }

    private void handleHold(String argument) {
        mWaitingForRelease = true;
        int waittime = Integer.parseInt(argument.split(":")[1]);
        if (shouldBeRunning()) {
            if (waittime > 1)
                VpnStatus.updateStateString("CONNECTRETRY", String.valueOf(waittime),
                        R.string.state_waitconnectretry, ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET);
            mResumeHandler.postDelayed(mResumeHoldRunnable, waittime * 1000L);
            if (waittime > 5)
                VpnStatus.logInfo(R.string.state_waitconnectretry, String.valueOf(waittime));
            else
                VpnStatus.logDebug(R.string.state_waitconnectretry, String.valueOf(waittime));

        } else {
            VpnStatus.updateStatePause(lastPauseReason);
        }
    }

    private synchronized void releaseHoldCmd() {
        if (mShuttingDown) {
            return;
        }
        mResumeHandler.removeCallbacks(mResumeHoldRunnable);
        mResumeHandler.removeCallbacks(mDeferredHoldReleaseRunnable);
        if ((System.currentTimeMillis() - mLastHoldRelease) < 5000) {
            // This Handler uses the main looper. Never sleep here: defer the
            // management writes instead of blocking the UI thread.
            mResumeHandler.postDelayed(mDeferredHoldReleaseRunnable, 3000);
            return;
        }
        sendHoldReleaseCommands();
    }

    private synchronized void sendHoldReleaseCommands() {
        if (mShuttingDown) {
            return;
        }
        mWaitingForRelease = false;
        mLastHoldRelease = System.currentTimeMillis();
        managmentCommand("hold release\n");
        managmentCommand("bytecount " + mBytecountInterval + "\n");
        managmentCommand("state on\n");
        //managmentCommand("log on all\n");
    }

    public void releaseHold() {
        if (mWaitingForRelease)
            releaseHoldCmd();
    }

    private void processProxyCMD(String argument) {
        String[] args = argument.split(",", 3);

        Connection.ProxyType proxyType = Connection.ProxyType.NONE;

        int connectionEntryNumber = Integer.parseInt(args[0]) - 1;
        String proxyport = null;
        String proxyname = null;
        boolean proxyUseAuth = false;

        Vector<Connection> activeConnections = new Vector<>();

        if (mProfile != null && mProfile.mConnections != null)
        {
            for (Connection conn: mProfile.mConnections)
            {
                if (conn.mEnabled)
                {
                    activeConnections.add(conn);
                }
            }
        }

        if (activeConnections.size() > connectionEntryNumber) {
            Connection connection = activeConnections.get(connectionEntryNumber);
            proxyType = connection.mProxyType;
            proxyname = connection.mProxyName;
            proxyport = connection.mProxyPort;
            proxyUseAuth = connection.mUseProxyAuth;

            // Use transient variable to remember http user/password
            mCurrentProxyConnection = connection;

        } else {
            VpnStatus.logError(String.format(Locale.ENGLISH, "OpenVPN is asking for a proxy of an unknown connection entry (%d)", connectionEntryNumber));
        }

        // atuo detection of proxy
        if (proxyType == Connection.ProxyType.NONE && mProfile != null) {
            SocketAddress proxyaddr = ProxyDetection.detectProxy(mProfile);
            if (proxyaddr instanceof InetSocketAddress) {
                InetSocketAddress isa = (InetSocketAddress) proxyaddr;
                proxyType = Connection.ProxyType.HTTP;
                proxyname = isa.getHostName();
                proxyport = String.valueOf(isa.getPort());
                proxyUseAuth = false;
            }
        }

        if (args.length >= 2 && proxyType == Connection.ProxyType.HTTP) {
            String proto = args[1];
            if (proto.equals("UDP")) {
                proxyname = null;
                VpnStatus.logInfo("Not using an HTTP proxy since the connection uses UDP");
            }
        }

        if (proxyType == Connection.ProxyType.ORBOT) {
            VpnStatus.updateStateString("WAIT_ORBOT", "Waiting for Orbot to start", R.string.state_waitorbot, ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET);
            OrbotHelper orbotHelper = OrbotHelper.get(mOpenVPNService);
            if (!OrbotHelper.checkTorReceier(mOpenVPNService))
                VpnStatus.logError("Orbot does not seem to be installed!");

            mResumeHandler.postDelayed(orbotStatusTimeOutRunnable, ORBOT_TIMEOUT_MS);
            orbotHelper.addStatusCallback(mOpenVPNService, statusCallback);

            orbotHelper.sendOrbotStartAndStatusBroadcast();
        } else {
            sendProxyCMD(proxyType, proxyname, proxyport, proxyUseAuth);
        }
    }

    private void sendProxyCMD(Connection.ProxyType proxyType, String proxyname, String proxyport, boolean usePwAuth) {
        if (proxyType != Connection.ProxyType.NONE && proxyname != null) {

            VpnStatus.logInfo(R.string.using_proxy, proxyname, proxyname);

            String pwstr =  usePwAuth ? " auto" : "";

            String proxycmd = String.format(Locale.ENGLISH, "proxy %s %s %s%s\n",
                    proxyType == Connection.ProxyType.HTTP ? "HTTP" : "SOCKS",
                    proxyname, proxyport, pwstr);
            managmentCommand(proxycmd);
        } else {
            managmentCommand("proxy NONE\n");
        }
    }

    private void processState(String argument) {
        String[] args = argument.split(",", 3);
        String currentstate = args[1];

        if (args[2].equals(",,"))
            VpnStatus.updateStateString(currentstate, "");
        else
            VpnStatus.updateStateString(currentstate, args[2]);
    }

    private void processByteCount(String argument) {
        //   >BYTECOUNT:{BYTES_IN},{BYTES_OUT}
        int comma = argument.indexOf(',');
        long in = Long.parseLong(argument.substring(0, comma));
        long out = Long.parseLong(argument.substring(comma + 1));

        VpnStatus.updateByteCount(in, out);

    }

    private void processNeedCommand(String argument) {
        int p1 = argument.indexOf('\'');
        int p2 = argument.indexOf('\'', p1 + 1);

        String needed = argument.substring(p1 + 1, p2);
        String extra = argument.split(":", 2)[1];

        String status = "ok";


        switch (needed) {
            case "PROTECTFD":
                FileDescriptor fdtoprotect = mFDList.pollFirst();
                status = protectFdNeedOkStatus(protectFileDescriptor(fdtoprotect));
                break;
            case "DNSSERVER":
            case "DNS6SERVER":
                mOpenVPNService.addDNS(extra);
                break;
            case "DNSDOMAIN":
                mOpenVPNService.addSearchDomain(extra);
                break;
            case "ROUTE": {
                String[] routeparts = extra.split(" ");

            /*
            buf_printf (&out, "%s %s %s dev %s", network, netmask, gateway, rgi->iface);
            else
            buf_printf (&out, "%s %s %s", network, netmask, gateway);
            */

                if (routeparts.length == 5) {
                    //if (BuildConfig.DEBUG)
                    //                assertEquals("dev", routeparts[3]);
                    mOpenVPNService.addRoute(routeparts[0], routeparts[1], routeparts[2], routeparts[4]);
                } else if (routeparts.length >= 3) {
                    mOpenVPNService.addRoute(routeparts[0], routeparts[1], routeparts[2], null);
                } else {
                    VpnStatus.logError("Unrecognized OpenVPN ROUTE request");
                }

                break;
            }
            case "ROUTE6": {
                String[] routeparts = extra.split(" ");
                mOpenVPNService.addRoutev6(routeparts[0], routeparts[1]);
                break;
            }
            case "IFCONFIG":
                String[] ifconfigparts = extra.split(" ");
                int mtu = Integer.parseInt(ifconfigparts[2]);
                mOpenVPNService.setLocalIP(ifconfigparts[0], ifconfigparts[1], mtu, ifconfigparts[3]);
                break;
            case "IFCONFIG6":
                String[] ifconfig6parts = extra.split(" ");
                mtu = Integer.parseInt(ifconfig6parts[1]);
                mOpenVPNService.setMtu(mtu);
                mOpenVPNService.setLocalIPv6(ifconfig6parts[0]);
                break;
            case "PERSIST_TUN_ACTION":
                // check if tun cfg stayed the same
                status = mOpenVPNService.getTunReopenStatus();
                break;
            case "OPENTUN":
                if (sendTunFD(needed, extra))
                    return;
                else
                    status = "cancel";
                // This not nice or anything but setFileDescriptors accepts only FilDescriptor class :(

                break;
            case "HTTPPROXY":
                String[] httpproxy = extra.split(" ");
                if (httpproxy.length == 2) {
                    mOpenVPNService.addHttpProxy(httpproxy[0], Integer.parseInt(httpproxy[1]));
                } else {
                    VpnStatus.logError("Unrecognized OpenVPN HTTPPROXY request");
                }
                break;
            default:
                Log.e(TAG, "Unknown OpenVPN needok command");
                return;
        }

        String cmd = String.format("needok '%s' %s\n", needed, status);
        managmentCommand(cmd);
    }


    /**
     * Sends the TUN descriptor and its management command as one atomic write.
     * LocalSocket attaches queued descriptors to the next write, so allowing
     * another management command between setFileDescriptorsForSend() and the
     * command write could attach the TUN descriptor to the wrong command.
     */
    private synchronized boolean sendCommandWithFd(String cmd, ParcelFileDescriptor pfd) {
        if (pfd == null)
            return false;

        LocalSocket socket = mSocket;
        boolean descriptorMayBeQueued = false;
        boolean failClosed = false;
        try {
            // Do not queue a one-shot descriptor once shutdown has been published.
            if (mShuttingDown)
                return false;
            if (socket == null) {
                VpnStatus.logError("Cannot hand off TUN descriptor without a management socket");
                failClosed = true;
                return false;
            }

            int fdint = pfd.getFd();
            Method setInt = FileDescriptor.class.getDeclaredMethod("setInt$", int.class);
            FileDescriptor fdToSend = new FileDescriptor();
            setInt.invoke(fdToSend, fdint);

            // Keep this monitor through the command write. managmentCommand()
            // is synchronized on the same instance and is reentrant here.
            descriptorMayBeQueued = true;
            socket.setFileDescriptorsForSend(new FileDescriptor[]{fdToSend});
            boolean sent = managmentCommand(cmd);
            if (!sent && !mShuttingDown) {
                // A failed write may have delivered some or all of the SCM_RIGHTS
                // payload. Continuing could associate that descriptor with a later
                // management command, so retire the entire session.
                VpnStatus.logError("TUN descriptor handoff was ambiguous; stopping the OpenVPN session");
                failClosed = true;
            }
            return sent;
        } catch (InvocationTargetException | NoSuchMethodException | IllegalAccessException |
                 RuntimeException exp) {
            VpnStatus.logException("Could not send fd over management socket", exp);
            failClosed = !mShuttingDown;
            return false;
        } finally {
            // Always clear the one-shot ancillary descriptor, including when the write fails.
            if (descriptorMayBeQueued && socket != null) {
                try {
                    socket.setFileDescriptorsForSend(null);
                } catch (RuntimeException cleanupError) {
                    VpnStatus.logException("Could not clear pending management fd", cleanupError);
                    // A stale queued descriptor could be attached to the next write.
                    failClosed = true;
                }
            }
            try {
                pfd.close();
            } catch (Exception closeError) {
                // A close failure of any ordinary exception type leaves the
                // local TUN handle's retirement uncertain. Do not keep using a
                // management stream after an ambiguous descriptor handoff.
                VpnStatus.logException("Could not close sent TUN descriptor", closeError);
                failClosed = true;
            }
            if (failClosed && !mShuttingDown)
                stopOpenVPN();
        }
    }
    private boolean sendTunFD(String needed, String extra) {
        if (!extra.equals("tun")) {
            // We only support tun
            VpnStatus.logError(String.format("Device type %s requested, but only tun is possible with the Android API, sorry!", extra));

            return false;
        }
        final ParcelFileDescriptor pfd;
        // Serialize the potentially interface-creating establish() call with
        // stopOpenVPN()'s shutdown publication. If stop wins this lock, no new
        // TUN interface is established for the retired management session.
        synchronized (mSocketLifecycleLock) {
            if (mShuttingDown)
                return false;
            pfd = mOpenVPNService.openTun();
        }

        // Shutdown may win immediately after establish() returns. In that case
        // sendCommandWithFd() observes mShuttingDown and closes this local PFD
        // without queuing or transmitting it.
        String cmd = String.format("needok '%s' %s\n", needed, "ok");
        return sendCommandWithFd(cmd, pfd);
    }

    private void processPWCommand(String argument) {
        //argument has the form 	Need 'Private Key' password
        // or  ">PASSWORD:Verification Failed: '%s' ['%s']"
        String needed;


        try {
            // Ignore Auth token message, already managed by openvpn itself
            if (argument.startsWith("Auth-Token:")) {
                return;
            }

            int p1 = argument.indexOf('\'');
            int p2 = argument.indexOf('\'', p1 + 1);
            needed = argument.substring(p1 + 1, p2);
            if (argument.startsWith("Verification Failed")) {
                proccessPWFailed(needed, argument.substring(p2 + 1));
                return;
            }
        } catch (StringIndexOutOfBoundsException sioob) {
            VpnStatus.logError("Could not parse OpenVPN management password request");
            return;
        }

        String pw = null;
        String username = null;

        switch (needed) {
            case "Private Key":
                pw = mProfile.getPasswordPrivateKey();
                break;
            case "Auth":
                pw = mProfile.getPasswordAuth();
                username = mProfile.mUsername;

                break;
            case "HTTP Proxy":
                if (mCurrentProxyConnection != null) {
                    pw = mCurrentProxyConnection.mProxyAuthPassword;
                    username = mCurrentProxyConnection.mProxyAuthUser;
                }
                break;
        }
        if (pw != null) {
            if (username !=null) {
                String usercmd = String.format("username '%s' %s\n",
                        needed, VpnProfile.openVpnEscape(username));
                managmentCommand(usercmd);
            }
            String cmd = String.format("password '%s' %s\n", needed, VpnProfile.openVpnEscape(pw));
            managmentCommand(cmd);
        } else {
            mOpenVPNService.requestInputFromUser(R.string.password, needed);
            VpnStatus.logError(String.format("Openvpn requires Authentication type '%s' but no password/key information available", needed));
        }

    }

    private void proccessPWFailed(String needed, String args) {
        VpnStatus.updateStateString("AUTH_FAILED", needed + args, R.string.state_auth_failed, ConnectionStatus.LEVEL_AUTH_FAILED);
    }

    @Override
    public void networkChange(boolean samenetwork) {
        if (mWaitingForRelease)
            releaseHold();
        else if (samenetwork)
            managmentCommand("network-change samenetwork\n");
        else
            managmentCommand("network-change\n");
    }

    @Override
    public void setPauseCallback(PausedStateCallback callback) {
        mPauseCallback = callback;
    }

    @Override
    public void sendCRResponse(String response) {
        managmentCommand("cr-response "  + response + "\n");
    }

    @Override
    public void sendAccMessage(AccMessage accMessage)
    {
        byte[] rawMessage = accMessage.getMessage();
        boolean needBase64 = false;

        /* check if the message has characters that require base64 */
        for (byte b:rawMessage)
        {
            if (b < 32 || b > 126) {
                needBase64 = true;
                break;
            }
        }

        int fragmentLength = maxAccMessageSize;

        if (needBase64)
        {
            /* include base64 overhead */
            fragmentLength = maxAccMessageSize * 8 /6;
        }

        for (int i = 0; i < rawMessage.length; i += fragmentLength)
        {
            byte[] msg_slice = Arrays.copyOfRange(rawMessage, i, Math.min(i + fragmentLength, rawMessage.length));


            String msgpart;
            String flags = "";
            if (needBase64) {
                msgpart = Base64.getEncoder().encodeToString(msg_slice);
                flags = "6";
            }
            else {
                msgpart = new String(msg_slice);
                flags = "A";
            }

            String cmd = String.format(Locale.US, "acc-msg\n%s\n%s\n%s\nEND\n", accMessage.getProtocol(), flags, msgpart);
            managmentCommand(cmd);
        }
    }

    public void signalusr1() {
        mResumeHandler.removeCallbacks(mResumeHoldRunnable);
        if (!mWaitingForRelease)
            managmentCommand("signal SIGUSR1\n");
        else
            // If signalusr1 is called update the state string
            // if there is another for stopping
            VpnStatus.updateStatePause(lastPauseReason);
    }

    public void reconnect() {
        signalusr1();
        releaseHold();
    }

    private void processSignCommand(String argument) {

        String[] arguments = argument.split(",");

        // NC9t8IkYrjAQcCzc85zN0H5TvwfAUDwYkR4j2ga6fGw=,RSA_PKCS1_PSS_PADDING,hashalg=SHA256,saltlen=digest


        SignaturePadding padding = SignaturePadding.NO_PADDING;
        String saltlen="";
        String hashalg="";
        boolean needsDigest = false;

        for (int i=1;i < arguments.length;i++) {
            String arg = arguments[i];
            if(arg.equals("RSA_PKCS1_PADDING"))
                padding = SignaturePadding.RSA_PKCS1_PADDING;
            else if (arg.equals("RSA_PKCS1_PSS_PADDING"))
                padding = SignaturePadding.RSA_PKCS1_PSS_PADDING;
            else if (arg.startsWith("saltlen="))
                saltlen= arg.substring(8);
            else if (arg.startsWith("hashalg="))
                hashalg = arg.substring(8);
            else if (arg.equals("data=message"))
                needsDigest = true;
        }

        String signed_string = mProfile.getSignedData(mOpenVPNService, arguments[0], padding, saltlen, hashalg, needsDigest);

        if (signed_string == null) {
            managmentCommand("pk-sig\n");
            managmentCommand("\nEND\n");
            stopOpenVPN();
            return;
        }
        managmentCommand("pk-sig\n");
        managmentCommand(signed_string);
        managmentCommand("\nEND\n");
    }


    @Override
    public void pause(pauseReason reason) {
        lastPauseReason = reason;
        signalusr1();
    }

    @Override
    public void resume() {
        releaseHold();
        /* Reset the reason why we are disconnected */
        lastPauseReason = pauseReason.noNetwork;
    }

    @Override
    public boolean stopVPN(boolean replaceConnection) {
        return stopOpenVPN();
    }

}
