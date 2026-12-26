# Keep the extension factory and source classes referenced by AndroidManifest.xml and host reflection.
-keep class eu.kanade.tachiyomi.extension.all.inkfold.InkfoldFactory { <init>(); }
-keepnames class eu.kanade.tachiyomi.extension.all.inkfold.Inkfold

# Injekt resolves generic type tokens reflectively, so the Signature attribute must survive.
-keepattributes Signature
-keep,allowshrinking,allowoptimization,allowobfuscation class * extends uy.kohesive.injekt.api.FullTypeReference

# kotlinx.serialization runtime serializer lookup rules.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault

-keepclassmembers @kotlinx.serialization.Serializable class ** {
    static ** Companion;
}

-if @kotlinx.serialization.Serializable class ** {
    static **$* *;
}

-keepclassmembers class <2>$<3> {
    kotlinx.serialization.KSerializer serializer(...);
}

-keepclassmembers public class **$$serializer {
    private ** descriptor;
}

-if @kotlinx.serialization.Serializable class **
-keep,allowshrinking,allowoptimization,allowobfuscation class <1>

-keepclassmembers enum * {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}
