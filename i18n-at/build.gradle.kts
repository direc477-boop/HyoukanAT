plugins {
    id("mihon.i18n")
}

kotlin {
    android {
        namespace = "tachiyomi.i18n.at"
    }
}

multiplatformResources {
    resourcesPackage.set("tachiyomi.i18n.at")
    resourcesClassName.set("ATMR")
}
