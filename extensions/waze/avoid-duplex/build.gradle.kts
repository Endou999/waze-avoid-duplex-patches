extension {
    name = "extensions/waze/avoid-duplex.mpe"
}

android {
    namespace = "io.github.endou999.waze.extension.duplex"

    compileSdk = 36

    defaultConfig {
        minSdk = 26
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
