/*
 * Copyright (c) 2012-2016 Arne Schwabe
 * Distributed under the GNU GPL v2 with additional terms. For full terms see the file doc/LICENSE.txt
 */

package de.blinkt.openvpn.core;

import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.HandlerThread;
import android.os.Message;
import android.util.Log;

import androidx.annotation.StringRes;

import java.io.File;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.LinkedList;
import java.util.ListIterator;
import java.util.Locale;
import java.util.Vector;

import de.blinkt.openvpn.R;
import vn.unlimit.routing.SessionEventIdentity;

public class VpnStatus {
    // Protects status snapshots and mutable collections only. Listener code must
    // never execute while this lock is held.
    private static final Object STATUS_LOCK = new Object();
    // Serializes session replacement with event admission and listener dispatch.
    private static final Object SESSION_PUBLICATION_LOCK = new Object();
    private static final OpenVpnSessionStatusGate<Boolean> SESSION_STATUS_GATE = new OpenVpnSessionStatusGate<>();
    private static boolean hasManagedSession = false;
    private static final LinkedList<LogItem> logbuffer;

    private static final Vector<LogListener> logListener;
    private static final Vector<StateListener> stateListener;
    private static final Vector<ByteCountListener> byteCountListener;
    private static final Vector<ProfileNotifyListener> profileListener;

    private static String mLaststatemsg = "";

    private static String mLaststate = "NOPROCESS";

    private static int mLastStateresid = R.string.state_noprocess;

    private static Intent mLastIntent = null;
    private static SessionEventIdentity mLastSessionIdentity = null;

    private static HandlerThread mHandlerThread;

    private static String mLastConnectedVPNUUID;
    static boolean readFileLog =false;
    final static java.lang.Object readFileLock = new Object();


    public static TrafficHistory trafficHistory;


    public static void logException(LogLevel ll, String context, Throwable e) {
        StringWriter sw = new StringWriter();
        e.printStackTrace(new PrintWriter(sw));
        LogItem li;
        if (context != null) {
            li = new LogItem(ll, R.string.unhandled_exception_context, e.getMessage(), sw.toString(), context);
        } else {
            li = new LogItem(ll, R.string.unhandled_exception, e.getMessage(), sw.toString());
        }
        newLogItem(li);
    }

    public static void logException(Throwable e) {
        logException(LogLevel.ERROR, null, e);
    }

    public static void logException(String context, Throwable e) {
        logException(LogLevel.ERROR, context, e);
    }

    static final int MAXLOGENTRIES = 1000;

    public static boolean isVPNActive() {
        return mLastLevel != ConnectionStatus.LEVEL_AUTH_FAILED && !(mLastLevel == ConnectionStatus.LEVEL_NOTCONNECTED);
    }

    public static String getLastCleanLogMessage(Context c) {
        return getLastCleanLogMessage(c, false);
    }

    public static String getLastCleanLogMessage(Context c, boolean shortversion) {
        String message = mLaststatemsg;
        switch (mLastLevel) {
            case LEVEL_CONNECTED:
                if (shortversion)
                    return c.getString(R.string.state_connected);

                String[] parts = mLaststatemsg.split(",");
                /*
                   (a) the integer unix date/time,
                   (b) the state name,
                   0 (c) optional descriptive string (used mostly on RECONNECTING
                    and EXITING to show the reason for the disconnect),

                    1 (d) optional TUN/TAP local IPv4 address
                   2 (e) optional address of remote server,
                   3 (f) optional port of remote server,
                   4 (g) optional local address,
                   5 (h) optional local port, and
                   6 (i) optional TUN/TAP local IPv6 address.
*/
                // Return only the assigned IP addresses in the UI
                if (parts.length >= 7)
                    message = String.format(Locale.US, "%s %s", parts[1], parts[6]);
                break;
        }

        while (message.endsWith(","))
            message = message.substring(0, message.length() - 1);

        String status = mLaststate;
        if (status.equals("NOPROCESS"))
            return message;

        if (mLastStateresid == R.string.state_waitconnectretry) {
            return c.getString(R.string.state_waitconnectretry, mLaststatemsg);
        }

        String prefix = c.getString(mLastStateresid);
        if (mLastStateresid == R.string.unknown_state)
            message = status + message;
        if (message.length() > 0)
            prefix += ": ";

        return prefix + message;

    }

    public static void initLogCache(File cacheDir) {
        mHandlerThread = new HandlerThread("LogFileWriter", Thread.MIN_PRIORITY);
        mHandlerThread.start();
        mLogFileHandler = new LogFileHandler(mHandlerThread.getLooper());


        Message m = mLogFileHandler.obtainMessage(LogFileHandler.LOG_INIT, cacheDir);
        mLogFileHandler.sendMessage(m);

    }

    public static void flushLog() {
        if (mLogFileHandler!=null)
            mLogFileHandler.sendEmptyMessage(LogFileHandler.FLUSH_TO_DISK);
    }

    public static void setConnectedVPNProfile(String uuid) {
        StateListener[] listeners;
        synchronized (STATUS_LOCK) {
            mLastConnectedVPNUUID = uuid;
            listeners = stateListener.toArray(new StateListener[0]);
        }
        for (StateListener listener : listeners) listener.setConnectedVPN(uuid);
    }


    public static String getLastConnectedVPNProfile()
    {
        return mLastConnectedVPNUUID;
    }

    public static void setTrafficHistory(TrafficHistory trafficHistory) {
        VpnStatus.trafficHistory = trafficHistory;
    }

    public enum LogLevel {
        INFO(2),
        ERROR(-2),
        WARNING(1),
        VERBOSE(3),
        DEBUG(4);

        protected int mValue;

        LogLevel(int value) {
            mValue = value;
        }

        public int getInt() {
            return mValue;
        }

        public static LogLevel getEnumByValue(int value) {
            switch (value) {
                case 2:
                    return INFO;
                case -2:
                    return ERROR;
                case 1:
                    return WARNING;
                case 3:
                    return VERBOSE;
                case 4:
                    return DEBUG;

                default:
                    return null;
            }
        }
    }

    // keytool -printcert -jarfile de.blinkt.openvpn_85.apk
    static final byte[] officalkey = {-58, -42, -44, -106, 90, -88, -87, -88, -52, -124, 84, 117, 66, 79, -112, -111, -46, 86, -37, 109};
    static final byte[] officaldebugkey = {-99, -69, 45, 71, 114, -116, 82, 66, -99, -122, 50, -70, -56, -111, 98, -35, -65, 105, 82, 43};
    static final byte[] amazonkey = {-116, -115, -118, -89, -116, -112, 120, 55, 79, -8, -119, -23, 106, -114, -85, -56, -4, 105, 26, -57};
    static final byte[] fdroidkey = {-92, 111, -42, -46, 123, -96, -60, 79, -27, -31, 49, 103, 11, -54, -68, -27, 17, 2, 121, 104};
    static final byte[] officialO2Key = {-50, -119, -11, 121, 121, 122, -115, 84, 90, -122, 27, -117, -14, 60, 54, 127, 41, -45, 27, 55, -14, 90, 31, 72, -26, -85, -85, 67, 35, 54, 100, 42};


    private static ConnectionStatus mLastLevel = ConnectionStatus.LEVEL_NOTCONNECTED;

    private static LogFileHandler mLogFileHandler;

    static {
        logbuffer = new LinkedList<>();
        logListener = new Vector<>();
        stateListener = new Vector<>();
        byteCountListener = new Vector<>();
        trafficHistory = new TrafficHistory();
        profileListener = new Vector<>();

        logInformation();

    }


    public interface LogListener {
        void newLog(LogItem logItem);
    }

    public interface StateListener {
        void updateState(String state, String logmessage, int localizedResId, ConnectionStatus level, Intent Intent);
        void setConnectedVPN(String uuid);
    }

    /** State listener that receives the immutable identity captured by the publishing session. */
    public interface IdentityStateListener extends StateListener {
        void updateState(String state, String logmessage, int localizedResId,
                         ConnectionStatus level, Intent intent, SessionEventIdentity identity);
    }

    public interface ProfileNotifyListener {
        void notifyProfileVersionChanged(String uuid, int version, boolean changedInThisProcess);
    }

    public interface ByteCountListener {
        void updateByteCount(long in, long out, long diffIn, long diffOut);
    }

    /** Byte-count listener that receives the immutable identity of its producing session. */
    public interface IdentityByteCountListener extends ByteCountListener {
        void updateByteCount(long in, long out, long diffIn, long diffOut,
                             SessionEventIdentity identity);

        @Override
        default void updateByteCount(long in, long out, long diffIn, long diffOut) {
            updateByteCount(in, out, diffIn, diffOut, null);
        }
    }

    public static void logMessage(LogLevel level, String prefix, String message) {
        newLogItem(new LogItem(level, prefix + message));
    }

    public static void clearLog() {
        synchronized (STATUS_LOCK) { logbuffer.clear(); }
        logInformation();
        if (mLogFileHandler != null)
            mLogFileHandler.sendEmptyMessage(LogFileHandler.TRIM_LOG_FILE);
    }

    private static void logInformation() {
        String nativeAPI;
        try {
            nativeAPI = NativeUtils.getNativeAPI();
        } catch (UnsatisfiedLinkError|NoClassDefFoundError ignore) {
            nativeAPI = "error";
        }

        logInfo(R.string.mobile_info, Build.MODEL, Build.BOARD, Build.BRAND, Build.VERSION.SDK_INT,
                nativeAPI, Build.VERSION.RELEASE, Build.ID, Build.FINGERPRINT, "", "");
    }

    public static void addLogListener(LogListener ll) {
        synchronized (STATUS_LOCK) { if (!logListener.contains(ll)) logListener.add(ll); }
    }

    public static void removeLogListener(LogListener ll) {
        synchronized (STATUS_LOCK) { logListener.remove(ll); }
    }

    public static void addByteCountListener(ByteCountListener bcl) {
        synchronized (SESSION_PUBLICATION_LOCK) {
            TrafficHistory.LastDiff diff;
            SessionEventIdentity identity;
            synchronized (STATUS_LOCK) {
                diff = trafficHistory.getLastDiff(null);
                identity = mLastSessionIdentity;
                if (!byteCountListener.contains(bcl)) byteCountListener.add(bcl);
            }
            // Initial callback is outside STATUS_LOCK but serialized with session
            // replacement. An identity-aware listener never receives a retired
            // session's last traffic snapshot.
            if (bcl instanceof IdentityByteCountListener) {
                if (identity != null && SESSION_STATUS_GATE.isCurrent(identity)) {
                    ((IdentityByteCountListener) bcl).updateByteCount(
                            diff.getIn(), diff.getOut(), diff.getDiffIn(), diff.getDiffOut(), identity);
                }
            } else if (!hasManagedSession ||
                    (identity != null && SESSION_STATUS_GATE.isCurrent(identity))) {
                bcl.updateByteCount(diff.getIn(), diff.getOut(), diff.getDiffIn(), diff.getDiffOut());
            }
        }
    }

    public static void removeByteCountListener(ByteCountListener bcl) {
        synchronized (STATUS_LOCK) { byteCountListener.remove(bcl); }
    }

    public static void addStateListener(StateListener sl) {
        synchronized (SESSION_PUBLICATION_LOCK) {
            String state, message;
            int resourceId;
            ConnectionStatus level;
            Intent intent;
            SessionEventIdentity identity;
            synchronized (STATUS_LOCK) {
                if (stateListener.contains(sl)) return;
                stateListener.add(sl);
                state = mLaststate;
                message = mLaststatemsg;
                resourceId = mLastStateresid;
                level = mLastLevel;
                intent = mLastIntent;
                identity = mLastSessionIdentity;
            }
            dispatchState(new StateListener[]{sl}, state, message, resourceId, level, intent, identity);
        }
    }

    public static void addProfileStateListener(ProfileNotifyListener pl) {
        synchronized (STATUS_LOCK) { if (!profileListener.contains(pl)) profileListener.add(pl); }
    }

    public static void removeProfileStateListener(ProfileNotifyListener pl) {
        synchronized (STATUS_LOCK) { profileListener.remove(pl); }
    }

    private static int getLocalizedState(String state) {
        return switch (state) {
            case "CONNECTING" -> R.string.state_connecting;
            case "WAIT" -> R.string.state_wait;
            case "AUTH" -> R.string.state_auth;
            case "GET_CONFIG" -> R.string.state_get_config;
            case "ASSIGN_IP" -> R.string.state_assign_ip;
            case "ADD_ROUTES" -> R.string.state_add_routes;
            case "CONNECTED" -> R.string.state_connected;
            case "DISCONNECTED" -> R.string.state_disconnected;
            case "RECONNECTING" -> R.string.state_reconnecting;
            case "EXITING" -> R.string.state_exiting;
            case "RESOLVE" -> R.string.state_resolve;
            case "TCP_CONNECT" -> R.string.state_tcp_connect;
            case "AUTH_PENDING" -> R.string.state_auth_pending;
            default -> R.string.unknown_state;
        };

    }

    public static void updateStatePause(OpenVPNManagement.pauseReason pauseReason) {
        updateStatePause(pauseReason, null);
    }

    public static void updateStatePause(OpenVPNManagement.pauseReason pauseReason,
                                        SessionEventIdentity identity) {
        switch (pauseReason) {
            case noNetwork:
                VpnStatus.updateStateString("NONETWORK", "", R.string.state_nonetwork, ConnectionStatus.LEVEL_NONETWORK, identity);
                break;
            case screenOff:
                VpnStatus.updateStateString("SCREENOFF", "", R.string.state_screenoff, ConnectionStatus.LEVEL_VPNPAUSED, identity);
                break;
            case userPause:
                VpnStatus.updateStateString("USERPAUSE", "", R.string.state_userpause, ConnectionStatus.LEVEL_VPNPAUSED, identity);
                break;
        }
    }

    private static ConnectionStatus getLevel(String state) {
        String[] noreplyet = {"CONNECTING", "WAIT", "RECONNECTING", "RESOLVE", "TCP_CONNECT"};
        String[] reply = {"AUTH", "GET_CONFIG", "ASSIGN_IP", "ADD_ROUTES", "AUTH_PENDING"};
        String[] connected = {"CONNECTED"};
        String[] notconnected = {"DISCONNECTED", "EXITING"};

        for (String x : noreplyet)
            if (state.equals(x))
                return ConnectionStatus.LEVEL_CONNECTING_NO_SERVER_REPLY_YET;

        for (String x : reply)
            if (state.equals(x))
                return ConnectionStatus.LEVEL_CONNECTING_SERVER_REPLIED;

        for (String x : connected)
            if (state.equals(x))
                return ConnectionStatus.LEVEL_CONNECTED;

        for (String x : notconnected)
            if (state.equals(x))
                return ConnectionStatus.LEVEL_NOTCONNECTED;

        return ConnectionStatus.UNKNOWN_LEVEL;

    }


    public static void removeStateListener(StateListener sl) {
        synchronized (STATUS_LOCK) { stateListener.remove(sl); }
    }

    public static LogItem[] getlogbuffer() {
        synchronized (STATUS_LOCK) {
            return logbuffer.toArray(new LogItem[logbuffer.size()]);
        }
    }

    public static void updateStateString(String state, String msg, SessionEventIdentity identity) {
        // Preserve the upstream state-to-resource/level mapping while attaching
        // the identity captured by the management thread that parsed this event.
        int rid = getLocalizedState(state);
        ConnectionStatus level = getLevel(state);
        updateStateString(state, msg, rid, level, null, identity);
    }

    static void updateStateString(String state, String msg) {
        // We want to skip announcing that we are trying to get the configuration since
        // this is just polling until the user input has finished.be
        int rid = getLocalizedState(state);
        ConnectionStatus level = getLevel(state);
        updateStateString(state, msg, rid, level);
    }

    public static void updateStateString(String state, String msg, int resid, ConnectionStatus level)
    {
        updateStateString(state, msg, resid, level, (Intent) null);
    }

    public static void updateStateString(String state, String msg, int resid, ConnectionStatus level, Intent intent) {
        updateStateString(state, msg, resid, level, intent, null);
    }

    public static void updateStateString(String state, String msg, int resid,
                                         ConnectionStatus level, SessionEventIdentity identity) {
        updateStateString(state, msg, resid, level, null, identity);
    }

    public static boolean beginSession(SessionEventIdentity identity) {
        if (identity == null || !"openvpn".equals(identity.getEngineKey())) return false;
        synchronized (SESSION_PUBLICATION_LOCK) {
            if (!SESSION_STATUS_GATE.activate(identity, Boolean.TRUE)) return false;
            hasManagedSession = true;
            StateListener[] listeners;
            synchronized (STATUS_LOCK) {
                mLastSessionIdentity = identity;
                mLaststate = "NOPROCESS";
                mLaststatemsg = "";
                mLastStateresid = R.string.state_noprocess;
                mLastLevel = ConnectionStatus.LEVEL_NOTCONNECTED;
                mLastIntent = null;
                listeners = stateListener.toArray(new StateListener[0]);
            }
            dispatchState(listeners, "NOPROCESS", "", R.string.state_noprocess,
                    ConnectionStatus.LEVEL_NOTCONNECTED, null, identity);
        }
        return true;
    }

    public static boolean endSession(SessionEventIdentity identity) {
        synchronized (SESSION_PUBLICATION_LOCK) {
            StateListener[] listeners;
            synchronized (STATUS_LOCK) {
                if (!SESSION_STATUS_GATE.retire(identity)) return false;
                mLastSessionIdentity = null;
                mLaststate = "NOPROCESS";
                mLaststatemsg = "";
                mLastStateresid = R.string.state_noprocess;
                mLastLevel = ConnectionStatus.LEVEL_NOTCONNECTED;
                mLastIntent = null;
                listeners = stateListener.toArray(new StateListener[0]);
            }
            dispatchState(listeners, "NOPROCESS", "", R.string.state_noprocess,
                    ConnectionStatus.LEVEL_NOTCONNECTED, null, null);
            return true;
        }
    }

    public static SessionEventIdentity currentSessionIdentity() {
        synchronized (SESSION_PUBLICATION_LOCK) { return SESSION_STATUS_GATE.currentIdentity(); }
    }

    public static boolean isCurrentSession(SessionEventIdentity identity) {
        synchronized (SESSION_PUBLICATION_LOCK) {
            return SESSION_STATUS_GATE.isCurrent(identity);
        }
    }

    private static void dispatchState(StateListener[] listeners, String state, String message,
                                      int resourceId, ConnectionStatus level, Intent intent,
                                      SessionEventIdentity identity) {
        for (StateListener listener : listeners) {
            if (listener instanceof IdentityStateListener) {
                ((IdentityStateListener) listener).updateState(
                        state, message, resourceId, level, intent, identity);
            } else {
                listener.updateState(state, message, resourceId, level, intent);
            }
        }
    }

    public static void updateStateString(String state, String msg, int resid, ConnectionStatus level,
                                         Intent intent, SessionEventIdentity identity) {
        synchronized (SESSION_PUBLICATION_LOCK) {
            StateListener[] listeners;
            boolean ignored;
            synchronized (STATUS_LOCK) {
                SessionEventIdentity activeIdentity = SESSION_STATUS_GATE.currentIdentity();
                if (activeIdentity != null && !activeIdentity.equals(identity)) return;
                if (activeIdentity == null && (identity != null || hasManagedSession)) return;
                if (mLastLevel == ConnectionStatus.LEVEL_WAITING_FOR_USER_INPUT && state.equals("GET_CONFIG")) return;
                ignored = mLastLevel == ConnectionStatus.LEVEL_CONNECTED &&
                        (state.equals("WAIT") || state.equals("AUTH"));
                if (ignored) {
                    listeners = new StateListener[0];
                } else {
                    if (identity != null && !SESSION_STATUS_GATE.publish(identity, Boolean.TRUE)) return;
                    mLaststate = state;
                    mLaststatemsg = msg;
                    mLastStateresid = resid;
                    mLastLevel = level;
                    mLastIntent = intent;
                    mLastSessionIdentity = identity;
                    listeners = stateListener.toArray(new StateListener[0]);
                }
            }
            if (ignored) {
                newLogItem(new LogItem((LogLevel.DEBUG), String.format(
                        "Ignoring OpenVPN Status in CONNECTED state (%s->%s): %s", state, level.toString(), msg)));
                return;
            }
            dispatchState(listeners, state, msg, resid, level, intent, identity);
        }
    }

    public static void logInfo(String message) {
        newLogItem(new LogItem(LogLevel.INFO, message));
    }

    public static void logDebug(String message) {
        newLogItem(new LogItem(LogLevel.DEBUG, message));
    }

    public static void logInfo(@StringRes int resourceId, Object... args) {
        newLogItem(new LogItem(LogLevel.INFO, resourceId, args));
    }

    public static void logDebug(@StringRes int resourceId, Object... args) {
        newLogItem(new LogItem(LogLevel.DEBUG, resourceId, args));
    }

    static void newLogItem(LogItem logItem) {
        newLogItem(logItem, false, false);
    }

    public static void newLogItemIfUnique(LogItem li) {
        newLogItem(li, false, true);
    }

    public static void newLogItem(LogItem logItem, boolean cachedLine)
    {
        newLogItem(logItem, cachedLine, false);
    }

    static void newLogItem(LogItem logItem, boolean cachedLine, boolean enforceUnique) {
        // v1.0.88 — optional logcat mirror for the OpenVPN core.
        //
        // The core's own log only ever reached the in-app log window, so a
        // connection that dies 30 s after it is established left nothing behind
        // but "OpenVPN process exited" — no AUTH/TLS/ping-restart reason, which
        // is exactly the information needed to tell a server-side drop from a
        // local teardown.
        //
        // `Log.isLoggable` keeps this free in production: it is silent unless
        // someone opts in with
        //     adb shell setprop log.tag.OpenVPNCore DEBUG
        // so nothing is added to the normal log volume.
        if (Log.isLoggable("OpenVPNCore", Log.DEBUG)) {
            String line;
            try {
                line = logItem.getString(null);
            } catch (Exception e) {
                line = "<unrenderable log item>";
            }
            Log.d("OpenVPNCore", String.valueOf(logItem.getLogLevel()) + " " + line);
        }
        LogListener[] listeners;
        synchronized (STATUS_LOCK) {
            if (cachedLine) {
                logbuffer.addFirst(logItem);
            } else {
                insertLogItemByLogTime(logItem, enforceUnique);
                if (mLogFileHandler != null) {
                    Message m = mLogFileHandler.obtainMessage(LogFileHandler.LOG_MESSAGE, logItem);
                    mLogFileHandler.sendMessage(m);
                }
            }
            if (logbuffer.size() > MAXLOGENTRIES + MAXLOGENTRIES / 2) {
                while (logbuffer.size() > MAXLOGENTRIES) logbuffer.removeFirst();
                if (mLogFileHandler != null)
                    mLogFileHandler.sendMessage(mLogFileHandler.obtainMessage(LogFileHandler.TRIM_LOG_FILE));
            }
            listeners = logListener.toArray(new LogListener[0]);
        }
        // Listener callbacks may enter service code: always invoke after unlocking.
        for (LogListener listener : listeners) listener.newLog(logItem);
    }

    private static void insertLogItemByLogTime(LogItem logItem, boolean enforceUnique) {
        /* Shortcut for the shortcut that it should be added at the
         * end to avoid traversing the list
         */
        if (!logbuffer.isEmpty() && logbuffer.getLast().getLogtime() <= logItem.getLogtime())
        {
            logbuffer.addLast(logItem);
            return;
        }

        ListIterator<LogItem> itr = logbuffer.listIterator();
        long newItemLogTime = logItem.getLogtime();
        while(itr.hasNext()) {
            LogItem laterLogItem = itr.next();
            if (enforceUnique && laterLogItem.equals(logItem))
                /* Identical object found, ignore new item */
                return;

            if (laterLogItem.getLogtime() > newItemLogTime) {
                itr.previous();
                itr.add(logItem);
                return;
            }
        }
        /* no hasNext, add at the end */
        itr.add(logItem);
    }


    public static void logError(String msg) {
        newLogItem(new LogItem(LogLevel.ERROR, msg));

    }

    public static void logWarning(@StringRes int resourceId, Object... args) {
        newLogItem(new LogItem(LogLevel.WARNING, resourceId, args));
    }

    public static void logWarning(String msg) {
        newLogItem(new LogItem(LogLevel.WARNING, msg));
    }


    public static void logError(@StringRes int resourceId) {
        newLogItem(new LogItem(LogLevel.ERROR, resourceId));
    }

    public static void logError(@StringRes int resourceId, Object... args) {
        newLogItem(new LogItem(LogLevel.ERROR, resourceId, args));
    }

    public static void logMessageOpenVPN(LogLevel level, int ovpnlevel, String message) {
        /* Check for the weak md whe we have a message from OpenVPN */
        newLogItem(new LogItem(level, ovpnlevel, message));
    }


    public static void addExtraHints(String msg) {
        if ((msg.endsWith("md too weak") && msg.startsWith("OpenSSL: error")) || msg.contains("error:140AB18E")
                || msg.contains("SSL_CA_MD_TOO_WEAK") || (msg.contains("ca md too weak")))
            logError("OpenSSL reported a certificate with a weak hash, please see the in app FAQ about weak hashes.");
        if ((msg.contains("digital envelope routines::unsupported")))
            logError("The encryption method of your private keys/pkcs12 might be outdated and you probably need to enable " +
                    "the OpenSSL legacy provider to be able to use this profile.");
    }

    public static void updateByteCount(long in, long out) {
        synchronized (SESSION_PUBLICATION_LOCK) {
            if (SESSION_STATUS_GATE.currentIdentity() != null || hasManagedSession) return;
            publishByteCountLocked(in, out, null);
        }
    }

    /** Publish counters only for the exact active management session. */
    public static void updateByteCount(long in, long out, SessionEventIdentity identity) {
        synchronized (SESSION_PUBLICATION_LOCK) {
            if (!SESSION_STATUS_GATE.isCurrent(identity)) return;
            publishByteCountLocked(in, out, identity);
        }
    }

    private static void publishByteCountLocked(long in, long out, SessionEventIdentity identity) {
        TrafficHistory.LastDiff diff;
        ByteCountListener[] listeners;
        synchronized (STATUS_LOCK) {
            diff = trafficHistory.add(in, out);
            listeners = byteCountListener.toArray(new ByteCountListener[0]);
        }
        for (ByteCountListener listener : listeners) {
            if (listener instanceof IdentityByteCountListener) {
                ((IdentityByteCountListener) listener).updateByteCount(
                        in, out, diff.getDiffIn(), diff.getDiffOut(), identity);
            } else {
                listener.updateByteCount(in, out, diff.getDiffIn(), diff.getDiffOut());
            }
        }
    }

    public static void notifyProfileVersionChanged(String uuid, int version, boolean changedInThisProcess)
    {
        ProfileNotifyListener[] listeners;
        synchronized (STATUS_LOCK) {
            listeners = profileListener.toArray(new ProfileNotifyListener[0]);
        }
        for (ProfileNotifyListener listener : listeners)
            listener.notifyProfileVersionChanged(uuid, version, changedInThisProcess);
    }

}
