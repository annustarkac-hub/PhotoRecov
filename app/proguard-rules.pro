# Room / WorkManager / Compose ship their own consumer rules.
# Workers are instantiated reflectively by WorkManager.
-keep class * extends androidx.work.ListenableWorker { <init>(android.content.Context, androidx.work.WorkerParameters); }
# libaums uses reflection-free code; keep SCSI command classes' names for logging only.
-dontwarn me.jahnen.libaums.**
