plugins {
    id("com.android.library") version "9.1.1"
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


dependencies {
    implementation("androidx.annotation:annotation:1.9.1")
}
