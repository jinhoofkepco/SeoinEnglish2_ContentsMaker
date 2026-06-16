package com.seoin.authoring

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import com.seoin.authoring.ui.AuthoringScreen
import com.seoin.authoring.ui.SeoinAuthoringTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            SeoinAuthoringTheme {
                Surface(modifier = Modifier.fillMaxSize()) {
                    AuthoringScreen(
                        modifier = Modifier.systemBarsPadding(),
                        autoLatest10 = intent?.getBooleanExtra("auto_latest10", false) == true,
                    )
                }
            }
        }
    }
}
