import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
}

android {
    namespace = "com.ai.assistance.quickjs"
    compileSdk = 36

    defaultConfig {
        minSdk = 26

//        externalNativeBuild {
//            cmake {
//                cppFlags("-std=c++17")
//            }
//        }

        ndk {
            // ABIs driven by the `operit.abis` Gradle property (CI matrix); defaults to arm64-v8a.
            abiFilters.addAll(
                ((findProperty("operit.abis") as String?)?.split(',')
                    ?.map { it.trim() }?.filter { it.isNotEmpty() })
                    ?.takeIf { it.isNotEmpty() }
                    ?: listOf("arm64-v8a")
            )
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
        debug {
            isMinifyEnabled = false
        }
    }

//    externalNativeBuild {
//        cmake {
//            path = file("src/main/cpp/CMakeLists.txt")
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
    implementation(libs.kotlinx.serialization)
}
