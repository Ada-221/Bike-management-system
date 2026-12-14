package com.cebp.rider

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.material3.MaterialTheme
import com.cebp.rider.navigation.RiderApp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as RiderApplication
        setContent {
            MaterialTheme {
                RiderApp(repository = app.repository, locationSource = app.locationSource)
            }
        }
    }
}
