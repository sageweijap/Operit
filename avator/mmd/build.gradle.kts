import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}
android {
    namespace = "com.ai.assistance.mmd"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        targetSdk = 34

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")

        ndk {
            // ABIs driven by the `operit.abis` Gradle property (CI matrix); defaults to arm64-v8a.
            abiFilters.addAll(
                ((findProperty("operit.abis") as String?)?.split(',')
                    ?.map { it.trim() }?.filter { it.isNotEmpty() })
                    ?.takeIf { it.isNotEmpty() }
                    ?: listOf("arm64-v8a")
            )
        }

//        externalNativeBuild {
//            cmake {
//                cppFlags += listOf("-std=c++17", "-fno-emulated-tls", "-femulated-tls")
                // Disable Bullet profiling (BT_NO_PROFILE=1) to avoid __thread usage in btQuickprof.cpp
                // which clang rejects for armv7a API 26 even with -femulated-tls
//                arguments += listOf(
//                    "-DANDROID_STL=c++_static",
//                    "-DANDROID_PLATFORM=android-26",
//                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
//                    "-DBT_NO_PROFILE=1"
//                )
//            }
//        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
//    externalNativeBuild {
//        cmake {
//            path = file("CMakeLists.txt")
//            version = "3.22.1"
//        }
//    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)

    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
}
