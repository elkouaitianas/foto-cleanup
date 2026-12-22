package it.rekeep.app

internal enum class Appearance(val preferenceValue: String) {
    DARK("dark"),
    LIGHT("light");

    companion object {
        fun fromPreference(value: String?): Appearance =
            entries.firstOrNull { it.preferenceValue == value } ?: DARK
    }
}
