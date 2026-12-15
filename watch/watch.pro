# Enum names in ASIS are serialized to preferences, metadata and local JSON.
-keepclassmembers enum music.tune.android.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
-keepnames enum music.tune.android.** { *; }
