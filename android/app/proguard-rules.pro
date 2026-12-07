# youtubedl-android reads GitHub's release JSON with Jackson.
-keep class com.yausername.** { *; }
-keep class com.fasterxml.jackson.databind.** { *; }
-dontwarn com.fasterxml.jackson.databind.**
-dontwarn java.beans.**
# commons-compress (used to unpack Python and ffmpeg) creates its zip extra-field classes by reflection.
-keep class org.apache.commons.compress.** { *; }
-dontwarn org.apache.commons.compress.**
