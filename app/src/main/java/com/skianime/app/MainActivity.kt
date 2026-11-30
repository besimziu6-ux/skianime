package com.skianime.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import com.skianime.app.ui.SkianimeRoot
import com.skianime.app.ui.theme.SkianimeTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as SkianimeApp).container
        setContent {
            SkianimeTheme {
                SkianimeRoot(container)
            }
        }
    }
}
