// AirPlay receiver protocol + server: vendored from java-airplay (MIT, see LICENSE-java-airplay),
// adapted for Android (NIO only, no JmDNS: the app advertises via NsdManager). ALAC decoder from
// Peter McQuillan's Java port (BSD, see LICENSE-alac).
plugins { id("com.android.library") }

android {
    namespace = "com.github.serezhka.airplay"
    compileSdk = 35
    defaultConfig { minSdk = 26 }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }
    packaging { resources { excludes += setOf("META-INF/INDEX.LIST", "META-INF/io.netty.versions.properties") } }
}
dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.3")
    compileOnly("org.projectlombok:lombok:1.18.36")
    annotationProcessor("org.projectlombok:lombok:1.18.36")
    api("org.slf4j:slf4j-api:2.0.16")
    implementation("com.googlecode.plist:dd-plist:1.30")
    implementation("net.i2p.crypto:eddsa:0.3.0")
    implementation("org.whispersystems:curve25519-java:0.5.0")
    implementation("io.lindstrom:m3u8-parser:0.30")
    implementation("io.netty:netty-codec-http:4.2.20.Final")
    implementation("io.netty:netty-handler:4.2.20.Final")
}

dependencies {
    testImplementation("junit:junit:4.13.2")
    testCompileOnly("org.projectlombok:lombok:1.18.36")
}
