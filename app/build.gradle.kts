plugins { id("com.android.application"); id("org.jetbrains.kotlin.android") }
android { namespace = "app.doclens"; compileSdk = 36
 defaultConfig { applicationId = "app.doclens"; minSdk = 35; targetSdk = 36; versionCode = 1; versionName = "1.0" }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 packaging { resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}", "META-INF/DEPENDENCIES", "META-INF/LICENSE", "META-INF/NOTICE", "META-INF/LICENSE.txt", "META-INF/NOTICE.txt") }
}
dependencies { implementation("com.tom-roush:pdfbox-android:2.0.27.0"); implementation("androidx.activity:activity:1.10.1"); implementation("com.meta.wearable:mwdat-core:1.1.0"); implementation("com.meta.wearable:mwdat-display:1.1.0"); implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2") }