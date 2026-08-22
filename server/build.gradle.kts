plugins {
    application
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.jib)
}

kotlin {
    jvmToolchain(17)
}

application {
    mainClass.set("com.fireprogram.speakloop.server.MainKt")
}

dependencies {
    implementation(project(":shared:contract"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)

    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content.negotiation)
    implementation(libs.ktor.server.status.pages)
    implementation(libs.ktor.server.auth)
    implementation(libs.ktor.server.websockets)
    implementation(libs.ktor.server.call.logging)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.client.cio)
    implementation(libs.ktor.client.websockets)

    implementation(libs.sqlite.jdbc)
    runtimeOnly(libs.logback.classic)

    testImplementation(kotlin("test"))
    testImplementation(libs.junit.jupiter)
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.client.content.negotiation)
    testImplementation(libs.ktor.client.websockets)
    testImplementation(libs.logback.classic)
}

tasks.test {
    useJUnitPlatform()
}

jib {
    from {
        // Pinned linux/amd64 manifest behind eclipse-temurin:17-jre-alpine on
        // 2026-08-23. Updating it requires a reviewed, verified rebuild.
        image = "eclipse-temurin@sha256:90b7615cb81e3a75f69124fb480e48981c7d56dbc9f32c614d789d3a1c3e32fe"
        platforms {
            platform {
                architecture = "amd64"
                os = "linux"
            }
        }
    }
    to {
        image = "speakloop-server:0.1.0"
    }
    container {
        mainClass = application.mainClass.get()
        user = "10001:10001"
        ports = listOf("8080")
        creationTime = "EPOCH"
        workingDirectory = "/opt/speakloop"
        jvmFlags = listOf("-XX:MaxRAMPercentage=75.0", "-Dfile.encoding=UTF-8")
        environment = mapOf(
            "SERVER_HOST" to "0.0.0.0",
            "SERVER_PORT" to "8080",
            "APP_DATABASE_PATH" to "/data/oral-practice.db",
            "APP_MONTHLY_BUDGET_FEN" to "20000",
            "APP_FIXED_MONTHLY_FEN" to "0",
            "APP_PROVIDER" to "alibaba",
            "APP_ASSESSMENT_PROVIDER" to "tencent_soe_n",
            "APP_FAKE_PROVIDER_ENABLED" to "false",
            "ALIBABA_PROVIDER_ENABLED" to "false",
            "TENCENT_PROVIDER_ENABLED" to "false",
        )
        labels = mapOf(
            "org.opencontainers.image.title" to "SpeakLoop Server",
            "org.opencontainers.image.version" to project.version.toString(),
            "org.opencontainers.image.source" to "local-source-inventory",
        )
    }
    extraDirectories {
        paths {
            path {
                setFrom(file("src/main/jib"))
                into = "/"
            }
        }
        permissions = mapOf("/data" to "777", "/data/.keep" to "644")
    }
    outputPaths {
        tar = "$rootDir/artifacts/container/speakloop-server-0.1.0.tar"
        digest = "$rootDir/artifacts/container/speakloop-server-0.1.0.digest"
        imageId = "$rootDir/artifacts/container/speakloop-server-0.1.0.id"
    }
}
