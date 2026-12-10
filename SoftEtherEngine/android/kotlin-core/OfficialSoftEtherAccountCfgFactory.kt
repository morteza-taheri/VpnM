package vn.unlimit.softether.engine

/**
 * Narrow boundary matching the official Android SeNative CFG/crypto JNI methods.
 *
 * The production implementation must delegate directly to the pinned upstream
 * nativeCfgDefault/nativeCfgParse/nativeCfgCompose/nativeHashPassword/
 * nativeEncryptPassword methods. No local CFG or password-crypto substitute
 * belongs behind this interface.
 */
internal interface OfficialSoftEtherCfgNativeApi {
    fun nativeCfgDefault(accountName: String): String
    fun nativeCfgParse(cfg: String): Array<String>?
    fun nativeCfgCompose(triples: Array<String>): String
    fun nativeHashPassword(username: String, password: String): String
    fun nativeEncryptPassword(password: String): String
}

/**
 * Orchestrates the pure mapper with the official native CFG implementation.
 *
 * This class deliberately does not load JNI or initialize Cedar. Its caller
 * must provide an API backed by the already initialized official runtime.
 */
internal class OfficialSoftEtherAccountCfgFactory(
    private val native: OfficialSoftEtherCfgNativeApi
) {
    fun create(
        accountName: String,
        input: OfficialAccountCfgInput
    ): String {
        require(accountName.isNotBlank()) { "Account name is required" }
        val defaultCfg = native.nativeCfgDefault(accountName)
        require(defaultCfg.isNotBlank()) { "Official default CFG creation failed" }
        val triples = parseRequired(defaultCfg, "official default CFG")
        return mapAndCompose(triples, input)
    }

    /** Applies VpnM-owned settings to an imported official CFG without losing unknown fields. */
    fun updateImported(
        importedCfg: String,
        input: OfficialAccountCfgInput
    ): String {
        require(importedCfg.isNotBlank()) { "Imported account CFG is empty" }
        val triples = parseRequired(importedCfg, "imported account CFG")
        return mapAndCompose(triples, input)
    }

    private fun parseRequired(cfg: String, description: String): Array<String> {
        val triples = native.nativeCfgParse(cfg)
            ?: throw IllegalArgumentException("Official parser rejected $description")
        require(triples.isNotEmpty() && triples.size % 3 == 0) {
            "Official parser returned malformed $description triples"
        }
        return triples
    }

    private fun mapAndCompose(
        defaultTriples: Array<String>,
        input: OfficialAccountCfgInput
    ): String = OfficialSoftEtherAccountCfgMapper.compose(
        defaultTriples = defaultTriples,
        input = input,
        hashPassword = native::nativeHashPassword,
        encryptPassword = native::nativeEncryptPassword,
        composeCfg = native::nativeCfgCompose
    )
}
