package dev.grubfx.healthconnect

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.grubfx.healthconnect.ui.theme.HealthConnectExportsTheme

/**
 * Explains why the app needs the permissions it asks for.
 *
 * The screen is shown when the user denies a permission for the second
 * time. The system does not show the dialog again after that, so the app
 * has to say what it needs the permission for and where the user can give
 * it.
 */
class PermissionsRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            HealthConnectExportsTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background
                ) {
                    PermissionsRationale()
                }
            }
        }
    }
}

/**
 * The text of the explanation.
 *
 * The permissions of Health Connect are per record type, and the list of
 * them is long. The screen names the three kinds of them instead, because
 * the user has to understand what the app does, not which record type
 * carries which number.
 */
@Composable
fun PermissionsRationale(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            text = "Health Connect needs your permission",
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(bottom = 16.dp),
        )
        Text(
            text = "The app reads the records of Health Connect and sends " +
                "them to your own server. Nothing leaves the device on its own, " +
                "and the server is one that you run yourself.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(bottom = 24.dp),
        )
        Text(
            text = "The permissions are asked for in three groups:",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        Text(
            text = "• The read permissions for every record type that the app " +
                "exports: the steps, the heart rate, the sleep and the rest of them.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        Text(
            text = "• The permission to read in the background. Without it the " +
                "scheduled export returns empty days.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(bottom = 8.dp),
        )
        Text(
            text = "• The permission to read the history of thirty days. Without " +
                "it only the current day is exported.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(bottom = 24.dp),
        )
        Text(
            text = "The permissions are given in the settings of Android, under " +
                "Apps, Health Connect Exporter, Permissions. The app asks for them " +
                "again on its own screen, and Health Connect shows the dialog of " +
                "the permissions that are still missing.",
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Start,
        )
    }
}

@Preview(showBackground = true, showSystemUi = true)
@Composable
fun PermissionsRationalePreview() {
    HealthConnectExportsTheme {
        PermissionsRationale()
    }
}