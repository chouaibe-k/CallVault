-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class com.chouaibe.callvault.** { *; }
-keep class * extends androidx.lifecycle.ViewModel {
    <init>(...);
}
-keep class * extends androidx.lifecycle.AndroidViewModel {
    <init>(...);
}
-keep class * extends androidx.work.ListenableWorker {
    <init>(...);
}
-dontwarn okhttp3.**
-dontwarn okio.**
