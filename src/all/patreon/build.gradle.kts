import io.github.keiyoushi.gradle.api.ContentWarning

plugins {
    alias(kei.plugins.extension)
}

keiyoushi {
    name = "Patreon"
    versionCode = 4
    contentWarning = ContentWarning.MIXED

    source {
        lang = "all"
        baseUrl = "https://www.patreon.com"
    }
}
