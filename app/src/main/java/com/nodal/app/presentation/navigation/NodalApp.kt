package com.nodal.app.presentation.navigation

import androidx.compose.runtime.Composable
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.rememberNavController
import androidx.navigation.compose.composable
import com.nodal.app.presentation.screens.identity.IdentityRoute
import com.nodal.app.presentation.screens.connectivity.ConnectivityRoute

private const val INITIALIZATION_ROUTE = "initialization"
const val CONNECTIVITY_ROUTE = "connectivity"

@Composable
fun NodalApp() {
    val navController = rememberNavController()

    NavHost(navController = navController, startDestination = INITIALIZATION_ROUTE) {
        composable(INITIALIZATION_ROUTE) {
            IdentityRoute(onConnectivity = { navController.navigate(CONNECTIVITY_ROUTE) })
        }
        composable(CONNECTIVITY_ROUTE) { ConnectivityRoute(onBack = { navController.popBackStack() }) }
    }
}

