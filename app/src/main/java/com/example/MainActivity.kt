package com.example

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.VideoLibrary
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.example.data.AppDatabase
import com.example.data.GenerationRepository
import com.example.ui.GalleryScreen
import com.example.ui.GeneratorScreen
import com.example.ui.theme.MyApplicationTheme
import com.example.viewmodel.GenerationViewModel
import com.example.viewmodel.GenerationViewModelFactory

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        // Initialize Local DB and Repository
        val database = AppDatabase.getDatabase(this)
        val repository = GenerationRepository(database.generationRecordDao())

        setContent {
            MyApplicationTheme {
                val viewModel: GenerationViewModel by viewModels {
                    GenerationViewModelFactory(repository)
                }
                
                MainLayout(viewModel = viewModel)
            }
        }
    }
}

@Composable
fun MainLayout(viewModel: GenerationViewModel) {
    val navController = rememberNavController()
    var currentRoute by remember { mutableStateOf("generator") }

    Scaffold(
        modifier = Modifier.fillMaxSize(),
        bottomBar = {
            NavigationBar(
                modifier = Modifier.testTag("bottom_nav_bar")
            ) {
                NavigationBarItem(
                    selected = currentRoute == "generator",
                    onClick = {
                        currentRoute = "generator"
                        navController.navigate("generator") {
                            popUpTo(navController.graph.startDestinationId) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    icon = { Icon(Icons.Default.AutoAwesome, contentDescription = "Generator") },
                    label = { Text("Generator") },
                    modifier = Modifier.testTag("nav_item_generator")
                )

                NavigationBarItem(
                    selected = currentRoute == "gallery",
                    onClick = {
                        currentRoute = "gallery"
                        navController.navigate("gallery") {
                            popUpTo(navController.graph.startDestinationId) { saveState = true }
                            launchSingleTop = true
                            restoreState = true
                        }
                    },
                    icon = { Icon(Icons.Default.VideoLibrary, contentDescription = "Gallery") },
                    label = { Text("Gallery") },
                    modifier = Modifier.testTag("nav_item_gallery")
                )
            }
        }
    ) { innerPadding ->
        NavHost(
            navController = navController,
            startDestination = "generator",
            modifier = Modifier.padding(innerPadding)
        ) {
            composable("generator") {
                GeneratorScreen(viewModel = viewModel)
            }
            composable("gallery") {
                GalleryScreen(viewModel = viewModel)
            }
        }
    }
}
