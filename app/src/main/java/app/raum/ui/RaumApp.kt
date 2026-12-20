package app.raum.ui

import androidx.compose.animation.ExitTransition
import androidx.compose.animation.EnterTransition
import androidx.navigation.NavHostController
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AutoMode
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Devices
import androidx.compose.material.icons.filled.MeetingRoom
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.WbTwilight
import androidx.compose.material.icons.outlined.AutoMode
import androidx.compose.material.icons.outlined.Dashboard
import androidx.compose.material.icons.outlined.Devices
import androidx.compose.material.icons.outlined.MeetingRoom
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.WbTwilight
import androidx.compose.material.icons.filled.Kitchen
import androidx.compose.material.icons.outlined.Kitchen
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.filled.CalendarMonth
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.outlined.Bolt
import app.raum.sonos.SonosService
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import app.raum.ui.music.MusicScreen
import app.raum.homeconnect.HomeConnectService
import app.raum.ui.household.HouseholdScreen
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import androidx.annotation.StringRes
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.raum.R
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import app.raum.platform.display.DisplayController
import app.raum.ui.overview.LocalSkyScene
import app.raum.ui.theme.SkyContentTheme
import app.raum.ui.overview.SkyBackdrop
import app.raum.ui.overview.rememberSkyScene
import app.raum.domain.usecases.UiMessage
import app.raum.ui.automations.AutomationEditorScreen
import app.raum.ui.automations.AutomationsScreen
import app.raum.ui.components.DeviceCardActions
import app.raum.ui.components.DeviceDetailActions
import app.raum.ui.components.DeviceDetailSheet
import app.raum.ui.devices.DevicesScreen
import app.raum.ui.overview.OverviewScreen
import app.raum.ui.rooms.RoomsScreen
import app.raum.ui.scenes.SceneEditorScreen
import app.raum.ui.scenes.ScenesScreen
import app.raum.ui.settings.SettingsScreen
import org.koin.compose.viewmodel.koinViewModel
import org.koin.compose.koinInject
import app.raum.ui.appliance.MaintenanceScreen
import java.util.UUID

private enum class TopLevel(val route: String, @StringRes val shortLabelRes: Int, val icon: ImageVector, val selectedIcon: ImageVector) {
    OVERVIEW("overview", R.string.nav_overview, Icons.Outlined.Dashboard, Icons.Filled.Dashboard),
    ROOMS("rooms", R.string.nav_rooms, Icons.Outlined.MeetingRoom, Icons.Filled.MeetingRoom),
    SCENES("scenes", R.string.nav_scenes, Icons.Outlined.WbTwilight, Icons.Filled.WbTwilight),
    HOUSEHOLD("household", R.string.nav_household, Icons.Outlined.Kitchen, Icons.Filled.Kitchen),
    ENERGY("energy", R.string.nav_energy, Icons.Outlined.Bolt, Icons.Filled.Bolt),
    MUSIC("music", R.string.nav_music, Icons.Outlined.MusicNote, Icons.Filled.MusicNote),
    DEVICES("devices", R.string.nav_devices, Icons.Outlined.Devices, Icons.Filled.Devices),
    AUTOMATIONS("automations", R.string.nav_automations_short, Icons.Outlined.AutoMode, Icons.Filled.AutoMode),
    CALENDAR("calendar", R.string.nav_calendar, Icons.Outlined.CalendarMonth, Icons.Filled.CalendarMonth),
    SETTINGS("settings", R.string.nav_settings, Icons.Outlined.Settings, Icons.Filled.Settings),
}

private const val ROOM_DETAIL = "rooms/{roomId}"
private const val SCENE_NEW = "scenes/new"
private const val SCENE_EDIT = "scenes/{sceneId}/edit"
private const val AUTOMATION_NEW = "automations/new"
private const val MAINTENANCE = "settings/maintenance"
private const val AUTOMATION_EDIT = "automations/{automationId}/edit"
private const val PROPOSALS = "proposals"

@Composable
fun RaumApp(
    viewModel: HomeViewModel = koinViewModel(),
    requests: UiRequests = koinInject(),
    display: DisplayController = koinInject(),
    homeConnect: HomeConnectService = koinInject(),
    grohe: app.raum.grohe.GroheService = koinInject(),
    mova: app.raum.mova.MovaService = koinInject(),
    sonos: SonosService = koinInject(),
    calendar: app.raum.calendar.CalendarService = koinInject(),
    energy: app.raum.energy.EnergyService = koinInject(),
) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    val pendingScenes by viewModel.pendingScenes.collectAsStateWithLifecycle()
    val household by homeConnect.state.collectAsStateWithLifecycle()
    val groheState by grohe.state.collectAsStateWithLifecycle()
    val movaState by mova.state.collectAsStateWithLifecycle()
    val calendarActive by remember(calendar) { calendar.state.map { it.active }.distinctUntilChanged() }.collectAsStateWithLifecycle(initialValue = calendar.state.value.active)
    // Nur „gefunden ja/nein“ – sonst würde die ganze App bei jeder Sonos-Abfrage neu zusammengesetzt
    val energyState by energy.state.collectAsStateWithLifecycle()
    val sonosActive by remember(sonos) { sonos.state.map { it.active }.distinctUntilChanged() }.collectAsStateWithLifecycle(initialValue = false)
    val openMusicGroup by requests.openMusicGroup.collectAsStateWithLifecycle()
    val openAppliance by requests.openAppliance.collectAsStateWithLifecycle()
    val navController = rememberNavController()
    val backStack by navController.currentBackStackEntryAsState()
    val snackbar = remember { SnackbarHostState() }
    var lastMessage by remember { mutableStateOf<UiMessage?>(null) }
    var detailDeviceId by rememberSaveable { mutableStateOf<String?>(null) }
    var overviewResets by rememberSaveable { mutableIntStateOf(0) }

    // Geht das Panel in den Ruhezustand, beginnt es danach wieder am Start: Übersicht, ganz oben, nichts offen.
    // Schon beim Einschlafen, damit beim Aufwecken kein Sprung zu sehen ist.
    LaunchedEffect(display) {
        display.mode.map { it != app.raum.platform.display.DisplayMode.ACTIVE }.distinctUntilChanged().filter { it }.collect {
            detailDeviceId = null
            navController.resetToOverview()
            overviewResets++
        }
    }

    val openCommissioning by requests.openCommissioning.collectAsStateWithLifecycle()
    LaunchedEffect(openCommissioning) {
        // Wie ein Tipp auf die Navigationsleiste – sonst liegt „Geräte“ im gespeicherten Stapel der Übersicht
        if (openCommissioning) navController.navigateTopLevel(TopLevel.DEVICES)
    }
    val openSettings by requests.openSettings.collectAsStateWithLifecycle()
    LaunchedEffect(openSettings) {
        if (openSettings != null) navController.navigateTopLevel(TopLevel.SETTINGS)
    }
    LaunchedEffect(Unit) {
        viewModel.messageFlow.collect { msg ->
            lastMessage = msg
            snackbar.currentSnackbarData?.dismiss()
            snackbar.showSnackbar(msg.text, duration = if (msg.isError) SnackbarDuration.Long else SnackbarDuration.Short)
        }
    }

    val cardActions = remember(viewModel) {
        DeviceCardActions(
            onToggle = viewModel::toggle,
            onCommand = viewModel::send,
            onOpenDetails = { detailDeviceId = it.id.toString() },
        )
    }

    val route = backStack?.destination?.route
    val sky = LocalSkyScene.current ?: rememberSkyScene(state)
    val selectedTop = TopLevel.entries.firstOrNull { dest ->
        route == dest.route || (dest == TopLevel.ROOMS && route == ROOM_DETAIL) ||
            (dest == TopLevel.SCENES && (route == SCENE_NEW || route == SCENE_EDIT)) ||
            (dest == TopLevel.AUTOMATIONS && (route == AUTOMATION_NEW || route == AUTOMATION_EDIT)) ||
            (dest == TopLevel.SETTINGS && route == MAINTENANCE)
    }

    // Home Connect: „fertig“/„vorgeheizt“ als Snackbar – außer auf „Haushalt“, dort steht der Hinweis oben auf der Seite
    val currentTop by androidx.compose.runtime.rememberUpdatedState(selectedTop)
    LaunchedEffect(homeConnect) {
        homeConnect.notices.collect { n ->
            if (n.global && currentTop != TopLevel.HOUSEHOLD) {
                lastMessage = UiMessage(n.text)
                snackbar.currentSnackbarData?.dismiss()
                snackbar.showSnackbar(n.text, duration = SnackbarDuration.Short)
            }
        }
    }

    CompositionLocalProvider(LocalSkyScene provides sky) {
    run {
    Box(Modifier.fillMaxSize()) {
        // Himmel (Regen, Schnee, Wolken, Sterne) bewegt sich auf allen Seiten; beim Scrollen steht er (SkyMotion)
        SkyBackdrop(sky, animate = true)
        Row(Modifier.fillMaxSize()) {
            GlassRail(
                selected = selectedTop,
                // „Haushalt“ nur, wenn Home Connect eingeschaltet ist
                hidden = setOfNotNull(
                    TopLevel.HOUSEHOLD.takeUnless { household.active || groheState.active || movaState.active },
                    // „Musik“ erst, wenn Sonos-Lautsprecher gefunden sind
                    TopLevel.MUSIC.takeUnless { sonosActive },
                    // „Kalender“ erst, wenn iCloud oder ein Link verbunden ist
                    TopLevel.CALENDAR.takeUnless { calendarActive },
                    // „Energie“ erst, wenn Wallbox oder Stromzähler eingetragen sind
                    TopLevel.ENERGY.takeUnless { energyState.active },
                ),
                onNavigate = { navController.navigateTopLevel(it) },
            )
            // Eigene Ebene für den Inhalt: Ein Animationsschritt des Himmels dahinter setzt ihn nur als fertiges Bild ein,
            // statt jede Seite neu aufzubereiten. Scrollen irgendwo hält den Himmel an.
            Box(
                Modifier.weight(1f).fillMaxHeight()
                    .graphicsLayer { compositingStrategy = androidx.compose.ui.graphics.CompositingStrategy.Offscreen }
                    .nestedScroll(app.raum.ui.overview.SkyMotion.scrollPause),
            ) {
                // Ohne Überblendung: Beim Wechsel würden sonst zwei Seiten gleichzeitig gezeichnet – auf dem Panel ruckelt
                // das; ein sofortiger Wechsel wirkt dort ruhiger.
                NavHost(
                    navController, startDestination = TopLevel.OVERVIEW.route,
                    enterTransition = { EnterTransition.None }, exitTransition = { ExitTransition.None },
                    popEnterTransition = { EnterTransition.None }, popExitTransition = { ExitTransition.None },
                ) {
                    composable(TopLevel.OVERVIEW.route) {
                        OverviewScreen(
                            state = state,
                            scene = sky,
                            cardActions = cardActions,
                            onRunScene = viewModel::runScene,
                            onOpenRoom = { navController.openRoomFromOverview(it) },
                            onOpenProposals = { navController.navigate(PROPOSALS) },
                            onSleep = display::sleepNow,
                            resetKey = overviewResets,
                            dayBand = { app.raum.ui.calendar.TodayBand(sky, onOpen = { navController.navigateTopLevel(TopLevel.CALENDAR) }) },
                            activeRow = {
                                app.raum.ui.overview.ActiveRow(
                                    sonos, household, homeConnect, groheState, movaState, energyState,
                                    onOpenMusic = { groupId ->
                                        requests.openMusicGroup.value = groupId
                                        navController.navigateTopLevel(TopLevel.MUSIC)
                                    },
                                    onOpenAppliance = { haId ->
                                        requests.openAppliance.value = haId
                                        navController.navigateTopLevel(TopLevel.HOUSEHOLD)
                                    },
                                    onOpenEnergy = { navController.navigateTopLevel(TopLevel.ENERGY) },
                                )
                            },
                        )
                    }
                    composable(TopLevel.ROOMS.route) {
                        RoomsScreen(
                            state = state,
                            initialRoomId = null,
                            cardActions = cardActions,
                            onGroupAction = viewModel::roomAction,
                            onAddRoom = viewModel::addRoom,
                            onUpdateRoom = viewModel::updateRoom,
                            onDeleteRoom = viewModel::deleteRoom,
                            onMoveRoom = viewModel::moveRoom,
                            onReorderRooms = viewModel::reorderRooms,
                        )
                    }
                    composable(ROOM_DETAIL, arguments = listOf(navArgument("roomId") { type = NavType.StringType })) { entry ->
                        val roomId = entry.arguments?.getString("roomId")?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                        RoomsScreen(
                            state = state,
                            initialRoomId = roomId,
                            cardActions = cardActions,
                            onGroupAction = viewModel::roomAction,
                            onAddRoom = viewModel::addRoom,
                            onUpdateRoom = viewModel::updateRoom,
                            onDeleteRoom = viewModel::deleteRoom,
                            onMoveRoom = viewModel::moveRoom,
                            onReorderRooms = viewModel::reorderRooms,
                        )
                    }
                    composable(TopLevel.DEVICES.route) {
                        DevicesScreen(
                            state = state,
                            cardActions = cardActions,
                            openAddDialog = openCommissioning,
                            onAddDialogOpened = { requests.openCommissioning.value = false },
                            onGroupAction = viewModel::roomAction,
                            onOpenRoom = { navController.openRoomFromOverview(it) },
                        )
                    }
                    composable(TopLevel.SCENES.route) {
                        ScenesScreen(
                            state = state,
                            onRunScene = viewModel::runScene,
                            onEditScene = { scene -> navController.navigate(if (scene == null) SCENE_NEW else "scenes/${scene.id}/edit") },
                            onDuplicateScene = viewModel::duplicateScene,
                            onDeleteScene = viewModel::deleteScene,
                            onOpenProposals = { navController.navigate(PROPOSALS) },
                            pending = pendingScenes,
                            onCancelScene = viewModel::cancelScene,
                            onRunSceneNow = viewModel::runSceneNow,
                        )
                    }
                    composable(TopLevel.HOUSEHOLD.route) {
                        HouseholdScreen(
                            requestedAppliance = openAppliance,
                            onRequestHandled = { requests.openAppliance.value = null },
                            onOpenSettings = { requests.openSettings.value = "HOME_CONNECT" },
                        )
                    }
                    composable(TopLevel.MUSIC.route) {
                        MusicScreen(
                            requestedGroup = openMusicGroup,
                            onRequestHandled = { requests.openMusicGroup.value = null },
                            onOpenSettings = { requests.openSettings.value = "SONOS" },
                        )
                    }
                    composable(TopLevel.ENERGY.route) {
                        app.raum.ui.energy.EnergyScreen(onOpenSettings = { requests.openSettings.value = "ENERGY" })
                    }
                    composable(TopLevel.CALENDAR.route) {
                        app.raum.ui.calendar.CalendarScreen(onOpenSettings = { requests.openSettings.value = "CALENDAR" })
                    }
                    composable(SCENE_NEW) {
                        SceneEditorScreen(sceneId = null, rooms = state.rooms.map { it.room }, onClose = { navController.popBackStack() })
                    }
                    composable(SCENE_EDIT, arguments = listOf(navArgument("sceneId") { type = NavType.StringType })) { entry ->
                        val sceneId = entry.arguments?.getString("sceneId")?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                        SceneEditorScreen(sceneId = sceneId, rooms = state.rooms.map { it.room }, onClose = { navController.popBackStack() })
                    }
                    composable(TopLevel.AUTOMATIONS.route) {
                        AutomationsScreen(
                            onEdit = { a -> navController.navigate(if (a == null) AUTOMATION_NEW else "automations/${a.id}/edit") },
                            proposals = state.automationProposals,
                            onOpenProposals = { navController.navigate(PROPOSALS) },
                        )
                    }
                    composable(AUTOMATION_NEW) {
                        AutomationEditorScreen(automationId = null, onClose = { navController.popBackStack() })
                    }
                    composable(AUTOMATION_EDIT, arguments = listOf(navArgument("automationId") { type = NavType.StringType })) { entry ->
                        val id = entry.arguments?.getString("automationId")?.let { runCatching { UUID.fromString(it) }.getOrNull() }
                        AutomationEditorScreen(automationId = id, onClose = { navController.popBackStack() })
                    }
                    composable(TopLevel.SETTINGS.route) {
                        SettingsScreen(state = state, onOpenMaintenance = { navController.navigate(MAINTENANCE) }, onOpenProposals = { navController.navigate(PROPOSALS) })
                    }
                    composable(PROPOSALS) {
                        app.raum.ui.proposals.ProposalsScreen(onClose = { navController.popBackStack() })
                    }
                    composable(MAINTENANCE) {
                        MaintenanceScreen(vm = koinViewModel(), onClose = { navController.popBackStack(TopLevel.SETTINGS.route, inclusive = false) })
                    }
                }
            }
        }

        // Szene mit verzögerten Schritten: Leiste unten auf jeder Seite (die früheste zuerst)
        val pendingFirst = pendingScenes.values.minByOrNull { p -> p.next?.let(p::dueAt) ?: p.endsAt }
        if (pendingFirst != null) {
            app.raum.ui.scenes.PendingSceneBar(
                pendingFirst, state.devices.associateBy { it.id }, onCancel = { viewModel.cancelScene(pendingFirst.sceneId) },
                modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp),
            )
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(bottom = if (pendingFirst != null) 92.dp else 16.dp)) { data ->
            val error = lastMessage?.isError == true
            Snackbar(
                snackbarData = data,
                containerColor = if (error) MaterialTheme.colorScheme.errorContainer else MaterialTheme.colorScheme.inverseSurface,
                contentColor = if (error) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.inverseOnSurface,
            )
        }

    // KI-Assistent möchte sich verbinden – auf jedem Bildschirm bestätigen
    app.raum.ui.proposals.AgentPairingDialog()
    app.raum.ui.settings.PanelApiPairingDialog()

    val detailDevice = detailDeviceId?.let { id -> state.devices.firstOrNull { it.id.toString() == id } }
    if (detailDevice != null) {
        DeviceDetailSheet(
            device = detailDevice,
            rooms = state.rooms.map { it.room },
            actions = DeviceDetailActions(
                onCommand = viewModel::send,
                onFavorite = { d, fav -> viewModel.setFavorite(d, fav) },
                onRename = { d, name -> viewModel.rename(d, name) },
                onAssignRoom = { d, room -> viewModel.assignRoom(d, room) },
                onRemove = { d -> viewModel.remove(d) },
                onSwitchAsLight = { d, asLight -> viewModel.setSwitchAsLight(d, asLight) },
            ),
            onDismiss = { detailDeviceId = null },
        )
    } else if (detailDeviceId != null && state.devices.isNotEmpty()) {
        // Gerät wurde entfernt, während das Sheet offen war.
        LaunchedEffect(detailDeviceId) { detailDeviceId = null }
    }
    }
    }
    }
}


/**
 * Navigation als schmale Glasleiste links (Entwurf „Navigation B“): nur Symbole, der gewählte Bereich zeigt zusätzlich
 * seinen Namen. Einstellungen unten in derselben Leiste. Ruhezustand: langer Druck auf die Uhr der Übersicht oder
 * Einstellungen › Display.
 */
@Composable
private fun GlassRail(selected: TopLevel?, hidden: Set<TopLevel>, onNavigate: (TopLevel) -> Unit) {
    Column(
        Modifier.fillMaxHeight().width(RailWidth)
            .background(Brush.horizontalGradient(listOf(Color.Black.copy(alpha = 0.22f), Color.Transparent)))
            .padding(top = 20.dp, bottom = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("raum.", fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = Color.White, style = app.raum.ui.theme.SkyTextStyle)
        Spacer(Modifier.height(14.dp))
        Column(
            Modifier.weight(1f).width(70.dp).clip(RoundedCornerShape(35.dp)).background(Color.White.copy(alpha = 0.14f))
                .border(1.dp, Color.White.copy(alpha = 0.2f), RoundedCornerShape(35.dp)).padding(vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Reihenfolge per langem Druck wie auf dem iPhone-Homescreen; Einstellungen bleiben unten
            val order = app.raum.ui.components.rememberTabOrder("nav")
            val shown = order.sort(TopLevel.entries.filter { it != TopLevel.SETTINGS && it !in hidden }) { it.name }
            app.raum.ui.components.ReorderableLine(
                shown.map { it.name }, itemWidth = 60.dp, itemHeight = 60.dp, spacing = 6.dp,
                onReorder = { keys -> order.reorder(shown.map { it.name }, keys) },
                vertical = true, shape = RoundedCornerShape(30.dp),
            ) { k ->
                val dest = TopLevel.valueOf(k)
                RailItem(dest.icon, dest.selectedIcon, stringResource(dest.shortLabelRes), dest == selected) { onNavigate(dest) }
            }
            Spacer(Modifier.weight(1f))
            Box(Modifier.padding(bottom = 6.dp).width(32.dp).height(1.dp).background(Color.White.copy(alpha = 0.3f)))
            RailItem(Icons.Outlined.Settings, Icons.Filled.Settings, stringResource(R.string.nav_settings), selected == TopLevel.SETTINGS, showLabel = false) {
                onNavigate(TopLevel.SETTINGS)
            }
        }
    }
}

private val RailWidth = 84.dp

/** Ein Eintrag der Leiste: nur das Symbol; gewählt weiß hinterlegt und mit Namen darunter (Einstellungen: zu lang, nur Symbol). */
@Composable
private fun RailItem(icon: ImageVector, selectedIcon: ImageVector, label: String, on: Boolean, showLabel: Boolean = true, onClick: () -> Unit) {
    Column(
        Modifier.size(60.dp).clip(RoundedCornerShape(30.dp)).background(if (on) Color.White else Color.Transparent)
            .clickable(onClickLabel = label, onClick = onClick)
            .semantics(mergeDescendants = true) { contentDescription = label; if (on) selected = true },
        horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
    ) {
        val fg = if (on) Color(0xFF10131F) else Color.White
        Icon(if (on) selectedIcon else icon, null, Modifier.size(if (on && showLabel) 22.dp else 26.dp), tint = fg)
        if (on && showLabel) {
            Spacer(Modifier.height(2.dp))
            Text(label, color = fg, fontSize = 10.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, letterSpacing = 0.sp, softWrap = false)
        }
    }
}

/** „Alle Lichter aus“ bzw. „3 Lichter an“. */
@Composable
fun lightsStatus(lightsOn: Int): String =
    if (lightsOn == 0) stringResource(R.string.lights_all_off) else pluralStringResource(R.plurals.lights_on, lightsOn, lightsOn)

/**
 * Raum aus der Übersicht öffnen – als Wechsel in den Bereich „Räume“, nicht als Seite auf dem Stapel der Übersicht:
 * Sonst speichert der Tipp auf „Übersicht“ den Raum mit und stellt ihn sofort wieder her.
 */
private fun NavHostController.openRoomFromOverview(roomId: UUID) {
    navigate("rooms/$roomId") {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
    }
}

/** Zurück zum Start: nur die Übersicht auf dem Stapel, gespeicherte Stapel der anderen Bereiche verworfen. */
private fun NavHostController.resetToOverview() {
    navigate(TopLevel.OVERVIEW.route) {
        popUpTo(graph.findStartDestination().id)
        launchSingleTop = true
    }
    TopLevel.entries.filter { it != TopLevel.OVERVIEW }.forEach { clearBackStack(it.route) }
}

/** Wechsel zwischen den Hauptbereichen: je Bereich eigener, gespeicherter Stapel. */
private fun NavHostController.navigateTopLevel(dest: TopLevel) {
    navigate(dest.route) {
        popUpTo(graph.findStartDestination().id) { saveState = true }
        launchSingleTop = true
        // Übersicht hat keine Unterseiten. Beim Speichern ordnet Navigation den abgeräumten Stapel auch dem Ziel von
        // popUpTo (= Übersicht) zu – mit restoreState käme z. B. ein aus der Übersicht geöffneter Raum immer wieder.
        restoreState = dest != TopLevel.ROOMS && dest != TopLevel.OVERVIEW
    }
}
