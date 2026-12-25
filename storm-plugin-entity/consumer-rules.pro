# Reflection reads Kotlin property metadata and the concrete entity type of factory/table subclasses.
-keepattributes *Annotation*,Signature,InnerClasses,EnclosingMethod
-keep class kotlin.Metadata { *; }

# App-specific non-Entity mixin interfaces declaring mapped properties need their own equivalent keep rule.
-keep interface com.zxhhyj.storm.plugin.entity.Entity { *; }
-keep,includedescriptorclasses interface ** extends com.zxhhyj.storm.plugin.entity.Entity { *; }

-keep class com.zxhhyj.storm.plugin.entity.Entity$Factory { *; }
-keep class ** extends com.zxhhyj.storm.plugin.entity.Entity$Factory { *; }
-keep class com.zxhhyj.storm.plugin.entity.EntityTable { *; }
-keep class ** extends com.zxhhyj.storm.plugin.entity.EntityTable { *; }

# R8 full mode drops InnerClasses relationships if their enclosing classes are not kept too.
-if interface **$* extends com.zxhhyj.storm.plugin.entity.Entity
-keep class <1>,<1>$*
-if class **$* extends com.zxhhyj.storm.plugin.entity.Entity$Factory
-keep class <1>,<1>$*
-if class **$* extends com.zxhhyj.storm.plugin.entity.EntityTable
-keep class <1>,<1>$*
