# Health rows are decoded from watch JSON and their names are part of the stored schema.
-keep class org.openbridge.datalayer.health.HealthRows { *; }
-keep class org.openbridge.datalayer.health.HealthEntry { *; }
-keep class org.openbridge.datalayer.health.HealthDeletion { *; }
-keep class org.openbridge.datalayer.health.HealthValue { *; }
-keep class org.openbridge.datalayer.health.Steps { *; }
-keep class org.openbridge.datalayer.health.HeartRate { *; }
-keep class org.openbridge.datalayer.health.HeartRateSample { *; }
-keep class org.openbridge.datalayer.health.Sample { *; }
-keep class org.openbridge.datalayer.health.HeartRateVariability { *; }
-keep class org.openbridge.datalayer.health.OxygenSaturation { *; }
-keep class org.openbridge.datalayer.health.RespiratoryRate { *; }
-keep class org.openbridge.datalayer.health.SkinTemperature { *; }
-keep class org.openbridge.datalayer.health.SleepSession { *; }
-keep class org.openbridge.datalayer.health.Workout { *; }
-keep class org.openbridge.datalayer.health.FloorsClimbed { *; }
-keep class org.openbridge.datalayer.health.Weight { *; }
-keep class org.openbridge.datalayer.health.Height { *; }

# Wire generates these message classes and keeps their field adapters through reflection.
-keep class org.openbridge.transport.proto.** { *; }

# Keep Kotlin metadata available to libraries that inspect it at runtime.
-keep class kotlin.Metadata { *; }
