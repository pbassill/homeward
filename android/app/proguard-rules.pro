# The source is public, so shrink the app but keep real names: crash logs stay readable without a map.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# Device Owner is bound to this class by name. A phone already set up would lose its protection if it moved.
-keep class io.github.pbassill.homeward.guard.AdminReceiver { <init>(); }

# Called from native code by name.
-keep class zxingcpp.** { *; }
