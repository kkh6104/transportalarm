import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// 앱에는 API 키를 넣지 않습니다. 실시간 운행 정보는 Cloudflare Worker 프록시(worker/)를 거쳐 부릅니다.
// 프록시 주소는 local.properties 에 둡니다(없으면 실시간 보완 기능만 꺼짐).
//   REALTIME_PROXY_URL=https://transportalarm-proxy.<계정>.workers.dev
// local.properties 의 DATA_GO_KR_KEY / SEOUL_DATA_KEY 는 tools/build_transit_db.py 만 씁니다.
val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun prop(name: String) = (localProps.getProperty(name) ?: "").replace("\"", "").trim()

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
        versionCode = 3
        versionName = "0.1.2"
        buildConfigField("String", "REALTIME_PROXY_URL", "\"${prop("REALTIME_PROXY_URL")}\"")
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
    testImplementation("org.json:json:20251224")
}
