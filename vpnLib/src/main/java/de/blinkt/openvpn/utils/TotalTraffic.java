package de.blinkt.openvpn.utils;

import android.content.Context;
import android.content.Intent;

import java.util.ArrayList;
import java.util.List;

import de.blinkt.openvpn.core.OpenVPNService;

public class TotalTraffic {

    private static final Object TRAFFIC_LOCK = new Object();

    public static final String TRAFFIC_ACTION = "traffic_action";

    public static final String DOWNLOAD_ALL = "download_all";
    public static final String DOWNLOAD_SESSION = "download_session";
    public static final String UPLOAD_ALL = "upload_all";
    public static final String UPLOAD_SESSION = "upload_session";

    public static long inTotal;
    public static long outTotal;

    public static void calcTraffic(Context context, long in, long out, long diffIn, long diffOut) {
        // Broadcast delivery is external work and must not run under the counter lock.
        List<String> totalTraffic = getTotalTraffic(context, diffIn, diffOut);
        Intent traffic = new Intent();
        traffic.setAction(TRAFFIC_ACTION);
        traffic.putExtra(DOWNLOAD_ALL, totalTraffic.get(0));
        traffic.putExtra(DOWNLOAD_SESSION, OpenVPNService.humanReadableByteCount(in, false, context.getResources()));
        traffic.putExtra(UPLOAD_ALL, totalTraffic.get(1));
        traffic.putExtra(UPLOAD_SESSION, OpenVPNService.humanReadableByteCount(out, false, context.getResources()));
        context.sendBroadcast(traffic);
    }

    public static List<String> getTotalTraffic(Context context) {
        return getTotalTraffic(context, 0, 0);
    }

    public static List<String> getTotalTraffic(Context context, long in, long out) {
        synchronized (TRAFFIC_LOCK) {
            List<String> totalTraffic = new ArrayList<String>();
            if (inTotal == 0)
                inTotal = Math.max(0L, PropertiesService.getDownloaded(context));
            if (outTotal == 0)
                outTotal = Math.max(0L, PropertiesService.getUploaded(context));
            inTotal = saturatedAdd(inTotal, in);
            outTotal = saturatedAdd(outTotal, out);
            // Persist every byte-count update to survive process death/restart.
            PropertiesService.setDownloaded(context, inTotal);
            PropertiesService.setUploaded(context, outTotal);
            totalTraffic.add(OpenVPNService.humanReadableByteCount(inTotal, false, context.getResources()));
            totalTraffic.add(OpenVPNService.humanReadableByteCount(outTotal, false, context.getResources()));
            return totalTraffic;
        }
    }

    private static long saturatedAdd(long current, long delta) {
        long left = Math.max(0L, current);
        long right = Math.max(0L, delta);
        return Long.MAX_VALUE - left < right ? Long.MAX_VALUE : left + right;
    }

    /**
     * Repairs a stale lifetime value using the persisted current-day total as a
     * lower bound. This covers traffic recorded by DailyTraffic before a process
     * was killed while the older OpenVPN implementation had not persisted its
     * in-memory lifetime counter yet. The non-OpenVPN amount is subtracted by the
     * caller so bytes are not counted twice.
     */
    public static void ensureAtLeast(Context context, long minimumIn, long minimumOut) {
        synchronized (TRAFFIC_LOCK) {
            if (inTotal == 0L) inTotal = Math.max(0L, PropertiesService.getDownloaded(context));
            if (outTotal == 0L) outTotal = Math.max(0L, PropertiesService.getUploaded(context));
            long correctedIn = Math.max(inTotal, Math.max(0L, minimumIn));
            long correctedOut = Math.max(outTotal, Math.max(0L, minimumOut));
            if (correctedIn != inTotal || correctedOut != outTotal) {
                inTotal = correctedIn;
                outTotal = correctedOut;
                PropertiesService.setDownloaded(context, inTotal);
                PropertiesService.setUploaded(context, outTotal);
            }
        }
    }

    public static void saveTotal(Context context) {
        synchronized (TRAFFIC_LOCK) {
            PropertiesService.setDownloaded(context, Math.max(0L, inTotal));
            PropertiesService.setUploaded(context, Math.max(0L, outTotal));
        }
    }

    public static void clearTotal(Context context) {
        synchronized (TRAFFIC_LOCK) {
            inTotal = 0L;
            outTotal = 0L;
            PropertiesService.setDownloaded(context, 0L);
            PropertiesService.setUploaded(context, 0L);
        }
    }
}
