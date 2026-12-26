package com.example.dalyoko.ui

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.navigation.compose.*
import com.example.dalyoko.AppContainer
import com.example.dalyoko.harness.newId
import com.example.dalyoko.ui.chat.ChatScreen
import com.example.dalyoko.ui.files.FilesScreen
import com.example.dalyoko.ui.home.*
import com.example.dalyoko.ui.importer.ImportScreen
import com.example.dalyoko.ui.settings.SettingsScreen
import com.example.dalyoko.ui.tasks.TaskScreen
import kotlinx.coroutines.launch

@Composable
fun DalyokoApp(container: AppContainer) {
    val nav = rememberNavController()
    val drawer = rememberDrawerState(DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    val entry by nav.currentBackStackEntryAsState()
    val route = entry?.destination?.route
    val open: (String) -> Unit = { destination ->
        scope.launch {
            if (drawer.isOpen) drawer.close()
            nav.navigate(destination) { launchSingleTop = true }
        }
    }
    val openChat: (String) -> Unit = { id -> open("chat/${Uri.encode(id)}") }
    val newChat: () -> Unit = {
        scope.launch {
            if (drawer.isOpen) drawer.close()
            nav.navigate("new") { popUpTo("new") { inclusive = true } }
        }
    }
    ModalNavigationDrawer(drawerState = drawer,
        gesturesEnabled = drawer.isOpen || route == "new" || route == "chat/{id}",
        drawerContent = { ModalDrawerSheet { WorkDrawer(container, newChat, openChat, open) } }) {
        NavHost(nav, startDestination = "new") {
            composable("new") {
                val id = rememberSaveable { newId() }
                ChatScreen(container, id, true, { scope.launch { drawer.open() } }, newChat, open)
            }
            composable("chat/{id}") {
                ChatScreen(container, requireNotNull(it.arguments?.getString("id")), false,
                    { scope.launch { drawer.open() } }, newChat, open)
            }
            composable("history") { HomeScreen(container, { nav.popBackStack() }, openChat) }
            composable("import") { ImportScreen(container, { nav.popBackStack() }, openChat) }
            composable("files") { FilesScreen(container, { nav.popBackStack() }) }
            composable("tasks") { TaskScreen(container, { nav.popBackStack() }, openChat, { open("files") }) }
            composable("settings") { SettingsScreen(container) { nav.popBackStack() } }
        }
    }
    ApprovalHost(container)
}
