plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.0"
}

kotlin { jvmToolchain(21) }

sourceSets {
    main { kotlin.srcDir("../kotlin-core") }
    test { kotlin.srcDir("src/test/kotlin") }
}

dependencies { testImplementation(kotlin("test")) }

tasks.test { useJUnitPlatform() }
