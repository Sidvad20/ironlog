package com.ironlog.scale

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.ironlog.scale.ui.IronTheme

/** Explains to Health Connect users what this app does with their data. */
class PrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            IronTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.safeDrawingPadding().padding(24.dp)) {
                        Text("How Iron Scale uses Health Connect", style = MaterialTheme.typography.headlineSmall)
                        Text(
                            "Iron Scale only writes to Health Connect. When you weigh yourself, it saves your weight, " +
                                "body fat, lean mass, bone mass, body water and basal metabolic rate. It does not read " +
                                "anything from Health Connect and does not send your health data anywhere, except to your " +
                                "own Google Drive if you turn on Iron Log sync.",
                            modifier = Modifier.padding(vertical = 16.dp),
                        )
                        Button(onClick = { finish() }) { Text("Close") }
                    }
                }
            }
        }
    }
}
