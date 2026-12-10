plugins {
    id("com.android.library") version "9.1.1"
    id("org.jetbrains.kotlin.android") version "2.4.0"
}

android {
    namespace = "vn.unlimit.softether.engine.dnscheck"
    compileSdk = 37

    defaultConfig {
        minSdk = 24
    }

    // Compile the exact production-intended core and Android adapter sources
    // without adding either directory to the VpnM app source sets.
    sourceSets {
        getByName("main") {
            java.srcDirs("../kotlin-core", "../kotlin")
        }
    }
}
