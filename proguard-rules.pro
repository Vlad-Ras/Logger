# Avilix Logger release obfuscation. Shrinking/optimization are deliberately disabled: NeoForge
# and optional mod integrations discover several handlers dynamically, while identifier
# obfuscation still protects the implementation and keeps release behaviour deterministic.
-dontshrink
-dontoptimize
-dontwarn

-keepattributes RuntimeVisibleAnnotations,RuntimeInvisibleAnnotations,RuntimeVisibleParameterAnnotations,RuntimeInvisibleParameterAnnotations,RuntimeVisibleTypeAnnotations,RuntimeInvisibleTypeAnnotations,AnnotationDefault,Signature,Exceptions,InnerClasses,EnclosingMethod,Record,PermittedSubclasses
-adaptclassstrings
-adaptresourcefilecontents META-INF/services/**

# java.lang.Class obtains enum constants by reflectively invoking the generated values()
# method. Renaming it makes EnumMap/EnumSet see a null key universe and crash at runtime.
# Enum class names and constants may still be obfuscated; only the JVM contract methods stay.
-keepclassmembers enum com.roften.avilixlogger.** {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

# Entrypoints resolved by NeoForge or by explicit reflection in the common network layer.
-keepnames class com.roften.avilixlogger.AvilixLoggerMod
-keep class com.roften.avilixlogger.client.ClientBootstrap {
    public static void init(...);
}
-keep class com.roften.avilixlogger.client.gui.LogViewerClientHooks {
    public static void open(...);
    public static void acceptPage(...);
    public static void acceptCart(...);
    public static void acceptActionResult(...);
    public static void acceptEntryTeleport(...);
    public static void acceptDetails(...);
    public static void acceptInspectTool(...);
    public static void acceptCaptureTypes(...);
    public static void acceptCaptureHealth(...);
    public static void acceptClientReportRequest(...);
    public static void acceptClientReportView(...);
    public static void acceptClientReportHistory(...);
    public static void acceptClientReportAlerts(...);
    public static void acceptServerLog(...);
    public static void acceptRollbackPreview(...);
}

# Mixin class/member names are referenced from JSON and @Shadow/@Inject metadata.
-keep class com.roften.avilixlogger.mixin.** { *; }
-keep class com.roften.avilixlogger.compat.**.mixin.** { *; }

# Preserve event subscriber signatures inspected by the NeoForge event bus.
-keepclassmembers,allowoptimization class * {
    @net.neoforged.bus.api.SubscribeEvent <methods>;
}

# Preserve public no-arg constructors used by ServiceLoader integrations.
-keepclassmembers class * implements com.roften.avilixlogger.api.LogSemanticAdapter {
    public <init>();
}

-repackageclasses 'com.roften.avilixlogger.o'

# Stable on-disk journal and legacy JSON field names across obfuscated releases.
-keepclassmembers class com.roften.avilixlogger.core.LogEntry {
    public <fields>;
}
-keepclassmembers enum com.roften.avilixlogger.core.ActionType {
    public static <fields>;
}

# Implementations are woven into external Create classes after obfuscation.
-keep interface com.roften.avilixlogger.compat.create.CartAuditAccess { *; }
-keep interface com.roften.avilixlogger.compat.create.CartEntityAccess { *; }
-keep interface com.roften.avilixlogger.compat.create.ContraptionIdentity { *; }
-keep interface com.roften.avilixlogger.compat.create.Create*RuntimeAccess { *; }
-keep interface com.roften.avilixlogger.compat.create.CreateCooldownEntryAccess { *; }
-keep interface com.roften.avilixlogger.core.CreateOriginDataAccess { *; }
-keep interface com.roften.avilixlogger.core.BlockEntityPersistentDataAccess { *; }
-keep interface com.roften.avilixlogger.compat.supplementaries.TextHolderAuditAccess { *; }
-keep interface com.roften.avilixlogger.compat.ae2.Ae2CpuCancellationSource { *; }
-keep interface com.roften.avilixlogger.compat.ae2.Ae2LinkedCancellationState { *; }
-keep interface com.roften.avilixlogger.core.WeaponTraceAccess { *; }
-keep interface com.roften.avilixlogger.core.WeaponReloadAccess { *; }
-keep interface com.roften.avilixlogger.core.CompoundContainerAccess { *; }
-keep interface com.roften.avilixlogger.compat.industry.IndustrialState { *; }
-keep interface com.roften.avilixlogger.compat.machines.MachineState { *; }
-keep interface com.roften.avilixlogger.compat.opac.OpenPac* { *; }
# Accessor interfaces are casts into classes woven after release obfuscation.
-keep interface com.roften.avilixlogger.compat.create.mixin.** { *; }
-keep interface com.roften.avilixlogger.mixin.CartCombinedInventoryAccessor { *; }
-keep interface com.roften.avilixlogger.mixin.RecoveryEntity*Accessor { *; }
-keep interface com.roften.avilixlogger.compat.backpacked.mixin.** { *; }
