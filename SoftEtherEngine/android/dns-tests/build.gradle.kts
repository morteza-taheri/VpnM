plugins {
    id("org.jetbrains.kotlin.jvm") version "2.4.21"
}

kotlin { jvmToolchain(21) }

sourceSets {
    main {
        kotlin.srcDir("../kotlin-core")
        kotlin.srcDir("../../../SoftEtherClient/src/main/java/vn/unlimit/softether/engine")
    }
    test { kotlin.srcDir("src/test/kotlin") }
}

dependencies { testImplementation(kotlin("test-junit5"))
    testRuntimeOnly("org.junit.jupiter:junit-jupiter-engine:5.12.2") }

tasks.test { useJUnitPlatform() }
