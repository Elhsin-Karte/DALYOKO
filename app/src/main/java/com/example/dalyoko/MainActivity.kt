package com.example.dalyoko

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.example.dalyoko.ui.DalyokoApp
import com.example.dalyoko.ui.theme.DalyokoTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as DalyokoApplication).container
        setContent {
            DalyokoTheme {
                DalyokoApp(container)
            }
        }
    }
}
