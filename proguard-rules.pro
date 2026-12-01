# satellite audio helper started through app_process (shell user)
-keep class com.tarjuman.tv.ShellCapture { *; }
-keep class com.tarjuman.tv.ShellCapture$* { *; }

# on-device speech recognition (Vosk through JNA)
-keep class org.vosk.** { *; }
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { public *; }
-dontwarn java.awt.**
-dontwarn com.sun.jna.**
