package vn.unlimit.vpngate.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import androidx.room.RawQuery
import androidx.sqlite.db.SupportSQLiteQuery
import vn.unlimit.vpngate.models.VPNGateItem

@Dao
interface VPNGateItemDao {
    @Query("SELECT * FROM vpngateitem")
    fun getAll(): List<VPNGateItem>

    @RawQuery
    fun filterAndSort(query: SupportSQLiteQuery): List<VPNGateItem>

    @Insert
    fun insertAll(vararg vpnGateItem: VPNGateItem)

    @Query("DELETE FROM vpngateitem")
    fun deleteAll()

    /** Remove VPN Gate rows whose published country is Russia. */
    @Query("DELETE FROM vpngateitem WHERE UPPER(COALESCE(countryShort, '')) IN ('RU', 'RUS') OR LOWER(COALESCE(countryLong, '')) = 'russia'")
    fun deleteRussianServers(): Int


    @Query("SELECT COUNT(hostName) FROM vpngateitem")
    fun count(): Int

    /**
     * How many stored servers carry an OpenVPN profile — either the profile
     * bytes themselves, or the download identifiers that make one obtainable.
     *
     * Used to tell a healthy list from one whose profiles are missing, so a
     * degraded download cannot replace a connectable list.
     *
     * The identifiers keep their version-12 column names (`openVpnSid`,
     * `openVpnHid`); see [vn.unlimit.vpngate.models.VPNGateItem] for why the
     * Kotlin property names differ. The host column is not required here: a
     * descriptor without it still resolves to `<hostName>.opengw.net`.
     */
    @Query("SELECT COUNT(hostName) FROM vpngateitem WHERE (openVpnConfigData IS NOT NULL AND openVpnConfigData != '') OR (openVpnSid IS NOT NULL AND openVpnSid != '' AND openVpnHid IS NOT NULL AND openVpnHid != '')")
    fun countWithOpenVpnConfig(): Int

    @Query("SELECT * FROM vpngateitem WHERE hostName = :hostName LIMIT 1")
    suspend fun getByHostName(hostName: String): VPNGateItem?

    @Query(
        "SELECT * FROM vpngateitem " +
            "WHERE (:ip != '' AND ip = :ip) " +
            "OR (:hostName != '' AND LOWER(hostName) = LOWER(:hostName)) " +
            "LIMIT 1",
    )
    suspend fun findByIpOrHost(ip: String, hostName: String): VPNGateItem?

    /** Persist a profile fetched on demand without replacing the server dataset. */
    @Query("UPDATE vpngateitem SET openVpnConfigData = :profile WHERE hostName = :hostName")
    suspend fun updateOpenVpnConfig(hostName: String, profile: String): Int

    /**
     * Atomically swap the stored dataset.
     *
     * Stage 2F-A (E-1): [hostName] is the primary key but the collector merges
     * on IP, so a feed can contain one hostname on two addresses. `insertAll`
     * aborts on a duplicate key, which would fail the entire transactional
     * replacement and leave the store half-written. The rows are therefore
     * collapsed to one per Room identity first — deterministically, and by a
     * documented policy (see [VPNGateItem.dedupeForStorage]) — so a duplicate
     * can never cost the user a whole refresh. The updater deduplicates before
     * it gets here as well; this is the last line of defence for any other
     * caller of this method.
     */
    @androidx.room.Transaction
    fun replaceAll(items: List<VPNGateItem>) {
        if (items.isEmpty()) return
        val unique = VPNGateItem.dedupeForStorage(items)
        deleteAll()
        insertAll(*unique.toTypedArray())
    }
}