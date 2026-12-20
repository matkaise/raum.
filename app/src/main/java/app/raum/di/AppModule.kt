package app.raum.di

import app.raum.data.preferences.MatterMode
import app.raum.matter.chip.ChipMatterController
import app.raum.matter.bridge.BridgeSync
import app.raum.matter.bridge.MockMatterBridge
import app.raum.matter.bridge.ChipMatterBridge
import app.raum.matter.bridge.MatterBridge
import app.raum.ui.settings.ShareViewModel
import app.raum.BuildConfig
import app.raum.data.weather.UrlConnectionHttp
import app.raum.data.weather.WeatherService
import app.raum.data.preferences.SecurePrefsStore
import app.raum.data.preferences.SettingsStore
import app.raum.i18n.AndroidStrings
import app.raum.i18n.LocaleController
import app.raum.i18n.Strings
import app.raum.platform.display.DisplayActuator
import app.raum.platform.display.DisplayController
import app.raum.platform.display.ScreenPower
import app.raum.platform.kiosk.KioskManager
import app.raum.platform.sensors.AmbientSensors
import app.raum.platform.service.CrashRecorder
import app.raum.security.AdminPinStore
import app.raum.security.MaintenanceSession
import java.io.File
import app.raum.CoreStartup
import app.raum.data.database.RaumDatabase
import app.raum.history.SensorHistory
import app.raum.history.SensorHistorySource
import app.raum.data.database.RoomHomeRepository
import app.raum.diagnostics.EventLog
import app.raum.automation.engine.AutomationEngine
import app.raum.automation.DynamicZoneClock
import app.raum.diagnostics.DeviceEventRecorder
import app.raum.data.database.PersistentEventLog
import app.raum.domain.repositories.HomeRepository
import app.raum.domain.usecases.DeviceService
import app.raum.domain.usecases.SceneRunner
import app.raum.domain.usecases.UiMessageBus
import app.raum.matter.controller.MatterController
import app.raum.matter.controller.mock.MockMatterController
import app.raum.ui.HomeViewModel
import app.raum.ui.UiRequests
import app.raum.platform.network.NetworkController
import app.raum.data.geo.CityIndex
import app.raum.ui.onboarding.OnboardingViewModel
import app.raum.platform.SystemCheck
import app.raum.ui.devices.CommissioningViewModel
import app.raum.ui.settings.SettingsViewModel
import app.raum.ui.settings.AgentsViewModel
import app.raum.ui.settings.PanelApiViewModel
import app.raum.ui.proposals.ProposalsViewModel
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.koin.android.ext.koin.androidContext
import org.koin.core.module.dsl.viewModel
import org.koin.core.module.dsl.viewModelOf
import app.raum.ui.scenes.SceneEditorViewModel
import app.raum.ui.automations.AutomationEditorViewModel
import app.raum.ui.automations.AutomationsViewModel
import app.raum.ui.appliance.ApplianceViewModel
import app.raum.ui.appliance.DataMaintenanceViewModel
import app.raum.data.backup.BackupService
import app.raum.data.reset.ResetService
import app.raum.matter.controller.mock.MockHomeSeed
import app.raum.platform.update.UpdateInstaller
import java.util.UUID
import org.koin.dsl.module
import app.raum.platform.bluetooth.BluetoothAccess
import app.raum.security.KeystoreSecretStore
import app.raum.thread.BorderRouterDiscovery
import app.raum.thread.NetworkCredentialStore
import app.raum.thread.NsdBorderRouterDiscovery
import app.raum.thread.ThreadService
import app.raum.ui.settings.ThreadViewModel
import app.raum.grohe.GroheAuth
import app.raum.grohe.GroheCloudBackend
import app.raum.grohe.GrohePrefs
import app.raum.grohe.GroheService
import app.raum.homeconnect.HcAuth
import app.raum.homeconnect.HcBudget
import app.raum.homeconnect.HcCloudBackend
import app.raum.homeconnect.HcPrefs
import app.raum.homeconnect.HomeConnectService
import app.raum.homeconnect.UrlConnectionHcHttp
import app.raum.ui.household.HouseholdViewModel
import app.raum.ui.music.MusicViewModel

val appModule = module {
    /** Anwendungsweiter Scope für den Core; überlebt Activity-Neustarts (M5: Foreground Service). */
    single<CoroutineScope> { CoroutineScope(SupervisorJob() + Dispatchers.Default) }

    single { PersistentEventLog(get<RaumDatabase>().eventLogDao(), get()) }
    single { EventLog(sink = get<PersistentEventLog>()) }
    single { UiMessageBus() }
    single { SettingsStore(androidContext()) }
    single { app.raum.data.preferences.TabOrderStore(androidContext()) }
    single<app.raum.data.preferences.TabOrders> { get<app.raum.data.preferences.TabOrderStore>() }
    single { LocaleController(get<SettingsStore>().language) }
    single<Strings> { AndroidStrings(androidContext(), get()) }

    // Echter Controller (Matter-SDK) oder Simulation – Einstellungen → Matter und Thread, gilt ab Neustart.
    // Beide starten leer; bekannte Geräte stellt CoreStartup aus der Datenbank wieder her (resume).
    single<MatterController> {
        when (get<SettingsStore>().matterMode) {
            MatterMode.MATTER -> ChipMatterController(androidContext(), get(), SecurePrefsStore(androidContext()), get(), get(), network = get())
            MatterMode.SIMULATION -> MockMatterController(scope = get(), seed = emptyList(), fabricStore = SecurePrefsStore(androidContext()), credentials = get())
        }
    }

    single { RaumDatabase.create(androidContext()) }
    single { RoomHomeRepository(get(), get()) }
    single<HomeRepository> { get<RoomHomeRepository>() }
    single {
        val settings = get<SettingsStore>()
        AutomationEngine(
            repository = get(),
            deviceService = get(),
            sceneRunner = get(),
            messages = get(),
            log = get(),
            location = { settings.location.value },
            scope = get(),
            strings = get(),
            temperatureUnit = { settings.temperatureUnit.value },
            clock = DynamicZoneClock,
        )
    }
    single { DeviceEventRecorder(get(), get(), get(), get()) }
    single { SensorHistory(get<RaumDatabase>().sensorSampleDao(), get<DeviceService>().confirmedDevices, get()) }
    single<SensorHistorySource> { get<SensorHistory>() }

    // --- Appliance-Betrieb (M5) ---
    single { CrashRecorder(File(androidContext().filesDir, "last_crash.txt")) }
    single { KioskManager(androidContext()) }
    single { AmbientSensors(androidContext()) }
    single { ScreenPower(androidContext(), get()) }
    single {
        val sensors = get<AmbientSensors>()
        val screen = get<ScreenPower>()
        val store = get<SettingsStore>()
        DisplayController(
            settings = store.display,
            lux = sensors.lux,
            proximityNear = sensors.near,
            scope = get(),
            canTurnOff = { screen.canTurnOff },
            restingNear = store.proximityResting,
            onRestingLearned = { store.proximityResting = it },
            log = { android.util.Log.i("raum.sensors", it) },
        )
    }
    single { DisplayActuator(get(), get(), get(), get()) }
    single { AdminPinStore(SecurePrefsStore(androidContext())) }
    single { MaintenanceSession() }

    // --- Stabilisierung (M7) ---
    single { BackupService(get(), get(), get(), get(), get()) }
    single { ResetService(androidContext(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get<app.raum.data.preferences.TabOrderStore>(), agents = get(), calendar = get(), energy = get(), panelApi = get()) }
    single { UpdateInstaller(androidContext(), get(), get()) }

    // --- Erstinbetriebnahme ---
    single { SystemCheck(androidContext(), get(), get()) }
    single { UiRequests() }
    single { NetworkController(androidContext(), get()) }
    // --- Thread und neue Geräte (M6) ---
    // Ein gemeinsamer Zugangsdatenspeicher für alle Dienste (ein Keystore-Schlüssel, ein Cache)
    single<app.raum.security.SecretStore> { KeystoreSecretStore(androidContext()) }
    // Netz und Uhr nach dem Booten – Cloud-Dienste und Matter warten darauf, statt ins Leere zu laufen
    single<app.raum.platform.network.NetworkSignals> { app.raum.platform.network.AndroidNetworkSignals(androidContext(), get()) }
    single { NetworkCredentialStore(get(), SecurePrefsStore(androidContext())) }
    single { BluetoothAccess(androidContext(), get()) }
    single<BorderRouterDiscovery> { NsdBorderRouterDiscovery(androidContext(), get()) }
    single { ThreadService(androidContext(), get(), get(), get(), get(), get(), get()) }
    // raum. als Matter-Bridge – bis M2 simuliert (Kopplungen dauerhaft gespeichert)
    single<MatterBridge> {
        when (get<SettingsStore>().matterMode) {
            MatterMode.MATTER -> ChipMatterBridge(androidContext(), SecurePrefsStore(androidContext()))
            // Test: echte Bridge mit den simulierten Geräten (nur Debug, nur mit Markierungsdatei) – so lassen sich
            // Thermostat- und Storenbefehle über die Bridge prüfen, ohne echte Geräte zu bewegen
            MatterMode.SIMULATION ->
                if (BuildConfig.DEBUG && File(androidContext().filesDir, "bridge-real-in-simulation").exists()) {
                    ChipMatterBridge(androidContext(), SecurePrefsStore(androidContext()))
                } else {
                    MockMatterBridge(SecurePrefsStore(androidContext()))
                }
        }
    }
    single { BridgeSync(get(), get(), get<SettingsStore>(), get(), get()) }
    // Wetter (MET Norway, freiwillig). Nutzungsbedingungen: eindeutiger User-Agent mit Kontakt.
    single {
        val contact = BuildConfig.WEATHER_CONTACT.takeIf { it.isNotBlank() }?.let { " $it" } ?: ""
        WeatherService(
            settings = get<SettingsStore>(), cacheFile = File(androidContext().filesDir, "weather.json"), http = UrlConnectionHttp(),
            userAgent = "raum-panel/${BuildConfig.VERSION_NAME}$contact", log = get(), strings = get(),
        )
    }
    single { CityIndex { androidContext().assets.open(CityIndex.ASSET) } }
    // Ortssuche: online (Open-Meteo, nur der Suchbegriff) mit der eingebauten Liste als Rückfall
    single { app.raum.data.geo.PlaceSearch(get(), UrlConnectionHttp(timeoutMs = 5_000), "raum-panel/${BuildConfig.VERSION_NAME}") }
    // Home Connect (Bosch/Siemens-Hausgeräte über die BSH-Cloud, freiwillig – ab Werk aus). Tokens im Keystore.
    single { HcPrefs(androidContext()) }
    single { HcAuth(get(), UrlConnectionHcHttp(), builtInSecret = BuildConfig.HC_CLIENT_SECRET) }
    single { HcBudget(get<HcPrefs>()) }
    // Grohe Blue (inoffizielle Grohe-Cloud, freiwillig – ab Werk aus). Tokens im Keystore.
    single { GroheAuth(get(), UrlConnectionHcHttp()) }
    single {
        GroheService(
            settings = GrohePrefs(androidContext()), auth = get(),
            cloud = GroheCloudBackend(get(), UrlConnectionHcHttp()),
            log = get(), strings = get(), network = get(),
        )
    }
    // MOVA-Saug- und Mähroboter (inoffizielle MOVA-Cloud, freiwillig – ab Werk aus). Nur das Refresh-Token im Keystore.
    single { app.raum.mova.MovaAuth(get(), UrlConnectionHcHttp()) }
    single {
        app.raum.mova.MovaService(
            settings = app.raum.mova.MovaPrefs(androidContext()), auth = get(),
            cloud = app.raum.mova.MovaCloudBackend(
                get(), UrlConnectionHcHttp(),
                debugDir = if (BuildConfig.DEBUG) java.io.File(androidContext().filesDir, "mova_debug") else null,
            ),
            log = get(), strings = get(), network = get(),
        )
    }
    single {
        val locale = get<LocaleController>()
        val language = { locale.locale().toLanguageTag() }
        HomeConnectService(
            settings = get<HcPrefs>(), auth = get(), budget = get(),
            cloud = HcCloudBackend(get(), UrlConnectionHcHttp(), get(), language),
            language = language, log = get(), strings = get(), builtInClientId = BuildConfig.HC_CLIENT_ID, network = get(),
        )
    }

    // Sonos (lokal über UPnP, ohne Cloud – ab Werk an; die Seite erscheint erst, wenn Lautsprecher gefunden sind)
    single { app.raum.sonos.SocketSonosTransport() }
    single { app.raum.sonos.SonosArt(get<app.raum.sonos.SocketSonosTransport>(), allowOnline = { get<app.raum.sonos.SonosService>().onlineArt.value }) }
    single {
        app.raum.sonos.SonosService(
            settings = app.raum.sonos.SonosPrefs(androidContext()), api = app.raum.sonos.UpnpSonosApi(get<app.raum.sonos.SocketSonosTransport>()),
            discovery = app.raum.sonos.SsdpSonosDiscovery(androidContext()), log = get(), strings = get(),
        )
    }

    // Kalender (iCloud per CalDAV, Google und andere per Link; nur lesen – ab Werk aus). Zugänge und Links im Keystore.
    single {
        app.raum.calendar.CalendarService(
            store = app.raum.calendar.CalendarPrefs(androidContext()), secrets = get(),
            http = app.raum.calendar.SocketCalHttp("raum-panel/${BuildConfig.VERSION_NAME}"),
            log = get(), strings = get(), network = get(),
            cacheFile = File(androidContext().noBackupFilesDir, "calendar_cache.json"),
        )
    }

    // Energie: Wallbox/Auto und Stromzähler im Heimnetz (ab Werk aus – erst mit eingetragenen Adressen)
    single {
        app.raum.energy.EnergyService(
            settings = app.raum.energy.EnergyPrefs(androidContext()), transport = app.raum.energy.LocalEnergyTransport(),
            log = get(), strings = get(), network = get(),
        )
    }

    single { CoreStartup(get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), get(), calendar = get(), energy = get(), panelApi = get()) }

    single { DeviceService(get(), get(), get(), get(), get(), get()) }
    // Haushaltsgeräte in Szenen (Home Connect, MOVA)
    single { app.raum.appliances.ApplianceBridge(hc = get(), mova = get(), grohe = get(), scope = get(), log = get(), strings = get()) }
    single { SceneRunner(get(), get(), get(), get(), appliances = get<app.raum.appliances.ApplianceBridge>(), scope = get()) }

    // KI-Assistenten (MCP): nur Vorschläge, Bestätigung am Panel
    single { app.raum.agent.AgentClientStore(app.raum.agent.AgentPrefsStore(androidContext())) }
    single { app.raum.agent.AgentPairing(get()) }
    single {
        val settings = get<SettingsStore>()
        val deviceService = get<DeviceService>()
        val engine = get<AutomationEngine>()
        app.raum.agent.ProposalService(
            store = app.raum.agent.RoomProposalStore(get<RaumDatabase>().agentProposalDao()),
            repository = get(),
            devices = { deviceService.devices.value },
            hasLocation = { settings.location.value != null },
            log = get(),
            strings = get(),
            sceneIcons = app.raum.ui.components.RaumIcons.scenes.keys,
            onAutomationSaved = engine::resume,
        )
    }
    single {
        val settings = get<SettingsStore>()
        val strings = get<Strings>()
        val locale = get<LocaleController>()
        val deviceService = get<DeviceService>()
        val repository = get<HomeRepository>()
        val sceneRunner = get<SceneRunner>()
        val clients = get<app.raum.agent.AgentClientStore>()
        val pairing = get<app.raum.agent.AgentPairing>()
        val proposals = get<app.raum.agent.ProposalService>()
        val context = androidContext()
        val template by lazy { context.assets.open(app.raum.agent.AgentPairingPage.ASSET).bufferedReader().use { it.readText() } }
        val tools = app.raum.agent.AgentTools(
            proposals,
            describer = {
                app.raum.automation.AutomationDescriber(
                    deviceService.devices.value.associateBy { it.id }, repository.scenes.value.associate { it.id to it.name },
                    strings, settings.temperatureUnit.value, locale.locale(),
                )
            },
            runScene = { scene -> sceneRunner.run(scene).failedDevices },
        )
        val mcp = app.raum.agent.McpEndpoint(tools, BuildConfig.VERSION_NAME, app.raum.agent.AgentTools.INSTRUCTIONS)
        val limiter = app.raum.agent.RequestLimiter()
        app.raum.agent.AgentService(
            enabled = settings.agentsEnabled,
            setEnabledPref = settings::setAgentsEnabled,
            clients = clients,
            pairing = pairing,
            proposals = proposals,
            router = { onActivity ->
                app.raum.agent.AgentRouter(
                    clients, pairing, mcp,
                    page = { app.raum.agent.AgentPairingPage.render(template, strings, locale.locale().language) },
                    limiter = limiter, onActivity = onActivity,
                )
            },
        )
    }

    // Lokale Schnittstelle für Hausautomationen (Home Assistant & Co.): Display schalten, Sensoren lesen
    single {
        val settings = get<SettingsStore>()
        val strings = get<Strings>()
        val locale = get<LocaleController>()
        val context = androidContext()
        val clients = app.raum.agent.AgentClientStore(app.raum.agent.AgentPrefsStore(context, "raum_panel_api"))
        val pairing = app.raum.agent.AgentPairing(clients)
        val control = app.raum.panelapi.DisplayPanelControl(get(), get(), strings)
        val template by lazy { context.assets.open(app.raum.panelapi.PanelApiPage.ASSET).bufferedReader().use { it.readText() } }
        val limiter = app.raum.agent.RequestLimiter()
        app.raum.panelapi.PanelApiService(
            enabled = settings.panelApiEnabled,
            setEnabledPref = settings::setPanelApiEnabled,
            clients = clients,
            pairing = pairing,
            router = {
                app.raum.panelapi.PanelApiRouter(
                    clients, pairing,
                    page = { app.raum.panelapi.PanelApiPage.render(template, strings, locale.locale().language) },
                    limiter = limiter, panel = control,
                )
            },
        )
    }

    viewModelOf(::HomeViewModel)
    viewModelOf(::AgentsViewModel)
    viewModelOf(::PanelApiViewModel)
    viewModelOf(::ProposalsViewModel)
    viewModelOf(::CommissioningViewModel)
    viewModelOf(::SettingsViewModel)
    viewModelOf(::AutomationsViewModel)
    viewModelOf(::ApplianceViewModel)
    viewModelOf(::DataMaintenanceViewModel)
    viewModelOf(::OnboardingViewModel)
    viewModelOf(::ShareViewModel)
    viewModelOf(::ThreadViewModel)
    viewModelOf(::HouseholdViewModel)
    viewModelOf(::MusicViewModel)
    viewModel { params -> AutomationEditorViewModel(params.getOrNull<UUID>(), get(), get(), get(), get(), get(), get(), get()) }
    viewModel { params -> SceneEditorViewModel(params.getOrNull<UUID>(), get(), get(), get(), get(), get(), get(), get<app.raum.appliances.ApplianceBridge>()) }
}
