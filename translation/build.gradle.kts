plugins {
    alias(mihonx.plugins.android.library)
    alias(mihonx.plugins.compose)
    alias(mihonx.plugins.spotless)

    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.metro)
}

android {
    namespace = "eu.kanade.tachiyomi.translation"

    defaultConfig {
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll(
            "-opt-in=androidx.compose.animation.ExperimentalAnimationApi",
            "-opt-in=androidx.compose.foundation.ExperimentalFoundationApi",
            "-opt-in=androidx.compose.foundation.layout.ExperimentalLayoutApi",
            "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            "-opt-in=androidx.compose.ui.ExperimentalComposeUiApi",
            "-opt-in=kotlinx.coroutines.ExperimentalCoroutinesApi",
            "-opt-in=kotlinx.coroutines.FlowPreview",
            "-opt-in=kotlinx.serialization.ExperimentalSerializationApi",
        )
    }
}

dependencies {
    implementation(projects.core.common)
    implementation(projects.sourceApi)
    implementation(projects.domain)
    implementation(projects.i18n)
    implementation(projects.i18nSy)
    implementation(projects.presentationCore)
    implementation(projects.icons.materialSymbols)
    implementation(projects.iconsSy.materialSymbols)
    implementation(projects.iconsSy.customMaterialSymbols)
    implementation(projects.core.metro)

    implementation(libs.bundles.kotlinx.coroutines)
    implementation(libs.bundles.serialization)
    implementation(libs.bundles.okhttp)
    implementation(libs.okhttp.sse)
    implementation(libs.androidx.work)
    implementation(libs.bundles.androidx.lifecycle)
    implementation(libs.unifile)

    implementation(libs.metro.runtime)
    implementation(libs.injekt)

    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.uiUtil)
    implementation(libs.voyager.navigator)
    implementation(libs.reorderable)
    // QR scanner for pairing: the app already ships it (SY sync), no Play services needed
    implementation(sylibs.zxing.android.embedded)
    implementation(libs.androidx.activity.compose)

    testImplementation(libs.bundles.test)
    testRuntimeOnly(libs.junit.platform.launcher)

    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.androidx.test.espresso.core)
}
