package com.example.dalyoko.ui

import android.net.Uri
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.*
import androidx.navigation.navArgument
import com.example.dalyoko.AppContainer
import com.example.dalyoko.harness.newId
import com.example.dalyoko.ui.chat.ChatScreen
import com.example.dalyoko.ui.device.DeviceHubScreen
import com.example.dalyoko.ui.files.FilesScreen
import com.example.dalyoko.ui.home.*
import com.example.dalyoko.ui.importer.ImportScreen
import com.example.dalyoko.ui.settings.SettingsScreen
import com.example.dalyoko.ui.studio.DocumentStudioScreen
import com.example.dalyoko.ui.studio.LocalOpenInStudio
import com.example.dalyoko.ui.tasks.TaskScreen
import com.example.dalyoko.ui.trial.TrialStudioScreen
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
        CompositionLocalProvider(LocalOpenInStudio provides { rel -> open("studio?path=${Uri.encode(rel)}") }) {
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
                composable("extensions") { com.example.dalyoko.ui.extensions.ExtensionCenterScreen(container, { nav.popBackStack() }) }
                composable("tasks") {
                    TaskScreen(
                        container, { nav.popBackStack() }, openChat, { open("files") },
                        onOpenPersistentTasks = { open("persistent-tasks") },
                    )
                }
                composable("persistent-tasks") {
                    com.example.dalyoko.ui.tasks.PersistentTasksCenterScreen(
                        container = container, onBack = { nav.popBackStack() }, onOpenConversation = openChat,
                    )
                }
                composable("settings") { SettingsScreen(container) { nav.popBackStack() } }
                composable("trials") {
                    TrialStudioScreen(container, null, null, { nav.popBackStack() }, openChat)
                }
                composable(
                    "trials?conv={conv}&base={base}",
                    arguments = listOf(
                        navArgument("conv") { type = NavType.StringType; defaultValue = "" },
                        navArgument("base") { type = NavType.StringType; defaultValue = "" },
                    ),
                ) { entry ->
                    TrialStudioScreen(
                        container,
                        entry.arguments?.getString("conv")?.takeIf { it.isNotBlank() },
                        entry.arguments?.getString("base")?.takeIf { it.isNotBlank() },
                        { nav.popBackStack() }, openChat,
                    )
                }
                composable("device") { DeviceHubScreen(container, { nav.popBackStack() }) }
                composable("studio") { DocumentStudioScreen(container, null, { nav.popBackStack() }) }
                composable(
                    "studio?path={path}",
                    arguments = listOf(navArgument("path") { type = NavType.StringType; defaultValue = "" }),
                ) { entry ->
                    DocumentStudioScreen(container, entry.arguments?.getString("path")?.takeIf { it.isNotBlank() }, { nav.popBackStack() })
                }
            }
        }
    }
    ApprovalHost(container)
}
