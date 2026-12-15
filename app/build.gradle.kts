import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// API 키는 커밋하지 않는 local.properties 에 둡니다.
//   DATA_GO_KR_KEY=공공데이터포털 인증키(버스 위치)
//   SEOUL_DATA_KEY=서울 열린데이터광장 인증키(지하철 실시간)
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun key(name: String) = (localProps.getProperty(name) ?: "").replace("\"", "")

// 앱이 받아들일 노선 DB 의 표 구조 해시. Room 이 만든 스키마 파일에서 읽습니다.
val transitSchemaHash: String = rootProject.file("app/schemas/kr.transportalarm.data.TransitDatabase/1.json")
    .takeIf { it.exists() }
    ?.readText()
    ?.let { Regex("\"identityHash\"\\s*:\\s*\"(\\w+)\"").find(it)?.groupValues?.get(1) }
    ?: ""

android {
    namespace = "kr.transportalarm"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "kr.transportalarm"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
        buildConfigField("String", "DATA_GO_KR_KEY", "\"${key("DATA_GO_KR_KEY")}\"")
        buildConfigField("String", "SEOUL_DATA_KEY", "\"${key("SEOUL_DATA_KEY")}\"")
        // 매월 GitHub Actions 가 올리는 노선 데이터 위치(.github/workflows/update-transit-data.yml)
        buildConfigField(
            "String", "TRANSIT_DATA_URL",
            "\"https://github.com/kkh6104/transportalarm/releases/download/transit-data/\"",
        )
        buildConfigField("String", "TRANSIT_SCHEMA_HASH", "\"$transitSchemaHash\"")
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }
}

ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2026.12.00")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.19.1")
    implementation("androidx.activity:activity-compose:1.13.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.11.1")
    implementation("androidx.lifecycle:lifecycle-service:2.11.1")

    implementation("androidx.room:room-runtime:2.8.5")
    implementation("androidx.room:room-ktx:2.8.5")
    ksp("androidx.room:room-compiler:2.8.5")

    implementation("com.google.android.gms:play-services-location:21.4.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.11.0")

    testImplementation("junit:junit:4.13.2")
}
