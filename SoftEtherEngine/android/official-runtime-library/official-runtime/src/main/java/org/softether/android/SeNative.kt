package org.softether.android

/**
 * Narrow CFG-only facade for the isolated VpnM official SoftEther runtime.
 *
 * This deliberately does not expose native session/TUN/lifecycle methods yet.
 * Cedar process ownership and session cancellation must be completed first.
 */
object SeNative {
    init {
        System.loadLibrary("vpnm_softether_official")
    }

    external fun nativeCfgDefault(accountName: String): String
    external fun nativeCfgParse(cfg: String): Array<String>?
    external fun nativeCfgCompose(triples: Array<String>): String
    external fun nativeHashPassword(user: String, pass: String): String
    external fun nativeEncryptPassword(pass: String): String
}
