package org.openbridge.app.health

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.openbridge.app.ui.OpenBridgeTheme

/**
 * What Health Connect opens when the user asks why OpenBridge needs its permissions. Android 14 and
 * later resolve the permission screen only for apps that declare this activity
 * (`androidx.health.ACTION_SHOW_PERMISSIONS_RATIONALE`).
 */
class HealthPermissionsRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            OpenBridgeTheme {
                Column(Modifier.fillMaxSize().systemBarsPadding().padding(24.dp), verticalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(12.dp)) {
                    Text("Health data of the watch", style = MaterialTheme.typography.headlineSmall)
                    Text(
                        "OpenBridge is the phone app of a Galaxy Watch that has no Samsung phone app. It receives " +
                            "the health data the watch's Samsung Health sends: steps, distance, calories, heart rate, " +
                            "heart rate variability, oxygen, breathing, sleep, workouts, floors, weight and height.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Text(
                        "The write permissions let OpenBridge put that data into Health Connect, where the apps on " +
                            "this phone read it. OpenBridge reads nothing there, and sends nothing anywhere: the data " +
                            "stays between the watch, this phone and Health Connect.",
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}
