import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}
android {
    namespace = "com.ai.assistance.llama"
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
//                val baseFlags = listOf("-std=c++17", "-fno-emulated-tls")
//                val abis = (findProperty("operit.abis") as String?)?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() } ?: listOf("arm64-v8a")
//                val extraFlags = if ("armeabi-v7a" in abis) listOf("-mfloat-abi=softfp", "-mfpu=neon-vfpv4") else emptyList()
//                cppFlags += baseFlags + extraFlags + listOf("-femulated-tls")
                // Disable GGML_LLAMAFILE for armeabi-v7a to avoid FP16 NEON intrinsics (vld1q_f16) which require __ARM_FEATURE_FP16_VECTOR_ARITHMETIC
//                val llamafileFlag = if ("armeabi-v7a" in abis) listOf("-DGGML_LLAMAFILE=OFF") else listOf("-DGGML_LLAMAFILE=ON")
//                arguments += listOf(
//                    "-DANDROID_STL=c++_static",
//                    "-DANDROID_PLATFORM=android-26",
//                    "-DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON",
//                    "-DLLAMA_BUILD_COMMON=ON"
//                ) + llamafileFlag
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
