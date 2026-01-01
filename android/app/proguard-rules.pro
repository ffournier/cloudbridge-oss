# SPDX-FileCopyrightText: 2026 CloudBridge contributors
# SPDX-License-Identifier: AGPL-3.0-only

# kotlinx.serialization, OkHttp, Coil, Room and Media3 ship their own consumer rules.
# Keep serializers of the API models (belt and braces for R8 full mode).
-keepclassmembers @kotlinx.serialization.Serializable class app.cloudbridge.android.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
-keep class app.cloudbridge.android.**$$serializer { *; }

# WorkManager instantiates workers reflectively.
-keep class app.cloudbridge.android.core.sync.BackupWorker { <init>(...); }
-keep class app.cloudbridge.android.core.sync.MediaObserverWorker { <init>(...); }
