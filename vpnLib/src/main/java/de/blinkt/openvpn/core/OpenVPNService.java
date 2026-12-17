/*
 * Copyright (c) 2012-2016 Arne Schwabe
 * Distributed under the GNU GPL v2 with additional terms. For full terms see the file doc/LICENSE.txt
 */

package de.blinkt.openvpn.core;

import androidx.core.app.NotificationCompat;

import android.media.RingtoneManager;

import static android.content.Intent.FLAG_ACTIVITY_NEW_TASK;
import static de.blinkt.openvpn.VpnProfile.EXTRA_PROFILEUUID;
import static de.blinkt.openvpn.VpnProfile.EXTRA_PROFILE_VERSION;
import static de.blinkt.openvpn.core.ConnectionStatus.LEVEL_CONNECTED;
import static de.blinkt.openvpn.core.ConnectionStatus.LEVEL_WAITING_FOR_USER_INPUT;
import static de.blinkt.openvpn.core.NetworkSpace.IpAddress;

import android.Manifest.permission;
import android.annotation.TargetApi;
import android.app.Activity;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.UiModeManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ShortcutManager;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.ProxyInfo;
import android.net.Uri;
import android.net.VpnService;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Handler.Callback;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.service.notification.StatusBarNotification;
import android.system.OsConstants;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;

import androidx.annotation.NonNull;
import androidx.annotation.RequiresApi;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.UnknownHostException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Vector;
import java.util.concurrent.ExecutionException;

import de.blinkt.openvpn.LaunchVPN;
import de.blinkt.openvpn.R;
import de.blinkt.openvpn.VpnProfile;
import de.blinkt.openvpn.api.ExternalAppDatabase;
import de.blinkt.openvpn.core.VpnStatus.ByteCountListener;
import de.blinkt.openvpn.core.VpnStatus.StateListener;
import de.blinkt.openvpn.utils.TotalTraffic;
import vn.unlimit.routing.IpCidr;
import vn.unlimit.routing.RoutePlanner;

public class OpenVPNService extends VpnService implements StateListener, Callback, ByteCountListener, IOpenVPNServiceInternal {
    public static final String START_SERVICE = "de.blinkt.openvpn.START_SERVICE";
    public static final String START_SERVICE_STICKY = "de.blinkt.openvpn.START_SERVICE_STICKY";
    public static final String ALWAYS_SHOW_NOTIFICATION = "de.blinkt.openvpn.NOTIFICATION_ALWAYS_VISIBLE";

    public static final String EXTRA_DO_NOT_REPLACE_RUNNING_VPN = "de.blinkt.openvpn.DO_NOT_REPLACE_RUNNING_VPN";

    public static final String EXTRA_START_REASON = "de.blinkt.openvpn.startReason";

    public static final String DISCONNECT_VPN = "de.blinkt.openvpn.DISCONNECT_VPN";
    public static final String NOTIFICATION_CHANNEL_BG_ID = "openvpn_bg";
    public static final String NOTIFICATION_CHANNEL_NEWSTATUS_ID = "openvpn_newstat";
    public static final String NOTIFICATION_CHANNEL_USERREQ_ID = "openvpn_userreq";
    public static final String NOTIFICATION_CHANNEL_ERROR_ID = "openvpn_error";

    public static final String VPNSERVICE_TUN = "vpnservice-tun";
    public final static String ORBOT_PACKAGE_NAME = "org.torproject.android";
    public static final String EXTRA_CHALLENGE_TXT = "de.blinkt.openvpn.core.CR_TEXT_CHALLENGE";
    public static final String EXTRA_CHALLENGE_OPENURL = "de.blinkt.openvpn.core.OPENURL_CHALLENGE";
    private static final String PAUSE_VPN = "de.blinkt.openvpn.PAUSE_VPN";
    private static final String RESUME_VPN = "de.blinkt.openvpn.RESUME_VPN";
    public static boolean mDisplaySpeed = true;
    public static boolean mShowDisconnectNotifications = false;

    /**
     * Optional CIDR destinations that should bypass the OpenVPN tunnel.
     * The app replaces this immutable snapshot immediately before launching
     * its VPN Gate profile. An empty snapshot preserves upstream behaviour.
     */
    private static volatile List<String> splitRoutingBypassCidrs = Collections.emptyList();

    public static void setSplitRoutingBypassCidrs(Collection<String> cidrs) {
        if (cidrs == null || cidrs.isEmpty()) {
            splitRoutingBypassCidrs = Collections.emptyList();
            return;
        }
        List<String> snapshot = new ArrayList<>();
        for (String cidr : cidrs) {
            if (cidr == null || cidr.trim().isEmpty()) continue;
            snapshot.add(cidr.trim());
            if (snapshot.size() > 4096) {
                VpnStatus.logWarning("Split routing ignored: more than 4096 bypass CIDRs");
                splitRoutingBypassCidrs = Collections.emptyList();
                return;
            }
        }
        splitRoutingBypassCidrs = Collections.unmodifiableList(snapshot);
    }

    public static void cancelDisconnectNotifications(Context context) {
        NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(NOTIFICATION_CHANNEL_ERROR_ID.hashCode());
    }
    private static final int PRIORITY_MIN = -2;
    private static final int PRIORITY_DEFAULT = 0;
    private static final int PRIORITY_MAX = 2;
    private static boolean mNotificationAlwaysVisible = false;
    private static Class<? extends Activity> mNotificationActivityClass;


    static class TunConfig {
        private final Vector<String> mDnslist = new Vector<>();
        private final NetworkSpace mRoutes = new NetworkSpace();
        private final NetworkSpace mRoutesv6 = new NetworkSpace();
        private Vector<String> mSearchDomainList = new Vector<>();
        private CIDRIP mLocalIP = null;
        private int mMtu;
        private String mLocalIPv6 = null;

        private ProxyInfo mProxyInfo;
    };

    private TunConfig tunConfig = new TunConfig();

    private final Object mProcessLock = new Object();
    private String lastChannel;
    private Thread mProcessThread = null;
    private VpnProfile mProfile;

    private volatile DeviceStateReceiver mDeviceStateReceiver;
    private final Object mDeviceStateReceiverLock = new Object();
    private boolean mDisplayBytecount = false;
    private boolean mStarting = false;
    private boolean mIsUserDisconnect = false;
    private boolean mWasConnected = false;
    private long mConnecttime;
    private volatile OpenVPNManagement mManagement;
    // Once Android revokes VPN consent, queued or later start requests must not
    // resurrect a tunnel in this service instance.
    private volatile boolean mVpnPermissionRevoked = false;
    /* Just use a static member as long as this is stateless */
    private DPC1Protocol accReceiver = new DPC1Protocol();
    private final IBinder mBinder = new IOpenVPNServiceInternal.Stub() {

        @Override
        public boolean protect(int fd) throws RemoteException {
            return OpenVPNService.this.protect(fd);
        }

        @Override
        public void userPause(boolean shouldbePaused) throws RemoteException {
            OpenVPNService.this.userPause(shouldbePaused);
        }

        @Override
        public boolean stopVPN(boolean replaceConnection) throws RemoteException {
            return OpenVPNService.this.stopVPN(replaceConnection);
        }

        @Override
        public void addAllowedExternalApp(String packagename) throws RemoteException {
            OpenVPNService.this.addAllowedExternalApp(packagename);
        }

        @Override
        public boolean isAllowedExternalApp(String packagename) throws RemoteException {
            return OpenVPNService.this.isAllowedExternalApp(packagename);

        }

        @Override
        public void challengeResponse(String repsonse) throws RemoteException {
            OpenVPNService.this.challengeResponse(repsonse);
        }


    };
    private TunConfig mLastTunCfg;
    private String mRemoteGW;
    private Handler guiHandler;
    private Toast mlastToast;
    private volatile Runnable mOpenVPNThread;
    private HandlerThread mCommandHandlerThread;
    private Handler mCommandHandler;

    // From: http://stackoverflow.com/questions/3758606/how-to-convert-byte-size-into-human-readable-format-in-java
    public static String humanReadableByteCount(long bytes, boolean speed, Resources res) {
        if (speed)
            bytes = bytes * 8;
        int unit = speed ? 1000 : 1024;


        int exp = Math.max(0, Math.min((int) (Math.log(bytes) / Math.log(unit)), 3));

        float bytesUnit = (float) (bytes / Math.pow(unit, exp));

        if (speed)
            switch (exp) {
                case 0:
                    return res.getString(R.string.bits_per_second, bytesUnit);
                case 1:
                    return res.getString(R.string.kbits_per_second, bytesUnit);
                case 2:
                    return res.getString(R.string.mbits_per_second, bytesUnit);
                default:
                    return res.getString(R.string.gbits_per_second, bytesUnit);
            }
        else
            switch (exp) {
                case 0:
                    return res.getString(R.string.volume_byte, bytesUnit);
                case 1:
                    return res.getString(R.string.volume_kbyte, bytesUnit);
                case 2:
                    return res.getString(R.string.volume_mbyte, bytesUnit);
                default:
                    return res.getString(R.string.volume_gbyte, bytesUnit);

            }
    }

    /**
     * Sets the activity which should be opened when tapped on the permanent notification tile.
     *
     * @param activityClass The activity class to open
     */
    public static void setNotificationActivityClass(Class<? extends Activity> activityClass) {
        mNotificationActivityClass = activityClass;
    }

    PendingIntent getContentIntent() {
        try {
            if (mNotificationActivityClass != null) {
                // Let the configure Button show the Log
                Intent intent = new Intent(getBaseContext(), mNotificationActivityClass);
                try {
                    String typeStart = Objects.requireNonNull(
                            mNotificationActivityClass.getField("TYPE_START").get(null)).toString();
                    Integer typeFromNotify = Integer.parseInt(Objects.requireNonNull(mNotificationActivityClass.getField("TYPE_FROM_NOTIFY").get(null)).toString());
                    intent.putExtra(typeStart, typeFromNotify);
                } catch (Exception e) {
                    // Silent this exception
                }
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK |
                        Intent.FLAG_ACTIVITY_SINGLE_TOP);
                int flags = PendingIntent.FLAG_UPDATE_CURRENT;
                flags = PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT;
                return PendingIntent.getActivity(this, 0, intent, flags);
            }
        } catch (Exception e) {
            Log.e(this.getClass().getCanonicalName(), "Build detail intent error", e);
            e.printStackTrace();
        }
        return null;
    }

    @Override
    public void addAllowedExternalApp(String packagename) throws RemoteException {
        ExternalAppDatabase extapps = new ExternalAppDatabase(OpenVPNService.this);
        if(extapps.checkAllowingModifyingRemoteControl(this)) {
            extapps.addApp(packagename);
        }
    }

    @Override
    public boolean isAllowedExternalApp(String packagename) throws RemoteException {
        ExternalAppDatabase extapps = new ExternalAppDatabase(OpenVPNService.this);
        return extapps.checkRemoteActionPermission(this, packagename);
    }

    @Override
    public void challengeResponse(String response) throws RemoteException {
        OpenVPNManagement management = mManagement;
        if (management != null && response != null) {
            String b64response = Base64.encodeToString(response.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP);
            management.sendCRResponse(b64response);
        }
    }


    @Override
    public IBinder onBind(Intent intent) {
        String action = intent.getAction();
        if (action != null && action.equals(START_SERVICE))
            return mBinder;
        else
            return super.onBind(intent);
    }

    @Override
    public void onRevoke() {
        VpnStatus.logError(R.string.permission_revoked);
        // Publish revocation before queueing cleanup so a start already queued
        // behind this callback cannot resurrect the VPN after consent is lost.
        mVpnPermissionRevoked = true;
        // Read management on the command thread: a start may still be completing
        // when onRevoke() is called and may replace mManagement before cleanup runs.
        mCommandHandler.post(() -> {
            OpenVPNManagement management = mManagement;
            try {
                if (management != null) {
                    management.stopVPN(false);
                }
            } catch (RuntimeException stopFailure) {
                VpnStatus.logException("Could not stop OpenVPN management after VPN permission revocation", stopFailure);
            } finally {
                // Permission revocation is terminal for this service instance.
                // Do not leave the child alive if management shutdown itself fails.
                try {
                    forceStopOpenVpnProcess();
                } finally {
                    endVpnService();
                }
            }
        });
    }

    /**
     * Fail closed when Android cannot exempt an OpenVPN transport socket from
     * the VPN routes. The native management implementation must not be assumed
     * to propagate a NEED-OK cancellation all the way to every socket setup path.
     * Bind the failure to the exact management instance so a late callback from
     * a retired session cannot stop its replacement.
     */
    public void onProtectFdFailure(OpenVPNManagement failedManagement) {
        mCommandHandler.post(() -> {
            synchronized (mDeviceStateReceiverLock) {
                if (mManagement != failedManagement) {
                    VpnStatus.logDebug("Ignoring PROTECTFD failure from a retired OpenVPN session");
                    return;
                }
            }

            VpnStatus.logError("Stopping OpenVPN: Android could not protect the transport socket");
            VpnStatus.updateStateString(
                    "LOCAL_PROTECTFD_FAILED",
                    "Android could not protect the OpenVPN transport socket",
                    R.string.state_disconnected,
                    ConnectionStatus.LEVEL_NOTCONNECTED);
            try {
                failedManagement.stopVPN(false);
            } catch (RuntimeException stopFailure) {
                VpnStatus.logException("Could not close management after PROTECTFD failure", stopFailure);
            } finally {
                // A failed management write must not bypass native-child teardown.
                try {
                    forceStopOpenVpnProcess();
                } finally {
                    endVpnService();
                }
            }
        });
    }

    /**
     * A management reader that exits unexpectedly has lost the only control
     * channel to its native child. Retire the exact owning session on the command
     * handler; a late callback from an old reader must never stop a replacement.
     */
    public void onManagementReaderExit(OpenVPNManagement failedManagement) {
        if (failedManagement == null)
            return;
        mCommandHandler.post(() -> {
            synchronized (mDeviceStateReceiverLock) {
                if (!isManagementSessionCurrent(mManagement, failedManagement)) {
                    VpnStatus.logDebug("Ignoring management-reader exit from a retired OpenVPN session");
                    return;
                }
            }

            VpnStatus.logError("OpenVPN management reader exited unexpectedly; stopping its native process");
            try {
                failedManagement.stopVPN(false);
            } catch (RuntimeException stopFailure) {
                VpnStatus.logException("Could not close failed OpenVPN management session", stopFailure);
            } finally {
                // Even an unexpected process-stop failure must not skip service
                // detachment, receiver cleanup, or foreground-service shutdown.
                try {
                    forceStopOpenVpnProcess();
                } finally {
                    endVpnService();
                }
            }
        });
    }

    static boolean isManagementSessionCurrent(
            OpenVPNManagement activeManagement, OpenVPNManagement candidateManagement) {
        return candidateManagement != null && activeManagement == candidateManagement;
    }

    // Compatibility callback for the optional OpenVPN 3 path. The callback
    // must be invoked by the service-owned process runner thread. Capture that
    // Thread before posting so a late completion cannot tear down a replacement.
    // The optional OpenVPN 3 implementation is not present in this source tree
    // and doUseOpenVPN3() currently returns false; keep this path fail-closed
    // if that implementation is ever restored.
    public void openvpnStopped() {
        final Thread stoppedRunnerThread = Thread.currentThread();
        mCommandHandler.post(() -> {
            synchronized (mProcessLock) {
                if (!isProcessRunnerCurrent(mProcessThread, stoppedRunnerThread)) {
                    VpnStatus.logDebug("Ignoring completion from a stale or unowned OpenVPN 3 process thread");
                    return;
                }
            }
            endVpnService();
        });
    }

    // OpenVPN 2 completion must be associated with the exact runner that ended.
    // Queue it on the same handler as start requests so an old runner cannot tear
    // down a replacement session while startOpenVPN() is still executing.
    public void openvpnStopped(Runnable stoppedRunner) {
        mCommandHandler.post(() -> {
            synchronized (mProcessLock) {
                if (mOpenVPNThread != stoppedRunner) {
                    VpnStatus.logDebug("Ignoring completion from a stale OpenVPN process thread");
                    return;
                }
            }
            endVpnService();
        });
    }

    private boolean isAlwaysActiveEnabled()
    {
        SharedPreferences prefs = Preferences.getDefaultSharedPreferences(this);
        return prefs.getBoolean("restartvpnonboot", false);
    }

    boolean isVpnAlwaysOnEnabled() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return isAlwaysOn();
        }
        return false;
    }


    private void endVpnService() {
        endVpnServiceInternal(null);
    }

    // A notification disconnect is a distinct service start. Supplying its
    // startId prevents an older disconnect from stopping a newer start request.
    private void endVpnService(int disconnectStartId) {
        endVpnServiceInternal(disconnectStartId);
    }

    private void endVpnServiceInternal(Integer stopStartId) {
        if (!isVpnAlwaysOnEnabled() && !isAlwaysActiveEnabled()) {
            /* if we should be an always on VPN, keep the timer running */
            keepVPNAlive.unscheduleKeepVPNAliveJobService(this);
        }
        synchronized (mProcessLock) {
            // Do not erase the only handle to a runner that is still executing.
            // A later start must be able to observe it and refuse to reuse the
            // fixed management-socket pathname until the old runner has exited.
            if (!isProcessThreadAlive(mProcessThread)) {
                mProcessThread = null;
                mOpenVPNThread = null;
            } else {
                VpnStatus.logDebug("Retaining reference to OpenVPN runner until its thread exits");
            }
        }
        VpnStatus.removeByteCountListener(this);
        final DeviceStateReceiver receiverToUnregister;
        final OpenVPNManagement managementToStop;
        // Serialize teardown with the main-looper registration transaction.
        // Otherwise shutdown could observe a null receiver between a queued
        // callback's active-session check and its registerReceiver() call.
        synchronized (mDeviceStateReceiverLock) {
            receiverToUnregister = mDeviceStateReceiver;
            mDeviceStateReceiver = null;
            // Retire and capture the exact management instance atomically with
            // receiver removal. In particular, close its listening socket if
            // the OpenVPN child exited before it ever connected to management.
            managementToStop = mManagement;
            mManagement = null;
        }
        if (managementToStop != null) {
            try {
                // Idempotent when a caller already requested stop. This also
                // releases accept() during early child-process startup failure.
                managementToStop.stopVPN(false);
            } catch (RuntimeException stopFailure) {
                VpnStatus.logException("Failed to close retired OpenVPN management session", stopFailure);
            }
        }
        if (receiverToUnregister != null) {
            guiHandler.post(() -> unregisterDeviceStateReceiver(receiverToUnregister));
        }
        ProfileManager.setConntectedVpnProfileDisconnected(this);
        if (!mStarting) {
            stopForeground(!mNotificationAlwaysVisible);

            if (!mNotificationAlwaysVisible) {
                if (stopStartId != null)
                    stopSelf(stopStartId);
                else
                    stopSelf();
                VpnStatus.removeStateListener(this);
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private String createNotificationChannel(String channelId, String channelName) {
        NotificationChannel chan = new NotificationChannel(channelId,
                channelName, NotificationManager.IMPORTANCE_NONE);
        chan.setLightColor(Color.BLUE);
        chan.setLockscreenVisibility(Notification.VISIBILITY_PRIVATE);
        NotificationManager service = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        service.createNotificationChannel(chan);
        return channelId;
    }

    private void showNotification(final String msg, String tickerText, @NonNull String channel,
                                  long when, ConnectionStatus status, Intent intent) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            channel = createNotificationChannel(channel, channel + " Name");
        } else {
            // If earlier version channel ID is not used
            // https://developer.android.com/reference/android/support/v4/app/NotificationCompat.Builder.html#NotificationCompat.Builder(android.content.Context)
            channel = "";
        }

        NotificationManager mNotificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        android.app.Notification.Builder nbuilder = new Notification.Builder(this);

        int priority;
        if (channel.equals(NOTIFICATION_CHANNEL_BG_ID))
            priority = PRIORITY_MIN;
        else if (channel.equals(NOTIFICATION_CHANNEL_USERREQ_ID))
            priority = PRIORITY_MAX;
        else
            priority = PRIORITY_DEFAULT;

        if (mProfile != null)
            nbuilder.setContentTitle(getString(R.string.notifcation_title, mProfile.mName));
        else
            nbuilder.setContentTitle(getString(R.string.notifcation_title_notconnect));

        nbuilder.setContentText(msg);
        nbuilder.setOnlyAlertOnce(true);
        nbuilder.setOngoing(true);
        nbuilder.setSmallIcon(R.drawable.ic_notification);
        if (status == LEVEL_WAITING_FOR_USER_INPUT) {
            PendingIntent pIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
            nbuilder.setContentIntent(pIntent);
        } else {
            PendingIntent contentPendingIntent = getContentIntent();
            if (contentPendingIntent != null) {
                nbuilder.setContentIntent(contentPendingIntent);
            } else {
                nbuilder.setContentIntent(getGraphPendingIntent());
            }
        }

        if (when != 0)
            nbuilder.setWhen(when);


        // Try to set the priority available since API 16 (Jellybean)
        jbNotificationExtras(priority, nbuilder);
        addVpnActionsToNotification(nbuilder);
        lpNotificationExtras(nbuilder, Notification.CATEGORY_SERVICE);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            //noinspection NewApi
            nbuilder.setChannelId(channel);
            if (mProfile != null)
                //noinspection NewApi
                nbuilder.setShortcutId(mProfile.getUUIDString());

        }

        if (tickerText != null && !tickerText.equals(""))
            nbuilder.setTicker(tickerText);

        @SuppressWarnings("deprecation")
        Notification notification = nbuilder.getNotification();

        int notificationId = channel.hashCode();

        mNotificationManager.notify(notificationId, notification);

        startForeground(notificationId, notification);

        if (lastChannel != null && !channel.equals(lastChannel)) {
            // Cancel old notification
            mNotificationManager.cancel(lastChannel.hashCode());
        }

        // Check if running on a TV
        if (runningOnAndroidTV() && !(priority < 0))
            guiHandler.post(() -> {
                if (mlastToast != null)
                    mlastToast.cancel();
                String name;
                if (mProfile != null)
                    name = mProfile.mName;
                else
                    name = "VPN Gate";
                String toastText = String.format(Locale.getDefault(), "%s - %s", name, msg);
                mlastToast = Toast.makeText(getBaseContext(), toastText, Toast.LENGTH_SHORT);
                mlastToast.show();
            });
    }

    private void lpNotificationExtras(Notification.Builder nbuilder, String category) {
        nbuilder.setCategory(category);
        nbuilder.setLocalOnly(true);

    }

    private boolean runningOnAndroidTV() {
        UiModeManager uiModeManager = (UiModeManager) getSystemService(UI_MODE_SERVICE);
        return uiModeManager.getCurrentModeType() == Configuration.UI_MODE_TYPE_TELEVISION;
    }

    @TargetApi(Build.VERSION_CODES.JELLY_BEAN)
    private void jbNotificationExtras(int priority,
                                      android.app.Notification.Builder nbuilder) {
        try {
            if (nbuilder != null && priority != 0) {
                Method setpriority = nbuilder.getClass().getMethod("setPriority", int.class);
                setpriority.invoke(nbuilder, priority);
                if (mDisplaySpeed) {
                    Method setUsesChronometer = nbuilder.getClass().getMethod("setUsesChronometer", boolean.class);
                    setUsesChronometer.invoke(nbuilder, true);
                }

            }

            //ignore exception
        } catch (NoSuchMethodException | IllegalArgumentException |
                InvocationTargetException | IllegalAccessException | NullPointerException e) {
            VpnStatus.logException(e);
        }

    }

    private void addVpnActionsToNotification(Notification.Builder nbuilder) {
        Intent disconnectVPN = new Intent(this, OpenVPNService.class);
        disconnectVPN.setAction(DISCONNECT_VPN);
        // Important always keep getService if don't want to missing disconnect feature from notification
        PendingIntent disconnectPendingIntent = PendingIntent.getService(this, 0, disconnectVPN, PendingIntent.FLAG_IMMUTABLE);

        nbuilder.addAction(R.drawable.ic_menu_close_clear_cancel,
                getString(R.string.cancel_connection), disconnectPendingIntent);

        Intent pauseVPN = new Intent(this, OpenVPNService.class);
        if (mDeviceStateReceiver == null || !mDeviceStateReceiver.isUserPaused()) {
            pauseVPN.setAction(PAUSE_VPN);
            PendingIntent pauseVPNPending = PendingIntent.getService(this, 0, pauseVPN, PendingIntent.FLAG_IMMUTABLE);
            nbuilder.addAction(R.drawable.ic_menu_pause,
                    getString(R.string.pauseVPN), pauseVPNPending);

        } else {
            pauseVPN.setAction(RESUME_VPN);
            PendingIntent resumeVPNPending = PendingIntent.getService(this, 0, pauseVPN, PendingIntent.FLAG_IMMUTABLE);
            nbuilder.addAction(R.drawable.ic_menu_play,
                    getString(R.string.resumevpn), resumeVPNPending);
        }
    }

    PendingIntent getUserInputIntent(String needed) {
        Intent intent = new Intent(getApplicationContext(), LaunchVPN.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        intent.putExtra("need", needed);
        Bundle b = new Bundle();
        b.putString("need", needed);
        PendingIntent pIntent = PendingIntent.getActivity(this, 12, intent, PendingIntent.FLAG_IMMUTABLE);
        return pIntent;
    }

    PendingIntent getGraphPendingIntent() {
        // Let the configure Button show the Log


        Intent intent = new Intent();
        intent.setComponent(new ComponentName(this, getPackageName() + ".activities.MainActivity"));

        intent.putExtra("PAGE", "graph");
        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        PendingIntent startLW = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);
        intent.addFlags(Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
        return startLW;

    }

    synchronized void registerDeviceStateReceiver(DeviceStateReceiver newDeviceStateReceiver) {
        // Registers BroadcastReceiver to track network connection changes.
        IntentFilter filter = new IntentFilter();
        filter.addAction(ConnectivityManager.CONNECTIVITY_ACTION);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_SCREEN_ON);

        // Fetch initial network state
        newDeviceStateReceiver.networkStateChange(this);

        registerReceiver(newDeviceStateReceiver, filter);
        VpnStatus.addByteCountListener(newDeviceStateReceiver);
    }

    synchronized void unregisterDeviceStateReceiver(DeviceStateReceiver deviceStateReceiver) {
        if (deviceStateReceiver == null)
            return;
        deviceStateReceiver.shutdown();
        try {
            VpnStatus.removeByteCountListener(deviceStateReceiver);
            this.unregisterReceiver(deviceStateReceiver);
        } catch (IllegalArgumentException alreadyUnregistered) {
            // A pending session teardown or replacement may already have removed it.
            VpnStatus.logDebug("Device state receiver was already unregistered");
        }
    }

    public void userPause(boolean shouldBePaused) {
        DeviceStateReceiver receiver = mDeviceStateReceiver;
        if (receiver != null)
            receiver.userPause(shouldBePaused);
    }

    @Override
    public boolean stopVPN(boolean replaceConnection) throws RemoteException {
        mIsUserDisconnect = true;
        // Teardown may clear the volatile reference between calls. Use one
        // snapshot so a concurrent endVpnService() cannot cause a null dereference.
        OpenVPNManagement management = mManagement;
        return management != null && management.stopVPN(replaceConnection);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getBooleanExtra(ALWAYS_SHOW_NOTIFICATION, false))
            mNotificationAlwaysVisible = true;

        if (intent != null && DISCONNECT_VPN.equals(intent.getAction())) {
            // Serialize notification disconnect with starts and all session
            // teardown callbacks. Do not publish listener state on the caller
            // thread: a newer start may arrive while this command is queued.
            mCommandHandler.post(() -> {
                mIsUserDisconnect = true;
                OpenVPNManagement management = mManagement;
                try {
                    if (management != null)
                        management.stopVPN(false);
                } catch (RuntimeException stopFailure) {
                    VpnStatus.logException("Could not stop OpenVPN management from notification disconnect", stopFailure);
                } finally {
                    // Also retire a child whose management socket was never
                    // accepted, or whose management channel failed to stop.
                    try {
                        forceStopOpenVpnProcess();
                    } finally {
                        endVpnService(startId);
                    }
                }
            });
            return START_NOT_STICKY;
        }

        if (intent != null && PAUSE_VPN.equals(intent.getAction())) {
            userPause(true);
            return START_NOT_STICKY;
        }

        if (intent != null && RESUME_VPN.equals(intent.getAction())) {
            userPause(false);
            return START_NOT_STICKY;
        }


        if (intent != null && START_SERVICE.equals(intent.getAction())) {
            mCommandHandler.post(this::registerServiceListeners);
            return START_NOT_STICKY;
        }
        if (intent != null && START_SERVICE_STICKY.equals(intent.getAction())) {
            mCommandHandler.post(this::registerServiceListeners);
            return START_REDELIVER_INTENT;
        }


        // Always show notification here to avoid problem with startForeground timeout.
        // This service is started via startForegroundService() (VPNLaunchHelper) and
        // returns START_STICKY, so the system can kill/restart it and re-deliver
        // onStartCommand() with a null intent. A notification posted through notify()
        // survives process death, so an !foregroundNotificationVisible() guard here would
        // wrongly skip startForeground() on that restart and throw
        // ForegroundServiceDidNotStartInTimeException. Promote unconditionally.
        VpnStatus.logInfo(R.string.building_configration);
        VpnStatus.updateStateString("VPN_GENERATE_CONFIG", "", R.string.building_configration, ConnectionStatus.LEVEL_START);
        showNotification(VpnStatus.getLastCleanLogMessage(this),
                VpnStatus.getLastCleanLogMessage(this), NOTIFICATION_CHANNEL_NEWSTATUS_ID, 0, ConnectionStatus.LEVEL_START, null);

        /* start the OpenVPN process itself in a background thread */
        mCommandHandler.post(() -> {
            // Listener registration shares the command queue with disconnect
            // cleanup so an older teardown cannot remove listeners for a newer
            // start that arrived while cleanup was in progress.
            registerServiceListeners();
            mIsUserDisconnect = false;
            startOpenVPN(intent, startId);
        });

        return START_STICKY;
    }

    private void registerServiceListeners() {
        VpnStatus.addStateListener(this);
        if (mDisplaySpeed)
            VpnStatus.addByteCountListener(this);
    }

    @RequiresApi(Build.VERSION_CODES.N_MR1)
    private void updateShortCutUsage(VpnProfile profile) {
        if (profile == null)
            return;
        ShortcutManager shortcutManager = getSystemService(ShortcutManager.class);
        if (shortcutManager!=null) {
            /* This should never been null but I do not trust Android ROMs to do the right thing
             * anymore and neither seems Coverity */
            shortcutManager.reportShortcutUsed(profile.getUUIDString());
        }
    }

    private VpnProfile fetchVPNProfile(Intent intent)
    {
        VpnProfile vpnProfile = null;
        String startReason;
        if (intent != null && intent.hasExtra(EXTRA_PROFILEUUID)) {
            String profileUUID = intent.getStringExtra(EXTRA_PROFILEUUID);
            int profileVersion = intent.getIntExtra(EXTRA_PROFILE_VERSION, 0);
            startReason = intent.getStringExtra(EXTRA_START_REASON);
            if (startReason == null)
                startReason = "(unknown)";
            // Try for 10s to get current version of the profile
            vpnProfile = ProfileManager.get(this, profileUUID, profileVersion, 100);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N_MR1) {
                updateShortCutUsage(vpnProfile);
            }

        } else {
            /* The intent is null when we are set as always-on or the service has been restarted. */
            vpnProfile = ProfileManager.getLastConnectedProfile(this);
            startReason = "Using last connected profile (started with null intent, always-on or restart after crash)";
            VpnStatus.logInfo(R.string.service_restarted);

            /* Got no profile, just stop */
            if (vpnProfile == null) {
                startReason = "could not get last connected profile, using default (started with null intent, always-on or restart after crash)";

                Log.d("OpenVPN", "Got no last connected profile on null intent. Assuming always on.");
                vpnProfile = ProfileManager.getAlwaysOnVPN(this);


                if (vpnProfile == null) {
                    return null;
                }
            }
            /* Do the asynchronous keychain certificate stuff */
            vpnProfile.checkForRestart(this);
        }
        String name = "(null)";
        if (vpnProfile != null)
            name = vpnProfile.getName();
        VpnStatus.logDebug(String.format("Fetched VPN profile (%s) triggered by %s", name, startReason));
        return vpnProfile;
    }

    private boolean checkVPNPermission(VpnProfile startprofile) {
        if (prepare(this) == null)
            return true;

        NotificationManager mNotificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        Notification.Builder nbuilder = new Notification.Builder(this);
        nbuilder.setAutoCancel(true);
        int icon = android.R.drawable.ic_dialog_info;
        nbuilder.setSmallIcon(icon);

        Intent launchVPNIntent = new Intent(this, LaunchVPN.class);
        launchVPNIntent.putExtra(LaunchVPN.EXTRA_KEY, startprofile.getUUIDString());
        launchVPNIntent.putExtra(EXTRA_START_REASON, "OpenService lacks permission");
        launchVPNIntent.putExtra(de.blinkt.openvpn.LaunchVPN.EXTRA_HIDELOG, true);
        launchVPNIntent.addFlags(FLAG_ACTIVITY_NEW_TASK);
        launchVPNIntent.setAction(Intent.ACTION_MAIN);


        showNotification(getString(R.string.permission_requested),
                "", NOTIFICATION_CHANNEL_USERREQ_ID, 0, LEVEL_WAITING_FOR_USER_INPUT, launchVPNIntent);

        VpnStatus.updateStateString("USER_INPUT", "waiting for user input", R.string.permission_requested, LEVEL_WAITING_FOR_USER_INPUT, launchVPNIntent);
        return false;
    }



    private void startOpenVPN(Intent intent, int startId) {
        if (mVpnPermissionRevoked) {
            VpnStatus.logWarning("Ignoring VPN start request after permission revocation");
            stopSelf(startId);
            return;
        }

        VpnProfile vp = fetchVPNProfile(intent);
        if (vp == null) {
            stopSelf(startId);
            return;
        }

        if (!checkVPNPermission(vp))
            return;

        boolean noReplaceRequested =  (intent != null) && intent.getBooleanExtra(EXTRA_DO_NOT_REPLACE_RUNNING_VPN, false);


        /* we get an empty start request or explicitly get told to not replace the VPN then ignore
         * a start request. This avoids OnBootreciver, Always and user quickly clicking to have
         * weird race conditions
         */
        if (mProfile != null && mProfile == vp && (intent == null || noReplaceRequested))
        {
            /* we do not want to replace the running VPN */
            VpnStatus.logInfo(R.string.ignore_vpn_start_request, mProfile.getName());
            return;
        }

        mProfile = vp;
        ProfileManager.setConnectedVpnProfile(this, vp);
        VpnStatus.setConnectedVPNProfile(vp.getUUIDString());
        keepVPNAlive.scheduleKeepVPNAliveJobService(this, vp);

        String nativeLibraryDirectory = getApplicationInfo().nativeLibraryDir;
        String tmpDir;
        try {
            tmpDir = getApplication().getCacheDir().getCanonicalPath();
        } catch (IOException e) {
            e.printStackTrace();
            tmpDir = "/tmp";
        }

        // Write OpenVPN binary
        String[] argv = VPNLaunchHelper.buildOpenvpnArgv(this);


        // Set a flag that we are starting a new VPN
        mStarting = true;
        // Stop the previous session by interrupting the thread.
        stopOldOpenVPNProcess(mManagement, mOpenVPNThread);
        // An old running VPN should now be exited. Never reuse the fixed
        // filesystem management-socket path while the previous runner remains
        // alive: its native client could otherwise connect to the replacement
        // session's listener after Android unlinks/rebinds that path.
        mStarting = false;
        final boolean previousRunnerStillAlive;
        synchronized (mProcessLock) {
            previousRunnerStillAlive = isProcessThreadAlive(mProcessThread);
        }
        if (previousRunnerStillAlive) {
            VpnStatus.logError("Refusing to start a replacement OpenVPN session while the previous process thread is still alive");
            // The old runner is deliberately retained so a later start can
            // observe that it has not exited. However, this start request
            // has already replaced the profile metadata and scheduled the
            // keep-alive job above. Retire the service state for this
            // rejected startId without erasing the live runner reference;
            // stopSelf(startId) also cannot cancel a newer queued start.
            // Run teardown outside mProcessLock: closing management can invoke
            // callbacks and must never hold the process-ownership monitor.
            endVpnService(startId);
            return;
        }

        // Revocation may arrive while this command is replacing the old session.
        // Do not create a new management socket or process after consent is lost.
        if (mVpnPermissionRevoked) {
            endVpnService();
            return;
        }

        // Prepare the management and process runners locally first. Do not
        // publish/start the management reader until it is atomically paired with
        // the service session under mProcessLock.
        boolean useOpenVPN3 = VpnProfile.doUseOpenVPN3(this);
        OpenVPNManagement newManagement;
        Thread socketManagerThread = null;
        if (!useOpenVPN3) {
            OpenVpnManagementThread ovpnManagementThread = new OpenVpnManagementThread(mProfile, this);
            if (!ovpnManagementThread.openManagementInterface(this)) {
                endVpnService();
                return;
            }
            newManagement = ovpnManagementThread;
            socketManagerThread = new Thread(ovpnManagementThread, "OpenVPNManagementThread");
        } else {
            newManagement = instantiateOpenVPN3Core();
        }

        // OpenVPN 3 core construction is reflective and may fail. Never publish
        // a null runner: Thread(null) would silently start an empty thread and
        // leave the service believing a VPN session had been launched.
        if (!isManagementRunnerAvailable(useOpenVPN3, newManagement)) {
            VpnStatus.logError("Could not initialize the OpenVPN 3 core; refusing to start an empty session");
            endVpnService();
            return;
        }

        Runnable processThread = useOpenVPN3
                ? (Runnable) newManagement
                : new OpenVPNThread(this, argv, nativeLibraryDirectory, tmpDir);
        final Thread processRunnerThread = new Thread(processThread, "OpenVPNProcessThread");

        boolean processStarted = false;
        RuntimeException startupFailure = null;
        Error startupError = null;
        synchronized (mProcessLock) {
            // onDestroy() publishes revocation under this same lock. If teardown
            // wins, this session remains local and is explicitly retired below.
            // If startup wins, management ownership and both runner references
            // become visible before teardown can snapshot the active session.
            if (!mVpnPermissionRevoked) {
                mManagement = newManagement;
                mOpenVPNThread = processThread;
                mProcessThread = processRunnerThread;
                try {
                    // Start the accept thread only after publishing its owner.
                    // It must be ready before the native child can connect.
                    if (socketManagerThread != null) {
                        socketManagerThread.start();
                        VpnStatus.logInfo("started Socket Thread");
                    }
                    processRunnerThread.start();
                    processStarted = true;
                } catch (RuntimeException startFailure) {
                    startupFailure = startFailure;
                } catch (Error startFailure) {
                    // Thread.start() can fail with an Error (notably resource
                    // exhaustion) after ownership has already been published.
                    startupError = startFailure;
                }
            }
        }
        if (!processStarted) {
            if (startupFailure != null)
                VpnStatus.logException("Could not start OpenVPN session threads", startupFailure);
            if (startupError != null)
                VpnStatus.logException("Could not start OpenVPN session threads", startupError);
            // Stop the exact just-published owner. forceStopOpenVpnProcess()
            // destroys/joins a child if it did start and interrupts its runner.
            if (newManagement != null) {
                try {
                    newManagement.stopVPN(false);
                } catch (RuntimeException stopFailure) {
                    VpnStatus.logException("Could not close partially started OpenVPN management session", stopFailure);
                }
            }
            try {
                forceStopOpenVpnProcess();
            } finally {
                endVpnService();
            }
            if (startupError != null)
                throw startupError;
            return;
        }

        if (!useOpenVPN3) {
            try {
                mProfile.writeConfigFileOutput(this, ((OpenVPNThread) processThread).getOpenVPNStdin());
            } catch (IOException | ExecutionException | InterruptedException e) {
                VpnStatus.logException("Error generating config file", e);
                // The process and management reader have already been started.
                // Tear down this partially initialized session before clearing
                // service references, otherwise a failed config write can leave
                // an OpenVPN process waiting on stdin and a blocked accept/read.
                try {
                    ((OpenVPNThread) processThread).stopProcess();
                    try {
                        newManagement.stopVPN(false);
                    } catch (RuntimeException stopFailure) {
                        VpnStatus.logException("Could not stop management after OpenVPN config generation failed", stopFailure);
                    }
                } catch (RuntimeException processStopFailure) {
                    VpnStatus.logException("Could not stop OpenVPN process after config generation failed", processStopFailure);
                } finally {
                    // The child may have started before profile serialization failed.
                    // Always join its runner and retire this service session.
                    try {
                        forceStopOpenVpnProcess();
                    } finally {
                        endVpnService();
                    }
                }
                return;
            }
        }

        // Reuse the locally owned management instance published above. It is
        // intentionally not re-read from the mutable service field here: teardown
        // may already have detached that field while this registration is queued.
        final DeviceStateReceiver newDeviceStateReceiver = new DeviceStateReceiver(newManagement);

        guiHandler.post(() -> {
            // startOpenVPN() runs on the command handler, while receiver
            // registration runs on the main looper. Serialize the active-session
            // check and registration with endVpnService() so teardown cannot slip
            // between the check and registerReceiver().
            synchronized (mDeviceStateReceiverLock) {
                if (mVpnPermissionRevoked || newManagement == null || mManagement != newManagement)
                    return;

                DeviceStateReceiver oldDeviceStateReceiver = mDeviceStateReceiver;
                if (oldDeviceStateReceiver != null)
                    unregisterDeviceStateReceiver(oldDeviceStateReceiver);

                registerDeviceStateReceiver(newDeviceStateReceiver);
                mDeviceStateReceiver = newDeviceStateReceiver;
            }
        });
    }


    private void stopOldOpenVPNProcess(OpenVPNManagement management,
                                       Runnable mamanagmentThread) {
        boolean interrupted = false;
        try {
            if (management != null) {
                if (mamanagmentThread instanceof OpenVPNThread) {
                    ((OpenVPNThread) mamanagmentThread).setReplaceConnection();
                }
                try {
                    if (management.stopVPN(true)) {
                        // Give the old session a short graceful-exit window.
                        Thread.sleep(1000);
                    }
                } catch (InterruptedException stopWaitInterrupted) {
                    // Still force retirement below; restore the flag only after
                    // process teardown so join() is not short-circuited.
                    interrupted = true;
                } catch (RuntimeException managementStopFailure) {
                    // A broken management channel must not prevent replacement
                    // from destroying the old native process and retiring it.
                    VpnStatus.logException(
                            "Could not request graceful shutdown of previous OpenVPN session",
                            managementStopFailure);
                }
            }
        } finally {
            try {
                // Always retire the previous runner, including when management
                // shutdown throws or the graceful wait is interrupted.
                forceStopOpenVpnProcess();
            } finally {
                if (interrupted)
                    Thread.currentThread().interrupt();
            }
        }
    }

    static boolean isManagementRunnerAvailable(boolean useOpenVPN3, OpenVPNManagement management) {
        return !useOpenVPN3 || management != null;
    }

    static boolean isProcessRunnerCurrent(Thread activeProcessThread, Thread callbackThread) {
        return callbackThread != null && activeProcessThread == callbackThread;
    }

    static boolean isProcessThreadAlive(Thread processThread) {
        return processThread != null && processThread.isAlive();
    }



    public void forceStopOpenVpnProcess() {
        final Thread processThread;
        final Runnable processRunner;
        synchronized (mProcessLock) {
            processThread = mProcessThread;
            processRunner = mOpenVPNThread;
        }

        // Interrupting a Java thread does not reliably unblock BufferedReader
        // reads from the child process. Destroy the exact OpenVPN 2 process
        // first so its stdout closes and the reader can finish.
        boolean isOpenVpn2Runner = processRunner instanceof OpenVPNThread;
        if (isOpenVpn2Runner)
            ((OpenVPNThread) processRunner).stopProcess();

        // Give an OpenVPN 2 child process time to close stdout naturally;
        // interrupting the reader first could abort waitFor() before process
        // termination has been observed. Other runners have no Java Process
        // handle here, so retain the interrupt-first fallback for them.
        if (processThread != null && processThread != Thread.currentThread()) {
            try {
                if (!isOpenVpn2Runner)
                    processThread.interrupt();
                processThread.join(1000);
                if (processThread.isAlive()) {
                    processThread.interrupt();
                    processThread.join(250);
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        } else if (processThread != null) {
            processThread.interrupt();
        }
    }

    private OpenVPNManagement instantiateOpenVPN3Core() {
        try {
            Class<?> cl = Class.forName("de.blinkt.openvpn.core.OpenVPNThreadv3");
            return (OpenVPNManagement) cl.getConstructor(OpenVPNService.class, VpnProfile.class).newInstance(this, mProfile);
        } catch (IllegalArgumentException | InstantiationException | InvocationTargetException |
                NoSuchMethodException | ClassNotFoundException | IllegalAccessException e) {
            e.printStackTrace();
        }
        return null;
    }


    @Override
    public IBinder asBinder() {
        return mBinder;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        guiHandler = new Handler(getMainLooper());
        mCommandHandlerThread = new HandlerThread("OpenVPNServiceCommandThread");
        mCommandHandlerThread.start();
        mCommandHandler = new Handler(mCommandHandlerThread.getLooper());
    }

    @Override
    public void onDestroy() {
        final OpenVPNManagement management;
        synchronized (mProcessLock) {
            // Prevent a queued/in-flight start from publishing a new process
            // after this service begins destruction.
            mVpnPermissionRevoked = true;
            management = mManagement;
        }

        try {
            if (management != null)
                management.stopVPN(true);
        } catch (RuntimeException stopFailure) {
            VpnStatus.logException("Could not stop OpenVPN management during service destruction", stopFailure);
        } finally {
            // Management SIGINT is best-effort and may not reach a process whose
            // management socket never connected. Always attempt to destroy/join
            // the exact published runner, even if management shutdown throws.
            try {
                forceStopOpenVpnProcess();
            } finally {
                final DeviceStateReceiver receiverToUnregister;
                synchronized (mDeviceStateReceiverLock) {
                    receiverToUnregister = mDeviceStateReceiver;
                    mDeviceStateReceiver = null;
                    mManagement = null;
                }
                try {
                    if (receiverToUnregister != null)
                        unregisterDeviceStateReceiver(receiverToUnregister);
                } finally {
                    try {
                        mCommandHandlerThread.quit();
                    } finally {
                        try {
                            // Just in case unregister for state
                            VpnStatus.removeStateListener(this);
                        } finally {
                            VpnStatus.flushLog();
                        }
                    }
                }
            }
        }
    }

    private static String getTunConfigString(TunConfig tc) {
        // The format of the string is not important, only that
        // two identical configurations produce the same result
        if (tc == null)
            return "NULL";
        
        String cfg = "TUNCFG UNQIUE STRING ips:";

        if (tc.mLocalIP != null)
            cfg += tc.mLocalIP.toString();
        if (tc.mLocalIPv6 != null)
            cfg += tc.mLocalIPv6;


        cfg += "routes: " + TextUtils.join("|", tc.mRoutes.getNetworks(true)) + TextUtils.join("|", tc.mRoutesv6.getNetworks(true));
        cfg += "excl. routes:" + TextUtils.join("|", tc.mRoutes.getNetworks(false)) + TextUtils.join("|", tc.mRoutesv6.getNetworks(false));
        cfg += "dns: " + TextUtils.join("|", tc.mDnslist);
        cfg += "domain: " + TextUtils.join("|", tc.mSearchDomainList);
        cfg += "mtu: " + tc.mMtu;
        cfg += "proxyInfo: " + tc.mProxyInfo;
        return cfg;
    }

    public ParcelFileDescriptor openTun() {
        // Snapshot the configuration being consumed. Builder setup can fail
        // before establish() (for example, a platform Builder setter can throw
        // IllegalStateException/SecurityException). Always retire this attempt's
        // mutable config so a later OPENTUN request cannot inherit partial state.
        final TunConfig requestedConfig = tunConfig;
        try {
            return openTun(requestedConfig);
        } catch (RuntimeException e) {
            // Keep platform/runtime failures on the normal OPENTUN cancel path
            // instead of letting the management reader thread die unexpectedly.
            VpnStatus.logException("Could not configure or establish the VPN interface", e);
            return null;
        } finally {
            mLastTunCfg = requestedConfig;
            tunConfig = new TunConfig();
        }
    }
    private ParcelFileDescriptor openTun(TunConfig tc) {

        //Debug.startMethodTracing(getExternalFilesDir(null).toString() + "/opentun.trace", 40* 1024 * 1024);

        Builder builder = new Builder();

        VpnStatus.logInfo(R.string.last_openvpn_tun_config);

        if (mProfile == null)
        {
            VpnStatus.logError("OpenVPN tries to open a VPN descriptor with mProfile==null, please report this bug with log!");
            return null;
        }

        boolean allowUnsetAF = !mProfile.mBlockUnusedAddressFamilies;
        if (allowUnsetAF) {
            allowAllAFFamilies(builder);
        }

        if (tc.mLocalIP == null && tc.mLocalIPv6 == null) {
            VpnStatus.logError(getString(R.string.opentun_no_ipaddr));
            return null;
        }

        if (tc.mLocalIP != null) {
            // OpenVPN3 manages excluded local networks by callback
            if (!VpnProfile.doUseOpenVPN3(this))
                addLocalNetworksToRoutes(tc);
            try {
                builder.addAddress(tc.mLocalIP.mIp, tc.mLocalIP.len);
            } catch (IllegalArgumentException iae) {
                VpnStatus.logError(R.string.dns_add_error, tc.mLocalIP, iae.getLocalizedMessage());
                return null;
            }
        }

        if (tc.mLocalIPv6 != null) {
            String[] ipv6parts = tc.mLocalIPv6.split("/");
            try {
                builder.addAddress(ipv6parts[0], Integer.parseInt(ipv6parts[1]));
            } catch (IllegalArgumentException iae) {
                VpnStatus.logError(R.string.ip_add_error, tc.mLocalIPv6, iae.getLocalizedMessage());
                return null;
            }

        }


        for (String dns : tc.mDnslist) {
            try {
                builder.addDnsServer(dns);
            } catch (IllegalArgumentException iae) {
                VpnStatus.logError(R.string.dns_add_error, dns, iae.getLocalizedMessage());
            }
        }

        String release = Build.VERSION.RELEASE;
        builder.setMtu(tc.mMtu);

        applySplitRoutingBypassRoutes(tc);

        Collection<IpAddress> positiveIPv4Routes = tc.mRoutes.getPositiveIPList();
        Collection<IpAddress> positiveIPv6Routes = tc.mRoutesv6.getPositiveIPList();

        if ("samsung".equals(Build.BRAND) && tc.mDnslist.size() >= 1) {
            // Check if the first DNS Server is in the VPN range
            try {
                IpAddress dnsServer = new IpAddress(new CIDRIP(tc.mDnslist.get(0), 32), true);
                boolean dnsIncluded = false;
                for (IpAddress net : positiveIPv4Routes) {
                    if (net.containsNet(dnsServer)) {
                        dnsIncluded = true;
                    }
                }
                if (!dnsIncluded) {
                    String samsungwarning = String.format("Warning Samsung Android 5.0+ devices ignore DNS servers outside the VPN range. To enable DNS resolution a route to your DNS Server (%s) has been added.", tc.mDnslist.get(0));
                    VpnStatus.logWarning(samsungwarning);
                    positiveIPv4Routes.add(dnsServer);
                }
            } catch (Exception e) {
                // If it looks like IPv6 ignore error
                if (!tc.mDnslist.get(0).contains(":"))
                    VpnStatus.logError("Error parsing DNS Server IP: " + tc.mDnslist.get(0));
            }
        }


        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            installRoutesExcluded(builder, tc.mRoutes);
            installRoutesExcluded(builder, tc.mRoutesv6);
        } else {
            installRoutesPostiveOnly(builder, positiveIPv4Routes, positiveIPv6Routes);
        }


        for (String domain: tc.mSearchDomainList)
            builder.addSearchDomain(domain);

        String ipv4info;
        String ipv6info;
        if (allowUnsetAF) {
            ipv4info = "(not set, allowed)";
            ipv6info = "(not set, allowed)";
        } else {
            ipv4info = "(not set)";
            ipv6info = "(not set)";
        }

        int ipv4len;
        if (tc.mLocalIP != null) {
            ipv4len = tc.mLocalIP.len;
            ipv4info = tc.mLocalIP.mIp;
        } else {
            ipv4len = -1;
        }

        if (tc.mLocalIPv6 != null) {
            ipv6info = tc.mLocalIPv6;
        }

        if ((!tc.mRoutes.getNetworks(false).isEmpty() || !tc.mRoutesv6.getNetworks(false).isEmpty()) && isLockdownEnabledCompat()) {
            VpnStatus.logInfo("VPN lockdown enabled (do not allow apps to bypass VPN) enabled. Route exclusion will not allow apps to bypass VPN (e.g. bypass VPN for local networks)");
        }

        VpnStatus.logInfo(R.string.local_ip_info, ipv4info, ipv4len, ipv6info, tc.mMtu);
        VpnStatus.logInfo(R.string.dns_server_info, TextUtils.join(", ", tc.mDnslist), TextUtils.join(", ", tc.mSearchDomainList));
        VpnStatus.logInfo(R.string.routes_info_incl, TextUtils.join(", ", tc.mRoutes.getNetworks(true)), TextUtils.join(", ", tc.mRoutesv6.getNetworks(true)));
        VpnStatus.logInfo(R.string.routes_info_excl, TextUtils.join(", ", tc.mRoutes.getNetworks(false)), TextUtils.join(", ", tc.mRoutesv6.getNetworks(false)));
        if (tc.mProxyInfo != null) {
            VpnStatus.logInfo(R.string.proxy_info, tc.mProxyInfo.getHost(), tc.mProxyInfo.getPort());
        }
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            /* On Tiramisu we install the routes exactly like promised */
            VpnStatus.logDebug(R.string.routes_debug, TextUtils.join(", ", positiveIPv4Routes), TextUtils.join(", ", positiveIPv6Routes));
        }
        //VpnStatus.logInfo(String.format("Always active %s", isAlwaysOn() ? "on" : "off"));

        setAllowedVpnPackages(builder);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            // VPN always uses the default network
            builder.setUnderlyingNetworks(null);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            // Setting this false, will cause the VPN to inherit the underlying network metered
            // value
            builder.setMetered(false);
        }

        String session = mProfile.mName;
        if (tc.mLocalIP != null && tc.mLocalIPv6 != null)
            session = getString(R.string.session_ipv6string, session, tc.mLocalIP, tc.mLocalIPv6);
        else if (tc.mLocalIP != null)
            session = getString(R.string.session_ipv4string, session, tc.mLocalIP);
        else
            session = getString(R.string.session_ipv4string, session, tc.mLocalIPv6);

        builder.setSession(session);

        // No DNS Server, log a warning
        if (tc.mDnslist.size() == 0)
            VpnStatus.logInfo(R.string.warn_no_dns);

        setHttpProxy(builder, tc);

        builder.setConfigureIntent(getGraphPendingIntent());

        try {
            //Debug.stopMethodTracing();
            ParcelFileDescriptor tun = builder.establish();
            if (tun == null)
                throw new NullPointerException("Android establish() method returned null (Really broken network configuration?)");
            return tun;
        } catch (Exception e) {
            VpnStatus.logError(R.string.tun_open_error);
            VpnStatus.logError(getString(R.string.error) + e.getLocalizedMessage());
            return null;
        }

    }

    /**
     * Adds the app's split-routing CIDRs to the existing OpenVPN route policy.
     *
     * Android 13+ uses NetworkSpace's native include/exclude representation.
     * Older Android versions have no Builder.excludeRoute(), so the existing
     * effective positive routes (including server/local exclusions) are
     * converted to strict CIDRs and reduced with the bounded shared planner.
     * On malformed input or overflow the original route sets are untouched.
     */
    private void applySplitRoutingBypassRoutes(TunConfig tc) {
        List<String> configured = splitRoutingBypassCidrs;
        if (configured.isEmpty()) return;

        List<IpCidr> ipv4Bypass = new ArrayList<>();
        List<IpCidr> ipv6Bypass = new ArrayList<>();
        for (String value : configured) {
            IpCidr cidr = IpCidr.Companion.parse(value);
            if (cidr == null) {
                VpnStatus.logWarning("Split routing skipped: invalid CIDR " + value);
                return;
            }
            if (cidr.isIpv4()) ipv4Bypass.add(cidr);
            else ipv6Bypass.add(cidr);
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                // Do not add exclusions for a family that the profile does not
                // route through this VPN. Materialize both families first so a
                // conversion failure cannot leave a partial exclusion set.
                List<CIDRIP> planned4 = new ArrayList<>();
                if (!tc.mRoutes.getPositiveIPList().isEmpty()) {
                    for (IpCidr cidr : ipv4Bypass) {
                        String address = InetAddress.getByAddress(cidr.getAddressBytes()).getHostAddress();
                        planned4.add(new CIDRIP(address, cidr.getPrefixLength()));
                    }
                }
                List<Inet6Address> planned6 = new ArrayList<>();
                if (!tc.mRoutesv6.getPositiveIPList().isEmpty()) {
                    for (IpCidr cidr : ipv6Bypass) {
                        planned6.add((Inet6Address) InetAddress.getByAddress(cidr.getAddressBytes()));
                    }
                }
                for (int i = 0; i < planned4.size(); i++) {
                    tc.mRoutes.addIPOverride(planned4.get(i), false);
                }
                for (int i = 0; i < planned6.size(); i++) {
                    tc.mRoutesv6.addIPv6Override(planned6.get(i), ipv6Bypass.get(i).getPrefixLength(), false);
                }
            } catch (Exception e) {
                VpnStatus.logWarning("Split routing could not add bypass CIDRs: " + e.getMessage());
            }
            return;
        }

        try {
            List<IpCidr> included4 = new ArrayList<>();
            for (IpAddress route : tc.mRoutes.getPositiveIPList()) {
                IpCidr parsed = IpCidr.Companion.parse(route.getPrefix().getAddress().getHostAddress() + "/" + route.networkMask);
                if (parsed == null || !parsed.isIpv4()) {
                    VpnStatus.logWarning("Split routing skipped: malformed existing IPv4 route");
                    return;
                }
                included4.add(parsed);
            }
            List<IpCidr> included6 = new ArrayList<>();
            for (IpAddress route : tc.mRoutesv6.getPositiveIPList()) {
                IpCidr parsed = IpCidr.Companion.parse(route.getPrefix().getAddress().getHostAddress() + "/" + route.networkMask);
                if (parsed == null || parsed.isIpv4()) {
                    VpnStatus.logWarning("Split routing skipped: malformed existing IPv6 route");
                    return;
                }
                included6.add(parsed);
            }

            RoutePlanner.Result result4 = RoutePlanner.INSTANCE.subtract(included4, ipv4Bypass, RoutePlanner.DEFAULT_MAX_ROUTES);
            RoutePlanner.Result result6 = RoutePlanner.INSTANCE.subtract(included6, ipv6Bypass, RoutePlanner.DEFAULT_MAX_ROUTES);
            if (result4.getExceededLimit() || result6.getExceededLimit()) {
                VpnStatus.logWarning("Split routing exceeded the route limit; preserving original VPN routes");
                return;
            }

            // Materialize every replacement before mutating either route set.
            // A conversion failure therefore cannot leave only one family or a
            // partially rebuilt family installed in the tunnel.
            List<CIDRIP> planned4 = new ArrayList<>();
            for (IpCidr route : result4.getRoutes()) {
                String address = InetAddress.getByAddress(route.getAddressBytes()).getHostAddress();
                planned4.add(new CIDRIP(address, route.getPrefixLength()));
            }
            List<Inet6Address> planned6Addresses = new ArrayList<>();
            List<Integer> planned6Prefixes = new ArrayList<>();
            for (IpCidr route : result6.getRoutes()) {
                planned6Addresses.add((Inet6Address) InetAddress.getByAddress(route.getAddressBytes()));
                planned6Prefixes.add(route.getPrefixLength());
            }

            tc.mRoutes.clear();
            for (CIDRIP route : planned4) tc.mRoutes.addIP(route, true);
            tc.mRoutesv6.clear();
            for (int i = 0; i < planned6Addresses.size(); i++) {
                tc.mRoutesv6.addIPv6(planned6Addresses.get(i), planned6Prefixes.get(i), true);
            }
        } catch (Exception e) {
            VpnStatus.logWarning("Split routing skipped; preserving original VPN routes: " + e.getMessage());
        }
    }

    private void installRoutesExcluded(Builder builder, NetworkSpace routes)
    {
        for(IpAddress ipIncl: routes.getNetworks(true))
        {
            try {
                builder.addRoute(ipIncl.getPrefix());
            } catch (UnknownHostException|IllegalArgumentException ia) {
                VpnStatus.logError(getString(R.string.route_rejected) + ipIncl + " " + ia.getLocalizedMessage());
            }
        }
        for(IpAddress ipExcl: routes.getNetworks(false))
        {
            try {
                builder.excludeRoute(ipExcl.getPrefix());
            } catch (UnknownHostException|IllegalArgumentException ia) {
                VpnStatus.logError(getString(R.string.route_rejected) + ipExcl + " " + ia.getLocalizedMessage());
            }
        }
    }

    private void installRoutesPostiveOnly(Builder builder, Collection<IpAddress> positiveIPv4Routes, Collection<IpAddress> positiveIPv6Routes) {
        IpAddress multicastRange = new IpAddress(new CIDRIP("224.0.0.0", 3), true);

        for (IpAddress route : positiveIPv4Routes) {
            try {
                if (multicastRange.containsNet(route))
                    VpnStatus.logDebug(R.string.ignore_multicast_route, route.toString());
                else
                    builder.addRoute(route.getIPv4Address(), route.networkMask);
            } catch (IllegalArgumentException ia) {
                VpnStatus.logError(getString(R.string.route_rejected) + route + " " + ia.getLocalizedMessage());
            }
        }

        for (IpAddress route6 : positiveIPv6Routes) {
            try {
                builder.addRoute(route6.getIPv6Address(), route6.networkMask);
            } catch (IllegalArgumentException ia) {
                VpnStatus.logError(getString(R.string.route_rejected) + route6 + " " + ia.getLocalizedMessage());
            }
        }
    }

    private void setHttpProxy(Builder builder, TunConfig tc) {
        if (tc.mProxyInfo != null && Build.VERSION.SDK_INT >= 29) {
            builder.setHttpProxy(tc.mProxyInfo);
        } else if (tc.mProxyInfo != null) {
            VpnStatus.logWarning("HTTP Proxy needs Android 10 or later.");
        }
    }

    private boolean isLockdownEnabledCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            return isLockdownEnabled();
        } else {
            /* We cannot determine this, return false */
            return false;
        }

    }

    private void allowAllAFFamilies(Builder builder) {
        builder.allowFamily(OsConstants.AF_INET);
        builder.allowFamily(OsConstants.AF_INET6);
    }

    private void addLocalNetworksToRoutes(TunConfig tc) {
        for (String net : NetworkUtils.getLocalNetworks(this, false)) {
            String[] netparts = net.split("/");
            String ipAddr = netparts[0];
            int netMask = Integer.parseInt(netparts[1]);
            if (ipAddr.equals(tc.mLocalIP.mIp))
                continue;

            if(mProfile.mAllowLocalLAN)
                tc.mRoutes.addIP(new CIDRIP(ipAddr, netMask), false);
        }

        if (mProfile.mAllowLocalLAN) {
            for (String net : NetworkUtils.getLocalNetworks(this, true)) {
                addRoutev6(net, false);
                ;
            }
        }
    }

    private void setAllowedVpnPackages(Builder builder) {
        boolean profileUsesOrBot = false;

        for (Connection c : mProfile.mConnections) {
            if (c.mProxyType == Connection.ProxyType.ORBOT)
                profileUsesOrBot = true;
        }

        if (profileUsesOrBot)
            VpnStatus.logDebug("VPN Profile uses at least one server entry with Orbot. Setting up VPN so that OrBot is not redirected over VPN.");


        boolean atLeastOneAllowedApp = false;

        if (mProfile.mAllowedAppsVpnAreDisallowed && profileUsesOrBot) {
            try {
                builder.addDisallowedApplication(ORBOT_PACKAGE_NAME);
            } catch (PackageManager.NameNotFoundException e) {
                VpnStatus.logDebug("Orbot not installed?");
            }
        }

        for (String pkg : mProfile.mAllowedAppsVpn) {
            try {
                if (mProfile.mAllowedAppsVpnAreDisallowed) {
                    // v1.0.88 — never exclude THIS app from its own tunnel.
                    //
                    // v1.0.47 (§1.6.40) already skips the app's own package at
                    // the two builders that were failing on device then
                    // (`SoftEtherVpnService.buildTun` and
                    // `IPTerminal.addExcludedAppRules`), but this third
                    // application point was never covered. The app also seeded
                    // itself into `excluded_apps` ("always exclude self, hidden
                    // from user"), so on OpenVPN the VPN's allowed UID set
                    // omitted the app's own UID and every collector request
                    // bound to that network failed with `Connection reset` —
                    // i.e. the server list could not be updated over OpenVPN
                    // while it updated fine over MS-SSTP.
                    //
                    // Skipping only self keeps every user exclusion intact.
                    if (pkg.equals(getPackageName())) {
                        VpnStatus.logDebug("Ignoring self-exclusion: " + pkg);
                        continue;
                    }
                    builder.addDisallowedApplication(pkg);
                } else {
                    if (!(profileUsesOrBot && pkg.equals(ORBOT_PACKAGE_NAME))) {
                        builder.addAllowedApplication(pkg);
                        atLeastOneAllowedApp = true;
                    }
                }
            } catch (PackageManager.NameNotFoundException e) {
                mProfile.mAllowedAppsVpn.remove(pkg);
                VpnStatus.logInfo(R.string.app_no_longer_exists, pkg);
            }
        }

        if (!mProfile.mAllowedAppsVpnAreDisallowed && !atLeastOneAllowedApp) {
            VpnStatus.logDebug(R.string.no_allowed_app, getPackageName());
            try {
                builder.addAllowedApplication(getPackageName());
            } catch (PackageManager.NameNotFoundException e) {
                VpnStatus.logError("This should not happen: " + e.getLocalizedMessage());
            }
        }

        if (mProfile.mAllowedAppsVpnAreDisallowed) {
            VpnStatus.logDebug(R.string.disallowed_vpn_apps_info, TextUtils.join(", ", mProfile.mAllowedAppsVpn));
        } else {
            VpnStatus.logDebug(R.string.allowed_vpn_apps_info, TextUtils.join(", ", mProfile.mAllowedAppsVpn));
        }

        if (mProfile.mAllowAppVpnBypass) {
            builder.allowBypass();
            VpnStatus.logDebug("Apps may bypass VPN");
        }
    }

    public void addDNS(String dns) {
        tunConfig.mDnslist.add(dns);
    }

    public void addDNS(String dns, int port) {
        if (port != 0 && port != 53)
        {
            VpnStatus.logInfo(R.string.dnsserver_ignore_port, port, dns);
        }
        tunConfig.mDnslist.add(dns);
    }


    public void addSearchDomain(String domain) {
        tunConfig.mSearchDomainList.add(domain);
    }

    /**
     * Route that is always included, used by the v3 core
     */
    public void addRoute(CIDRIP route, boolean include) {
        tunConfig.mRoutes.addIP(route, include);
    }

    public boolean addHttpProxy(String proxy, int port) {
        try {
            tunConfig.mProxyInfo = ProxyInfo.buildDirectProxy(proxy, port);
        } catch (Exception e) {
            VpnStatus.logError("Could not set proxy" + e.getLocalizedMessage());
            return false;
        }
        return true;
    }

    public void addRoute(String dest, String mask, String gateway, String device) {
        CIDRIP route = new CIDRIP(dest, mask);
        boolean include = isAndroidTunDevice(device);

        IpAddress gatewayIP = new IpAddress(new CIDRIP(gateway, 32), false);

        if (tunConfig.mLocalIP == null) {
            VpnStatus.logError("Local IP address unset and received. Neither pushed server config nor local config specifies an IP addresses. Opening tun device is most likely going to fail.");
            return;
        }
        IpAddress localNet = new IpAddress(tunConfig.mLocalIP, true);
        if (localNet.containsNet(gatewayIP))
            include = true;

        if (gateway != null &&
                (gateway.equals("255.255.255.255") || gateway.equals(mRemoteGW)))
            include = true;


        if (route.len == 32 && !mask.equals("255.255.255.255")) {
            VpnStatus.logWarning(R.string.route_not_cidr, dest, mask);
        }

        if (route.normalise())
            VpnStatus.logWarning(R.string.route_not_netip, dest, route.len, route.mIp);

        tunConfig.mRoutes.addIP(route, include);
    }

    public void addRoutev6(String network, String device) {
        // Tun is opened after ROUTE6, no device name may be present
        boolean included = isAndroidTunDevice(device);
        addRoutev6(network, included);
    }

    public void addRoutev6(String network, boolean included) {
        String[] v6parts = network.split("/");

        try {
            Inet6Address ip = (Inet6Address) InetAddress.getAllByName(v6parts[0])[0];
            int mask = Integer.parseInt(v6parts[1]);
            tunConfig.mRoutesv6.addIPv6(ip, mask, included);

        } catch (UnknownHostException e) {
            VpnStatus.logException(e);
        }


    }

    private boolean isAndroidTunDevice(String device) {
        return device != null &&
                (device.startsWith("tun") || "(null)".equals(device) || VPNSERVICE_TUN.equals(device));
    }

    public void setMtu(int mtu) {
        tunConfig.mMtu = mtu;
    }

    public void setLocalIP(CIDRIP cdrip) {
        tunConfig.mLocalIP = cdrip;
    }

    public void setLocalIP(String local, String netmask, int mtu, String mode) {
        tunConfig.mLocalIP = new CIDRIP(local, netmask);
        tunConfig.mMtu = mtu;
        mRemoteGW = null;

        long netMaskAsInt = CIDRIP.getInt(netmask);

        if (tunConfig.mLocalIP.len == 32 && !netmask.equals("255.255.255.255")) {
            // get the netmask as IP

            int masklen;
            long mask;
            if ("net30".equals(mode)) {
                masklen = 30;
                mask = 0xfffffffc;
            } else {
                masklen = 31;
                mask = 0xfffffffe;
            }

            // Netmask is Ip address +/-1, assume net30/p2p with small net
            if ((netMaskAsInt & mask) == (tunConfig.mLocalIP.getInt() & mask)) {
                tunConfig.mLocalIP.len = masklen;
            } else {
                tunConfig.mLocalIP.len = 32;
                if (!"p2p".equals(mode))
                    VpnStatus.logWarning(R.string.ip_not_cidr, local, netmask, mode);
            }
        }
        if (("p2p".equals(mode) && tunConfig.mLocalIP.len < 32) || ("net30".equals(mode) && tunConfig.mLocalIP.len < 30)) {
            VpnStatus.logWarning(R.string.ip_looks_like_subnet, local, netmask, mode);
        }


        /* Workaround for Lollipop and higher, it does not route traffic to the VPNs own network mask */
        if (tunConfig.mLocalIP.len <= 31) {
            CIDRIP interfaceRoute = new CIDRIP(tunConfig.mLocalIP.mIp, tunConfig.mLocalIP.len);
            interfaceRoute.normalise();
            addRoute(interfaceRoute, true);
        }


        // Configurations are sometimes really broken...
        mRemoteGW = netmask;
    }

    public void setLocalIPv6(String ipv6addr) {
        tunConfig.mLocalIPv6 = ipv6addr;
    }

    private void triggerDisconnectNotification() {
        String channelId = NOTIFICATION_CHANNEL_ERROR_ID;
        NotificationManager mNotificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        if (!mShowDisconnectNotifications) {
            mNotificationManager.cancel(NOTIFICATION_CHANNEL_ERROR_ID.hashCode());
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel chan = new NotificationChannel(channelId,
                    getString(R.string.openvpn_channel_name_error), NotificationManager.IMPORTANCE_HIGH);
            chan.setDescription(getString(R.string.openvpn_channel_description_error));
            chan.enableVibration(true);
            chan.setVibrationPattern(new long[]{0, 250, 250, 250});
            
            // Set sound
            Uri soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION);
            chan.setSound(soundUri, new android.media.AudioAttributes.Builder()
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .setUsage(android.media.AudioAttributes.USAGE_NOTIFICATION)
                    .build());
            
            mNotificationManager.createNotificationChannel(chan);
        }

        NotificationCompat.Builder builder = new NotificationCompat.Builder(this, channelId)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(getString(R.string.notifcation_title_notconnect))
                .setContentText(getString(R.string.openvpn_notification_disconnected_error))
                .setPriority(NotificationCompat.PRIORITY_MAX)
                .setDefaults(Notification.DEFAULT_ALL)
                .setVibrate(new long[]{0, 250, 250, 250})
                .setAutoCancel(true)
                .setContentIntent(getContentIntent());

        mNotificationManager.notify(NOTIFICATION_CHANNEL_ERROR_ID.hashCode(), builder.build());
    }

    public void updateState(String state, String logmessage, int resid, ConnectionStatus level, Intent intent) {
        // If the process is not running, ignore any state,
        // Notification should be invisible in this state

        doSendBroadcast(state, level);
        if (mProcessThread == null && !mNotificationAlwaysVisible)
            return;

        String channel = NOTIFICATION_CHANNEL_NEWSTATUS_ID;
        // Display byte count only after being connected

        {
            if (level == LEVEL_CONNECTED) {
                mDisplayBytecount = true;
                mConnecttime = System.currentTimeMillis();
                mWasConnected = true;
                mIsUserDisconnect = false;
                if (!runningOnAndroidTV())
                    channel = NOTIFICATION_CHANNEL_BG_ID;
            } else {
                mDisplayBytecount = false;
                if ((level == ConnectionStatus.LEVEL_NOTCONNECTED || level == ConnectionStatus.LEVEL_AUTH_FAILED)
                        && mWasConnected && !mIsUserDisconnect) {
                    triggerDisconnectNotification();
                    mWasConnected = false;
                }
            }

            // Other notifications are shown,
            // This also mean we are no longer connected, ignore bytecount messages until next
            // CONNECTED
            // Does not work :(
            showNotification(VpnStatus.getLastCleanLogMessage(this),
                    VpnStatus.getLastCleanLogMessage(this), channel, 0, level, intent);

        }
    }

    @Override
    public void setConnectedVPN(String uuid) {
    }

    private void doSendBroadcast(String state, ConnectionStatus level) {
        Intent vpnstatus = new Intent();
        vpnstatus.setAction("de.blinkt.openvpn.VPN_STATUS");
        vpnstatus.putExtra("status", level.toString());
        vpnstatus.putExtra("detailstatus", state);
        sendBroadcast(vpnstatus, permission.ACCESS_NETWORK_STATE);
    }

    @Override
    public void updateByteCount(long in, long out, long diffIn, long diffOut) {
        TotalTraffic.calcTraffic(this, in, out, diffIn, diffOut);
        if (mDisplayBytecount && mDisplaySpeed) {
            String netstat = String.format(getString(R.string.statusline_bytecount),
                    humanReadableByteCount(in, false, getResources()),
                    humanReadableByteCount(diffIn / OpenVPNManagement.mBytecountInterval, true, getResources()),
                    humanReadableByteCount(out, false, getResources()),
                    humanReadableByteCount(diffOut / OpenVPNManagement.mBytecountInterval, true, getResources()));


            showNotification(netstat, null, NOTIFICATION_CHANNEL_BG_ID, mConnecttime, LEVEL_CONNECTED, null);
        }

    }

    @Override
    public boolean handleMessage(Message msg) {
        Runnable r = msg.getCallback();
        if (r != null) {
            r.run();
            return true;
        } else {
            return false;
        }
    }

    public OpenVPNManagement getManagement() {
        return mManagement;
    }

    public String getTunReopenStatus() {
        String currentConfiguration = getTunConfigString(tunConfig);
        if (currentConfiguration.equals(getTunConfigString(mLastTunCfg))) {
            return "NOACTION";
        } else {
            return "OPEN_BEFORE_CLOSE";
        }
    }

    public void requestInputFromUser(int resid, String needed) {
        VpnStatus.updateStateString("NEED", "need " + needed, resid, LEVEL_WAITING_FOR_USER_INPUT);
        showNotification(getString(resid), getString(resid), NOTIFICATION_CHANNEL_NEWSTATUS_ID, 0, LEVEL_WAITING_FOR_USER_INPUT, null);
    }


    private Intent getWebAuthIntent(String url, Notification.Builder nbuilder)
    {
        int reason = R.string.openurl_requested;
        nbuilder.setContentTitle(getString(reason));
        nbuilder.setContentText(url);

        Intent intent = new Intent(Intent.ACTION_VIEW);
        intent.setData(Uri.parse(url));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        return intent;
    }

    public void trigger_sso(String info) {
        String method = info.split(":", 2)[0];

        NotificationManager mNotificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);

        Notification.Builder nbuilder = new Notification.Builder(this);
        nbuilder.setAutoCancel(true);
        int icon = android.R.drawable.ic_dialog_info;
        nbuilder.setSmallIcon(icon);

        Intent intent;
        int reason;

        switch (method) {
            case "OPEN_URL": {
                reason = R.string.openurl_requested;
                String url = info.split(":", 2)[1];
                intent = getWebAuthIntent(url, nbuilder);

                break;
            }
            case "WEB_AUTH": {
                reason = R.string.openurl_requested;
                String[] parts = info.split(":", 3);
                if (parts.length < 3) {
                    VpnStatus.logError("WEB_AUTH method with invalid argument found");
                    return;
                }
                String url = parts[2];
                String[] flags = parts[1].split(",");
                boolean external = false;
                for (String flag : flags) {
                    if (flag.equals("external")) {
                        external = true;
                        break;
                    }
                }

                intent = getWebAuthIntent(url, nbuilder);
                break;
            }
            case "CR_TEXT":
                String challenge = info.split(":", 2)[1];
                reason = R.string.crtext_requested;
                nbuilder.setContentTitle(getString(reason));
                nbuilder.setContentText(challenge);

                intent = new Intent();
                intent.setComponent(new ComponentName(this, getPackageName() + ".activities.CredentialsPopup"));

                intent.putExtra(EXTRA_CHALLENGE_TXT, challenge);

                break;
            default:
                VpnStatus.logError("Unknown SSO method found: " + method);
                return;
        }

        // updateStateString trigger the notification of the VPN to be refreshed, save this intent
        // to have that notification also this intent to be set
        PendingIntent pIntent = PendingIntent.getActivity(this, 0, intent, PendingIntent.FLAG_IMMUTABLE);

        VpnStatus.updateStateString("USER_INPUT", "waiting for user input", reason, LEVEL_WAITING_FOR_USER_INPUT, intent);

        nbuilder.setContentIntent(pIntent);

        jbNotificationExtras(PRIORITY_MAX, nbuilder);
        lpNotificationExtras(nbuilder, Notification.CATEGORY_STATUS);

        String channel = NOTIFICATION_CHANNEL_USERREQ_ID;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            //noinspection NewApi
            nbuilder.setChannelId(channel);
        }

        @SuppressWarnings("deprecation")
        Notification notification = nbuilder.getNotification();


        int notificationId = channel.hashCode();

        mNotificationManager.notify(notificationId, notification);
    }

    void receiveAccMessage(AccMessage accMessage) {
        if (!mProfile.mDpc1protocol) {
            VpnStatus.logInfo("Received app custom control message but support disabled in profile");
            return;
        }

        if (accMessage.getProtocol().equals("internal:supported_protocols"))
        {
            VpnStatus.logDebug("Server reports following app custom protocols to be supported: " + new String(accMessage.getMessage()));
            return;
        }

        AccMessage response = accReceiver.processMessage(accMessage);
        OpenVPNManagement management = mManagement;
        if (response != null && management != null) {
            management.sendAccMessage(response);
        }
    }
}
