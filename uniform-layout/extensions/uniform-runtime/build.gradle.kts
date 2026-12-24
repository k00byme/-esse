extension {
    name = "extensions/uniform-runtime/uniform-runtime.mpe"
}

android {
    namespace = "app.keyboard.layout.runtime"
    compileSdk = 36

    defaultConfig { minSdk = 26 }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
