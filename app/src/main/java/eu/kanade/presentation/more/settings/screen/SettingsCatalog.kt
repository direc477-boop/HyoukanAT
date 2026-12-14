package eu.kanade.presentation.more.settings.screen

object SettingsCatalog {

    val searchableScreens: List<SearchableRoute> = listOf(
        SettingsAppearanceRoute,
        SettingsLibraryRoute,
        SettingsReaderRoute,
        // KMK -->
        // The book reader's typography. Also reachable as the reader's own *Reading appearance* tab;
        // this is the copy a reader can find without a book open.
        SettingsBookReadingRoute,
        // KMK <--
        SettingsDownloadRoute,
        SettingsTranslationRoute,
        SettingsTrackingRoute,
        // AM (CONNECTIONS) -->
        SettingsConnectionRoute,
        // <-- AM (CONNECTIONS)
        SettingsBrowseRoute,
        SettingsDataRoute,
        SettingsSecurityRoute,
        // SY -->
        SettingsEhRoute,
        // SY <--
        SettingsAdvancedRoute,
    )
}
