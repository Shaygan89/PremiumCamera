package com.example.premiumcamera

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.example.premiumcamera.camera.CameraScreen
import com.example.premiumcamera.ui.theme.PremiumCameraTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        enableEdgeToEdge()

        setContent {
            PremiumCameraTheme(dynamicColor = false) {
                CameraScreen()
            }
        }
    }
}
