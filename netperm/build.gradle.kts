plugins { alias(libs.plugins.android.library) }

// Contains ONLY the INTERNET permission. :app depends on it only when an activation backend is configured (or in the Play edition).
android {
    namespace = "com.smartmanager.netperm"
    compileSdk = 36
    defaultConfig { minSdk = 26 }
}
