/*
 * Copyright (c) 2012-2016 Arne Schwabe
 * Distributed under the GNU GPL v2 with additional terms. For full terms see the file doc/LICENSE.txt
 */

package de.blinkt.openvpn.core;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.SharedPreferences.Editor;
import android.os.Build;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.Vector;

import de.blinkt.openvpn.VpnProfile;

public class ProfileManager {
    private static final String PREFS_NAME = "VPNList";

    private static final String LAST_CONNECTED_PROFILE = "lastConnectedProfile";
    private static final String TEMPORARY_PROFILE_FILENAME = "temporary-vpn-profile";
    private static ProfileManager instance;

    private static volatile VpnProfile mLastConnectedVpn = null;
    private static volatile VpnProfile tmpprofile = null;
    private HashMap<String, VpnProfile> profiles = new HashMap<>();
    private ProfileManager() {
    }

    private static VpnProfile get(String key) {
        if (tmpprofile != null && tmpprofile.getUUIDString().equals(key))
            return tmpprofile;

        ProfileManager manager = instance;
        if (manager == null)
            return null;
        // Every mutation/replacement of the HashMap is guarded by the manager
        // monitor. Reads must use the same monitor; synchronizing only the
        // collection-returning APIs does not make this direct lookup safe.
        synchronized (manager) {
            return manager.profiles.get(key);
        }
    }

    private synchronized static void checkInstance(Context context) {
        if (instance == null) {
            instance = new ProfileManager();
            ProfileEncryption.initMasterCryptAlias(context);
            instance.loadVPNList(context);
        } else if (!ProfileEncryption.encryptionEnabled()) {
            // Keystore initialization can fail transiently (for example while
            // the device is still locked). Do not make that first failure
            // permanent for the lifetime of this ProfileManager singleton.
            ProfileEncryption.initMasterCryptAlias(context);
            if (ProfileEncryption.encryptionEnabled()) {
                // The initial load may have skipped encrypted entries while
                // the key was unavailable. Load only missing entries so
                // already-loaded or modified in-memory profiles are retained.
                instance.loadMissingVPNProfiles(context);
            }
        }
    }

    synchronized public static ProfileManager getInstance(Context context) {
        checkInstance(context);
        return instance;
    }

    public static void setConntectedVpnProfileDisconnected(Context c) {
        SharedPreferences prefs = Preferences.getDefaultSharedPreferences(c);
        Editor prefsedit = prefs.edit();
        prefsedit.putString(LAST_CONNECTED_PROFILE, null);
        prefsedit.apply();
    }

    /**
     * Sets the profile that is connected (to connect if the service restarts)
     */
    public static void setConnectedVpnProfile(Context c, VpnProfile connectedProfile) {
        SharedPreferences prefs = Preferences.getDefaultSharedPreferences(c);
        Editor prefsedit = prefs.edit();

        prefsedit.putString(LAST_CONNECTED_PROFILE, connectedProfile.getUUIDString());
        prefsedit.apply();
        mLastConnectedVpn = connectedProfile;
    }

    /**
     * Returns the profile that was last connected (to connect if the service restarts)
     */
    public static VpnProfile getLastConnectedProfile(Context c) {
        SharedPreferences prefs = Preferences.getDefaultSharedPreferences(c);

        String lastConnectedProfile = prefs.getString(LAST_CONNECTED_PROFILE, null);
        if (lastConnectedProfile != null)
            return get(c, lastConnectedProfile);
        else
            return null;
    }

    public static void setTemporaryProfile(Context c, VpnProfile tmp) {
        tmp.mTemporaryProfile = true;
        ProfileManager.tmpprofile = tmp;
        tmp.addChangeLogEntry("temporary profile saved");
        saveProfile(c, tmp);
    }

    public static boolean isTempProfile() {
        return mLastConnectedVpn != null && mLastConnectedVpn == tmpprofile;
    }

    /**
     * Enforce the profile-storage preference without silently downgrading
     * sensitive credentials and private keys to plaintext.
     *
     * Package-private for deterministic policy tests.
     */
    static boolean requireEncryptionAvailability(boolean preferEncryption,
                                                  boolean encryptionAvailable) {
        if (preferEncryption && !encryptionAvailable) {
            throw new IllegalStateException(
                    "Profile encryption is enabled but the Android Keystore is unavailable");
        }
        return preferEncryption;
    }

    public static synchronized void saveProfile(Context context, VpnProfile profile) {
        // saveProfile is also called directly for temporary profiles, before
        // the service has had a chance to load one. Initialise the Keystore
        // through the same guarded path used by ProfileManager.get().
        checkInstance(context);
        SharedPreferences prefs = Preferences.getDefaultSharedPreferences(context);
        boolean preferEncryption = prefs.getBoolean("preferencryption", true);
        // SEC-F16: a requested encrypted save must never become plaintext
        // merely because the Android Keystore is unavailable or a previous
        // encrypted write failed. Plaintext is permitted only when the user
        // explicitly disabled profile encryption in preferences.
        boolean useEncryption = requireEncryptionAvailability(
                preferEncryption, ProfileEncryption.encryptionEnabled());

        profile.mVersion += 1;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            profile.addChangeLogEntry("Saving from version " + profile.mVersion +
                    " from process " + Application.getProcessName());
        }
        String filename = profile.getUUID().toString();

        if (profile.mTemporaryProfile)
            filename = TEMPORARY_PROFILE_FILENAME;

        File encryptedFile = useEncryption
                ? context.getFileStreamPath(filename + ".cp") : null;
        File encryptedFileOld = context.getFileStreamPath(filename + ".cpold");

        // Resolve an interrupted replacement by validating the primary file
        // before deciding whether the backup is stale or is the only good copy.
        if (useEncryption) {
            recoverEncryptedProfileFiles(encryptedFile, encryptedFileOld,
                    (file, encrypted) -> instance.readProfileFile(context, file, encrypted));
        }

        String deleteIfExists;
        boolean encryptedWriteStarted = false;
        try {
            FileOutputStream vpnFileOut;
            if (useEncryption) {
                // Keep the old encrypted profile until the replacement stream
                // has been fully serialized and closed (including its GCM tag).
                if (encryptedFile.exists() && !encryptedFile.renameTo(encryptedFileOld)) {
                    throw new IOException("Cannot preserve existing encrypted profile");
                }
                encryptedWriteStarted = true;
                vpnFileOut = ProfileEncryption.getEncryptedVpOutput(context, encryptedFile);
                deleteIfExists = filename + ".vp";
            } else {
                vpnFileOut = context.openFileOutput(filename + ".vp", Activity.MODE_PRIVATE);
                deleteIfExists = filename + ".cp";
            }

            try (ObjectOutputStream vpnFile = new ObjectOutputStream(vpnFileOut)) {
                vpnFile.writeObject(profile);
                vpnFile.flush();
            }

        } catch (IOException | GeneralSecurityException e) {
            if (encryptedWriteStarted)
                restoreEncryptedProfileBackup(encryptedFile, encryptedFileOld);
            VpnStatus.logException("saving VPN profile", e);
            throw new RuntimeException(e);
        } catch (RuntimeException e) {
            if (encryptedWriteStarted)
                restoreEncryptedProfileBackup(encryptedFile, encryptedFileOld);
            throw e;
        }

        // The new encrypted file is complete only after close() succeeds.
        // Keep cleanup/notifications outside the rollback scope: a later
        // notification failure must not delete an already committed profile.
        if (useEncryption && encryptedFileOld.exists() && !encryptedFileOld.delete()) {
            VpnStatus.logInfo("Could not remove previous encrypted profile backup " + encryptedFileOld);
        }

        File delete = context.getFileStreamPath(deleteIfExists);
        if (delete.exists()) {
            //noinspection ResultOfMethodCallIgnored
            delete.delete();
        }
        if (!useEncryption) {
            // A previous interrupted encrypted save may have left a .cpold
            // file. Once the user's explicit plaintext save has committed,
            // remove that backup too or the loader would prefer stale .cpold
            // over the newly written .vp on the next launch.
            File encryptedBackup = context.getFileStreamPath(filename + ".cpold");
            if (encryptedBackup.exists() && !encryptedBackup.delete()) {
                VpnStatus.logError("Could not remove obsolete encrypted profile backup " + encryptedBackup);
            }
        }
        VpnStatus.notifyProfileVersionChanged(profile.getUUIDString(), profile.mVersion, true);
    }

    /**
     * Restore the previous encrypted profile after an interrupted replacement.
     * If no previous file existed, remove the incomplete new ciphertext.
     */
    static void restoreEncryptedProfileBackup(File encryptedFile, File encryptedFileOld) {
        if (encryptedFile == null)
            return;
        if (encryptedFileOld.exists()) {
            if (encryptedFile.exists() && !encryptedFile.delete()) {
                VpnStatus.logError("Could not remove incomplete encrypted profile " + encryptedFile);
                return;
            }
            if (!encryptedFileOld.renameTo(encryptedFile)) {
                VpnStatus.logError("Could not restore encrypted profile backup " + encryptedFileOld);
            }
        } else if (encryptedFile.exists() && !encryptedFile.delete()) {
            VpnStatus.logError("Could not remove incomplete encrypted profile " + encryptedFile);
        }
    }

    public static VpnProfile get(Context context, String profileUUID) {
        return get(context, profileUUID, 0, 10);
    }

    public static VpnProfile get(Context context, String profileUUID, int version, int tries) {
        checkInstance(context);
        VpnProfile profile = get(profileUUID);
        int tried = 0;
        while ((profile == null || profile.mVersion < version) && (tried++ < tries)) {
            try {
                Thread.sleep(100);
            } catch (InterruptedException ignored) {
            }
            instance.loadVPNList(context);
            profile = get(profileUUID);
        }

        if (tried > 5) {
            int ver = profile == null ? -1 : profile.mVersion;
            VpnStatus.logError(String.format(Locale.US, "Used x %d tries to get current version (%d/%d) of the profile", tried, ver, version));
        }
        return profile;
    }

    public static VpnProfile getLastConnectedVpn() {
        return mLastConnectedVpn;
    }

    public static VpnProfile getAlwaysOnVPN(Context context) {
        checkInstance(context);
        SharedPreferences prefs = Preferences.getDefaultSharedPreferences(context);

        String uuid = prefs.getString("alwaysOnVpn", null);
        return get(uuid);

    }

    public static void updateLRU(Context c, VpnProfile profile) {
        profile.mLastUsed = System.currentTimeMillis();
        // LRU does not change the profile, no need for the service to refresh
        if (profile != tmpprofile) {
            profile.addChangeLogEntry("Saved last recently used");
            saveProfile(c, profile);
        }
    }


    public static void notifyProfileVersionChanged(Context c, String uuid, int version) {
        /* The profile has been saved/modified. Potentially on the other process. We might need
         * to reload the profile from storage */

        VpnProfile loadedProfile = get(c, uuid, version, 100);
        if (loadedProfile != null & loadedProfile.mVersion >= version) {
            VpnStatus.notifyProfileVersionChanged(uuid, version, false);
        }
    }

    public synchronized Collection<VpnProfile> getProfiles() {
        return new ArrayList<>(profiles.values());
    }

    public synchronized VpnProfile getProfileByName(String name) {
        for (VpnProfile vpnp : profiles.values()) {
            if (vpnp.getName().equals(name)) {
                return vpnp;
            }
        }
        return null;
    }

    public synchronized void saveProfileList(Context context) {
        SharedPreferences sharedprefs = Preferences.getSharedPreferencesMulti(PREFS_NAME, context);
        Editor editor = sharedprefs.edit();
        /* preference saving might be asynchronous*/
        final HashSet<String> vpn_list = new HashSet<>(profiles.keySet());
        editor.putStringSet("vpnlist", vpn_list);

        // For reasing I do not understand at all
        // Android saves my prefs file only one time
        // if I remove the debug code below :(
        int counter = sharedprefs.getInt("counter", 0);
        editor.putInt("counter", counter + 1);
        editor.apply();
    }

    public synchronized void addProfile(VpnProfile profile) {
        profiles.put(profile.getUUID().toString(), profile);
    }

    /**
     * Checks if a profile has been added deleted since last loading and will update its
     * profiles
     * @param context
     */
    public synchronized void refreshVPNList(Context context)
    {
        SharedPreferences listpref = Preferences.getSharedPreferencesMulti(PREFS_NAME, context);
        Set<String> storedProfiles = listpref.getStringSet("vpnlist", null);
        if (storedProfiles == null)
            return;
        // Never retain or iterate a mutable SharedPreferences-owned set.
        Set<String> vlist = new HashSet<>(storedProfiles);

        for (String vpnentry : vlist) {
            if (!profiles.containsKey(vpnentry))
                loadVpnEntry(context, vpnentry);
        }

        Vector<String> removeUuids = new Vector<>();
        for (String profileuuid:profiles.keySet())
        {
            if (!vlist.contains(profileuuid))
                removeUuids.add(profileuuid);
        }
        for (String uuid: removeUuids)
        {
            profiles.remove(uuid);
        }
    }

    private synchronized void loadVPNList(Context context) {
        profiles = new HashMap<>();
        SharedPreferences listpref = Preferences.getSharedPreferencesMulti(PREFS_NAME, context);
        Set<String> storedProfiles = listpref.getStringSet("vpnlist", null);
        // SharedPreferences explicitly forbids mutating the returned set.
        // Work on a private copy before adding the temporary-profile entry.
        Set<String> vlist = storedProfiles == null
                ? new HashSet<>() : new HashSet<>(storedProfiles);
        // Always try to load the temporary profile
        vlist.add(TEMPORARY_PROFILE_FILENAME);

        for (String vpnentry : vlist) {
            loadVpnEntry(context, vpnentry);
        }
    }

    private synchronized void loadMissingVPNProfiles(Context context) {
        SharedPreferences listpref = Preferences.getSharedPreferencesMulti(PREFS_NAME, context);
        Set<String> storedProfiles = listpref.getStringSet("vpnlist", null);
        if (storedProfiles != null) {
            for (String vpnentry : new HashSet<>(storedProfiles)) {
                if (!profiles.containsKey(vpnentry))
                    loadVpnEntry(context, vpnentry);
            }
        }

        // Temporary profiles are not part of the persisted vpnlist set.
        if (tmpprofile == null)
            loadVpnEntry(context, TEMPORARY_PROFILE_FILENAME);
    }

    interface ProfileFileReader {
        VpnProfile read(File file, boolean encrypted)
                throws IOException, ClassNotFoundException, GeneralSecurityException;
    }

    static void recoverEncryptedProfileFiles(File current, File backup, ProfileFileReader reader) {
        if (!backup.exists())
            return;

        if (current.exists()) {
            boolean currentValid = false;
            try {
                VpnProfile profile = reader.read(current, true);
                currentValid = profile != null && profile.mName != null && profile.getUUID() != null;
            } catch (IOException | ClassNotFoundException | GeneralSecurityException | LinkageError ignored) {
                // A failed primary read is recoverable only if the backup validates.
            }

            if (currentValid) {
                if (!backup.delete() && backup.exists())
                    throw new IllegalStateException("Cannot remove stale encrypted profile backup");
                return;
            }
        }

        // Validate the backup before replacing anything. If it is unreadable,
        // preserve both files and fail rather than destroying possible recovery data.
        try {
            VpnProfile backupProfile = reader.read(backup, true);
            if (backupProfile == null || backupProfile.mName == null || backupProfile.getUUID() == null)
                throw new IllegalStateException("Encrypted profile backup is invalid");
        } catch (IOException | ClassNotFoundException | GeneralSecurityException | LinkageError e) {
            throw new IllegalStateException("Cannot recover encrypted profile backup", e);
        }

        if (current.exists() && !current.delete())
            throw new IllegalStateException("Cannot remove incomplete encrypted profile");
        if (!backup.renameTo(current))
            throw new IllegalStateException("Cannot restore encrypted profile backup");
    }

    static VpnProfile readProfileWithBackup(File encryptedPath, File encryptedPathOld,
                                             File legacyPath, boolean preferEncryption,
                                             ProfileFileReader reader)
            throws IOException, ClassNotFoundException, GeneralSecurityException {
        VpnProfile profile = null;
        Exception loadFailure = null;

        // When the user explicitly opted out of encryption, a completed
        // plaintext save must win over an encrypted backup left by a crash
        // between serialization and backup cleanup.
        if (!preferEncryption && legacyPath.exists()) {
            try {
                profile = reader.read(legacyPath, false);
            } catch (IOException | ClassNotFoundException | GeneralSecurityException e) {
                loadFailure = e;
            }
        }

        if (profile == null && encryptedPath.exists()) {
            try {
                profile = reader.read(encryptedPath, true);
            } catch (IOException | ClassNotFoundException | GeneralSecurityException e) {
                loadFailure = e;
            }
        }

        if (profile == null && encryptedPathOld.exists()) {
            try {
                profile = reader.read(encryptedPathOld, true);
            } catch (IOException | ClassNotFoundException | GeneralSecurityException e) {
                if (loadFailure != null)
                    e.addSuppressed(loadFailure);
                loadFailure = e;
            }
        }

        // With encryption enabled, plaintext is legacy-only and must never
        // bypass a present-but-invalid encrypted profile.
        if (profile == null && preferEncryption
                && !encryptedPath.exists() && !encryptedPathOld.exists()) {
            profile = reader.read(legacyPath, false);
        }

        if (profile == null && loadFailure != null) {
            if (loadFailure instanceof IOException)
                throw (IOException) loadFailure;
            if (loadFailure instanceof ClassNotFoundException)
                throw (ClassNotFoundException) loadFailure;
            if (loadFailure instanceof GeneralSecurityException)
                throw (GeneralSecurityException) loadFailure;
        }
        return profile;
    }


    private VpnProfile readProfileFile(Context context, File file, boolean encrypted)
            throws IOException, ClassNotFoundException, GeneralSecurityException {
        java.io.InputStream input = encrypted
                ? ProfileEncryption.getEncryptedVpInput(context, file)
                : new FileInputStream(file);
        try (ObjectInputStream vpnfile = new ObjectInputStream(input)) {
            return (VpnProfile) vpnfile.readObject();
        }
    }

    private synchronized void loadVpnEntry(Context context, String vpnentry) {
        try {
            File encryptedPath = context.getFileStreamPath(vpnentry + ".cp");
            File encryptedPathOld = context.getFileStreamPath(vpnentry + ".cpold");
            boolean preferEncryption = Preferences.getDefaultSharedPreferences(context)
                    .getBoolean("preferencryption", true);
            VpnProfile vp = readProfileWithBackup(encryptedPath, encryptedPathOld,
                    context.getFileStreamPath(vpnentry + ".vp"), preferEncryption,
                    (file, encrypted) -> readProfileFile(context, file, encrypted));

            if (vp == null || vp.mName == null || vp.getUUID() == null)
                return;

            vp.upgradeProfile();
            if (vpnentry.equals(TEMPORARY_PROFILE_FILENAME)) {
                tmpprofile = vp;
            } else {
                profiles.put(vp.getUUID().toString(), vp);
            }
        } catch (IOException | ClassNotFoundException | GeneralSecurityException
                | LinkageError e) {
            // A corrupt or incompatible entry must not crash the OpenVPN service.
            if (!vpnentry.equals(TEMPORARY_PROFILE_FILENAME))
                VpnStatus.logException("Loading VPN List", e);
        }
    }

    public synchronized void removeProfile(Context context, VpnProfile profile) {
        String vpnentry = profile.getUUID().toString();
        profiles.remove(vpnentry);
        saveProfileList(context);


        // delete both unencrypted and encrypted variants
        String[] extensions = new String[]{".vp", ".cp", ".cpold"};
        for (String ext: extensions)
            context.deleteFile(vpnentry + ext);


        if (mLastConnectedVpn == profile)
            mLastConnectedVpn = null;

    }
}
