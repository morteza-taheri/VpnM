package vn.unlimit.vpngate.models

import android.os.Build
import android.os.Parcel
import android.os.Parcelable
import androidx.sqlite.db.SimpleSQLiteQuery
import vn.unlimit.vpngate.App
import vn.unlimit.vpngate.db.VPNGateItemDao
import java.util.Locale

/**
 * Created by dongh on 14/01/2018.
 */
class VPNGateConnectionList : Parcelable {
    @JvmField
    var filter: Filter? = null
    var mKeyword: String? = null
    private var data: MutableList<VPNGateConnection>?
    // Resolved lazily: in-memory lists (collector output, unit tests)
    // must work without the Android Application singleton; only the
    // DB-backed sort/filter paths touch the DAO.
    private val vpnGateItemDao: VPNGateItemDao?
        get() = App.instance?.vpnGateItemDao
    private var sortField: String? = null
    private var sortType: Int? = null

    constructor() {
        data = ArrayList()
    }

    private constructor(`in`: Parcel) {
        data = `in`.createTypedArrayList(VPNGateConnection.CREATOR)
    }

    /**
     * Filter connection by keyword
     *
     * @param inKeyword keyword to filter
     * @return
     */
    fun filter(inKeyword: String): VPNGateConnectionList {
        mKeyword = inKeyword
        val result = vpnGateItemDao!!.filterAndSort(buildQuery())
        synchronized(this) {
            clear()
            result.forEach { data!!.add(VPNGateConnection().fromVPNGateItem(it)) }
        }
        return this
    }

    /**
     * Drops the keyword applied by [filter].
     *
     * [advancedFilter] and [sort] rebuild their query from the current
     * [mKeyword], so a keyword left over from an earlier search would silently
     * re-apply itself to every later query on this shared instance. Callers
     * that no longer search must clear it explicitly.
     */
    fun clearKeyword() {
        mKeyword = null
    }

    private fun getFilterQuery(): String {
        if (mKeyword != null) {
            val keyword = mKeyword!!.lowercase(Locale.getDefault()).replace("'", "''")
            return "countryLong LIKE '%$keyword%' OR hostName LIKE '%$keyword%' OR operator LIKE '%$keyword%' OR ip LIKE '%$keyword%'"
        }
        return ""
    }

    private fun getOrderQuery(): String {
        if (sortField == null || sortField!!.isEmpty()) {
            return ""
        }
        sortField = when (sortField) {
            "COUNTRY" -> SortProperty.COUNTRY
            "SPEED" -> SortProperty.SPEED
            "PING" -> SortProperty.PING
            "SCORE" -> SortProperty.SCORE
            "UPTIME" -> SortProperty.UPTIME
            "SESSION" -> SortProperty.SESSION
            else -> sortField
        }
        if (sortType == ORDER.ASC) {
            return " ORDER BY $sortField ASC"
        }
        return " ORDER BY $sortField DESC"
    }

    /**
     * Get ordered list
     *
     * @param property
     * @param type     order type 0 = ASC, 1 = DESC
     * @return
     */
    fun sort(property: String?, type: Int, skipProcessSort: Boolean = false) {
        property.let {
            sortField = property
            sortType = type
            if (skipProcessSort) {
                return
            }
            val sortedData: List<VPNGateItem>? =
                vpnGateItemDao?.filterAndSort(buildQuery())
            synchronized(this) {
                this.clear()
                sortedData!!.forEach { data!!.add(VPNGateConnection().fromVPNGateItem(it)) }
            }
        }
    }

    fun add(vpnGateConnection: VPNGateConnection) {
        synchronized(data!!) { data!!.add(vpnGateConnection) }
    }

    fun clear() {
        synchronized(data!!) { data!!.clear() }
    }

    fun addAll(list: VPNGateConnectionList) {
        synchronized(data!!) { data!!.addAll(list.data!!) }
    }

    fun get(index: Int): VPNGateConnection? {
        // Compose Lazy prefetch may call this on a binder thread while a
        // background refresh runs clear()/add(); guard the read against the
        // concurrent mutation or d[index] throws IndexOutOfBounds.
        val d = data ?: return null
        synchronized(d) {
            return if (index in 0 until d.size) d[index] else null
        }
    }

    fun toList(): List<VPNGateConnection> {
        val d = data ?: return emptyList()
        return synchronized(d) { ArrayList(d) }
    }

    fun size(): Int {
        val d = data ?: return 0
        synchronized(d) { return d.size }
    }

    fun advancedFilter(filter: Filter?): VPNGateConnectionList {
        this.filter = filter
        return advancedFilter()
    }

    private fun getOperator(numberFilterOperator: NumberFilterOperator): String {
        return when (numberFilterOperator) {
            NumberFilterOperator.EQUAL -> "="
            NumberFilterOperator.GREATER -> ">"
            NumberFilterOperator.GREATER_OR_EQUAL -> ">="
            NumberFilterOperator.LESS -> "<"
            NumberFilterOperator.LESS_OR_EQUAL -> "<="
        }
    }

    private fun appendQuery(
        currentQuery: String,
        queryToAppend: String
    ): String {
        var query = currentQuery
        query += "${if (query.isEmpty()) "" else " AND "}$queryToAppend"
        return query
    }

    private fun getWhereQuery(): String {
        var whereQuery = ""
        if (filter?.ping != null) {
            whereQuery = "ping ${getOperator(filter!!.pingFilterOperator)} ${filter!!.ping}"
        }
        if (filter?.speed != null) {
            val speedInMb = filter!!.speed!! * 1024 * 1024
            whereQuery = appendQuery(
                whereQuery,
                "speed ${getOperator(filter!!.speedFilterOperator)} $speedInMb"
            )
        }
        if (filter?.sessionCount != null) {
            whereQuery = appendQuery(
                whereQuery,
                "numVpnSession ${getOperator(filter!!.sessionCountFilterOperator)} ${filter!!.sessionCount}"
            )
        }
        // Protocol switches are alternatives, not cumulative requirements:
        // selecting TCP + UDP means "show either kind", not "must support both".
        val protocolConditions = mutableListOf<String>()
        if (filter?.isShowTCP == true) protocolConditions += "tcpPort > 0"
        if (filter?.isShowUDP == true) protocolConditions += "udpPort > 0"
        if (filter?.isShowL2TP == true && Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            protocolConditions += "isL2TPSupport = 1"
        }
        if (filter?.isShowSSTP == true) protocolConditions += "isSSTPSupport = 1"
        if (filter?.isShowSoftEther == true) {
            protocolConditions += "(seTcpPort > 0 OR seUdpPort > 0 OR seUdpSupported = 1)"
        }
        if (protocolConditions.isNotEmpty()) {
            whereQuery = appendQuery(whereQuery, "(${protocolConditions.joinToString(" OR ")})")
        }
        return whereQuery
    }

    private fun buildQuery(): SimpleSQLiteQuery {
        val selectQuery = "SELECT * FROM vpngateitem"
        var whereQuery = getWhereQuery()
        val filterQuery = getFilterQuery()
        if (filterQuery.isNotEmpty()) {
            whereQuery = if (whereQuery.isNotEmpty()) {
                appendQuery(whereQuery, "($filterQuery)")
            } else {
                filterQuery
            }
        }
        val orderQuery = getOrderQuery()
        if (whereQuery.isNotEmpty()) {
            return SimpleSQLiteQuery("$selectQuery WHERE $whereQuery$orderQuery")
        }
        return SimpleSQLiteQuery("$selectQuery$orderQuery")
    }

    /**
     * Executes filter + keyword + sort in a single SQLite query instead of three
     * sequential full-table deserializations (`advancedFilter` -> `filter` -> `sort`).
     */
    fun queryFilteredAndSorted(
        filter: Filter?,
        keyword: String?,
        sortProperty: String?,
        sortType: Int,
    ): VPNGateConnectionList {
        this.filter = filter
        this.mKeyword = keyword?.takeIf { it.isNotEmpty() }
        this.sortField = sortProperty?.takeIf { it.isNotEmpty() }
        this.sortType = sortType
        val filteredResult: List<VPNGateItem>? = vpnGateItemDao?.filterAndSort(buildQuery())
        val surviving = filteredResult?.let { rows ->
            vn.unlimit.vpngate.repository.DeletedServers.filter(rows) { it.hostName }
        }
        synchronized(this) {
            clear()
            surviving?.forEach {
                data!!.add(VPNGateConnection().fromVPNGateItem(it))
            }
        }
        return this
    }

    fun advancedFilter(): VPNGateConnectionList {
        val filteredResult: List<VPNGateItem>? = vpnGateItemDao?.filterAndSort(buildQuery())
        synchronized(this) {
            clear()
            filteredResult?.forEach {
                data!!.add(VPNGateConnection().fromVPNGateItem(it))
            }
        }
        return this
    }

    override fun describeContents(): Int {
        return 0
    }

    override fun writeToParcel(out: Parcel, flags: Int) {
        out.writeTypedList(data)
    }

    fun toVPNGateItems(): List<VPNGateItem> {
        val vpnGateItems = ArrayList<VPNGateItem>()
        data?.forEach {
            vpnGateItems.add(
                it.toVPNGateItem()
            )
        }
        return vpnGateItems
    }

    fun fromVPNGateItems(vpnGateItems: List<VPNGateItem>): VPNGateConnectionList {
        data?.clear()
        // SERVER-ACTIONS: a user-deleted host is filtered at this single
        // funnel, which every display path (HomeScreen, cache getter) AND the
        // Auto Mode dataset source go through. The persistence boundary in
        // mergeAll/mergeFallback is the other half of the guarantee.
        vn.unlimit.vpngate.repository.DeletedServers
            .filter(vpnGateItems) { it.hostName }
            .forEach {
                data?.add(VPNGateConnection().fromVPNGateItem(it))
            }
        return this
    }

    enum class NumberFilterOperator {
        EQUAL,
        GREATER,
        GREATER_OR_EQUAL,
        LESS,
        LESS_OR_EQUAL
    }

    class Filter {
        var isShowTCP: Boolean = true
        var isShowUDP: Boolean = true
        var isShowL2TP: Boolean = true
        var isShowSSTP: Boolean = true
        var isShowSoftEther: Boolean = true
        /**
         * Quick reachability test filter (not a database column): it is
         * applied in memory by the server list against
         * ServerReachabilityTester results, so [getWhereQuery] ignores it.
         */
        var isReachableOnly: Boolean = false
        /**
         * BLOCK v1.0.82: "only the servers I starred". Not a database column —
         * the favourites live in SharedPreferences, so the list applies this in
         * memory exactly where it already applies the pin.
         */
        var isFavouriteOnly: Boolean = false
        var ping: Int? = null
        var pingFilterOperator: NumberFilterOperator = NumberFilterOperator.LESS_OR_EQUAL
        var speed: Int? = null
        var speedFilterOperator: NumberFilterOperator = NumberFilterOperator.GREATER_OR_EQUAL
        var sessionCount: Int? = null
        var sessionCountFilterOperator: NumberFilterOperator = NumberFilterOperator.LESS_OR_EQUAL
    }

    object ORDER {
        const val ASC: Int = 0
        const val DESC: Int = 1
    }

    object SortProperty {
        const val COUNTRY: String = "countryShort"
        const val SPEED: String = "speed"
        const val PING: String = "ping"
        const val SCORE: String = "score"
        const val UPTIME: String = "uptime"
        const val SESSION: String = "numVpnSession"

        /**
         * Quick reachability test ordering. Not a database column, so the
         * list is ordered in memory (reachable first, then untested, then
         * blocked) instead of through SQL.
         */
        const val REACHABILITY: String = "reachability"
    }


    companion object CREATOR : Parcelable.Creator<VPNGateConnectionList> {
        override fun createFromParcel(`in`: Parcel): VPNGateConnectionList {
            return VPNGateConnectionList(`in`)
        }

        override fun newArray(size: Int): Array<VPNGateConnectionList?> {
            return arrayOfNulls(size)
        }
    }
}
