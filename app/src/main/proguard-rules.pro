# Add rules to exclude classes that should not be obfuscated
-keep class com.example.hack.MyAccessService {
    *;
}

-keep class com.example.hack.OverlayService {
    *;
}

# Add rules to exclude methods that should not be obfuscated
-keepclassmembers class com.example.hack.MyAccessService {
    public <init>(...);
}

-keepclassmembers class com.example.hack.OverlayService {
    public <init>(...);
}

# Add rules to exclude fields that should not be obfuscated
-keepclassmembers class com.example.hack.MyAccessService {
    public <T> T get(...);
}

-keepclassmembers class com.example.hack.OverlayService {
    public <T> T get(...);
}

# Add rules to exclude annotations that should not be obfuscated
-keep class com.example.hack.MyAccessService {
    @androidx.annotation.RestrictTo(value = "com.example.hack") <init>(...);
}

-keep class com.example.hack.OverlayService {
    @androidx.annotation.RestrictTo(value = "com.example.hack") <init>(...);
}