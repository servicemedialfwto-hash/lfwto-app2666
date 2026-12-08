plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "dz.lfwto.app"
    compileSdk = 34
    defaultConfig {
        applicationId = "dz.lfwto.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 3
        versionName = "1.2"
    }
    buildTypes { release { isMinifyEnabled = false } }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}
dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    // Notifications push (gratuit). Inactif tant que google-services.json n'est pas ajoute.
    implementation(platform("com.google.firebase:firebase-bom:33.5.1"))
    implementation("com.google.firebase:firebase-messaging")
}

// Le plugin Google Services n'est active que si le fichier de configuration est present :
// sans lui, l'application se construit et fonctionne exactement comme avant.
if (file("google-services.json").exists()) {
    apply(plugin = "com.google.gms.google-services")
}
