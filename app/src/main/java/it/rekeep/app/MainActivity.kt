package it.rekeep.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions
import androidx.activity.result.contract.ActivityResultContracts.RequestPermission
import androidx.activity.result.contract.ActivityResultContracts.StartIntentSenderForResult
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import it.rekeep.app.dashboard.ScanActions
import it.rekeep.app.dashboard.ScanDashboard
import it.rekeep.app.dashboard.canRead
import it.rekeep.app.permissions.MediaAccess
import it.rekeep.app.permissions.MediaAccessStatus
import it.rekeep.app.permissions.MediaPermissions
import it.rekeep.app.review.ReviewPanel
import it.rekeep.app.review.ReviewScreen
import it.rekeep.app.review.ReviewViewModel
import it.rekeep.app.trash.LocationAccess
import it.rekeep.app.trash.TrashPanel
import it.rekeep.app.trash.TrashScreen
import it.rekeep.app.trash.TrashStep
import it.rekeep.app.trash.marked
import it.rekeep.app.trash.trashRequest
import it.rekeep.app.video.ExportActions
import it.rekeep.app.video.ExportPanel
import it.rekeep.app.video.ExportRequest
import it.rekeep.app.video.Exports
import it.rekeep.app.video.VideoScreen
import it.rekeep.app.video.openVideo
import it.rekeep.app.work.ScanCoordinator
import it.rekeep.app.work.ScanStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var appearance by mutableStateOf(Appearance.DARK)
    internal var readMediaPermissions: (Context) -> MediaAccess = MediaPermissions::read
    internal var mediaAccess by mutableStateOf(MediaAccess(false, false, false, MediaAccessStatus.DENIED))
        private set
    private var requestDeclined by mutableStateOf(false)
    private val scans by lazy { ScanCoordinator(this) }
    private val review by viewModels<ReviewViewModel>()
    private val accessRequest = registerForActivityResult(RequestMultiplePermissions()) {
        refreshMediaAccess()
        // Android can stop showing the dialog after repeated refusals. Settings remains available.
        requestDeclined = !mediaAccess.canRead
    }
    private var readsLocation by mutableStateOf(false)
    private var locationRefused by mutableStateOf(false)
    private val locationRequest = registerForActivityResult(RequestPermission()) { granted ->
        refreshMediaAccess()
        locationRefused = !granted
    }
    /** Kept while Android asks for a permission. Without it the user can tap again. */
    private var export: ExportRequest? = null
    private val exportRequest = registerForActivityResult(RequestPermission()) { granted ->
        // Without the notification the export works all the same. Without the folder of Android 8 and 9 it cannot.
        export?.let { if (granted || Build.VERSION.SDK_INT > Build.VERSION_CODES.P) Exports.start(this, it) }
        export = null
    }
    private val exportActions = ExportActions(
        start = { request ->
            val needed = when {
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU -> android.Manifest.permission.POST_NOTIFICATIONS
                Build.VERSION.SDK_INT <= Build.VERSION_CODES.P -> android.Manifest.permission.WRITE_EXTERNAL_STORAGE
                else -> null
            }
            if (needed == null || checkSelfPermission(needed) == PackageManager.PERMISSION_GRANTED) {
                Exports.start(this, request)
            } else {
                export = request
                exportRequest.launch(needed)
            }
        },
        cancel = { Exports.of(this).cancel() },
        dismiss = { Exports.of(this).dismiss() },
    )
    private val trashRequest = registerForActivityResult(StartIntentSenderForResult()) { review.trash.answered() }
    private val scanActions = ScanActions(
        requestAccess = { accessRequest.launch(MediaPermissions.requestPermissions()) },
        openSettings = {
            startActivity(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)),
            )
        },
        start = { scans.startOrResume() },
        pause = { scans.pause() },
        retry = {
            // Work queued under earlier grants would otherwise keep the unique slot and block the retry.
            scans.pause()
            scans.retry()
        },
    )

    override fun onResume() {
        super.onResume()
        refreshMediaAccess()
        scans.refreshAccess()
        review.session.resume()
        review.trash.resume()
        review.video.resume()
    }

    /** Only while ReKeep is on screen. The files were just read again. */
    private fun askTheSystem(request: TrashStep.Asking) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || !review.trash.launching()) return
        try {
            trashRequest.launch(IntentSenderRequest.Builder(trashRequest(contentResolver, request).intentSender).build())
        } catch (_: RuntimeException) {
            // The files or the volume are gone meanwhile, or this device has no such dialog.
            review.trash.failed()
        }
    }

    private fun refreshMediaAccess() {
        mediaAccess = readMediaPermissions(this)
        readsLocation = MediaPermissions.readsLocation(this)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val preferences = getSharedPreferences("appearance", MODE_PRIVATE)
        appearance = Appearance.fromPreference(preferences.getString("theme", null))
        updateSystemBars()

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                review.trash.state.collect { state -> (state.step as? TrashStep.Asking)?.let(::askTheSystem) }
            }
        }
        setContent {
            val lightTheme = appearance == Appearance.LIGHT
            MaterialTheme(colorScheme = if (lightTheme) LightColors else DarkColors) {
                // The Compose test rule would otherwise deliver these states on background threads.
                val scan by remember { scans.observe() }
                    .collectAsState(initial = null, context = Dispatchers.Main.immediate)
                val state by review.session.state.collectAsState(context = Dispatchers.Main.immediate)
                val trash by review.trash.state.collectAsState(context = Dispatchers.Main.immediate)
                val video by review.video.state.collectAsState(context = Dispatchers.Main.immediate)
                val exported by Exports.of(this).state.collectAsState(context = Dispatchers.Main.immediate)
                val marked = remember(state.choices) { state.choices.marked() }
                val screens = rememberSaveableStateHolder()
                if (state.category == null) SideEffect { screens.removeState(REVIEW) }
                val location = LocationAccess(readsLocation, locationRefused, { askLocation() }, scanActions.openSettings)
                if (trash.open) {
                    TrashScreen(trash, marked, review.trash, location, review.session::unmark, review.previews::load, state.choices.wholeGroups)
                    return@MaterialTheme
                }
                video?.let { editing ->
                    BackHandler { review.video.close() }
                    VideoScreen(editing, review.video, ::openVideo, exported, exportActions)
                    return@MaterialTheme
                }
                if (state.category != null) {
                    BackHandler { review.session.back() }
                    // The grid stays where it was while the editor or the bin is open.
                    screens.SaveableStateProvider(REVIEW) {
                        ReviewScreen(
                            state, review.session, review.previews::load, review.trash::open,
                            // Later versions have the bin, which asks when it needs it.
                            location.takeIf { Build.VERSION.SDK_INT == Build.VERSION_CODES.Q }, review.video::open,
                        )
                    }
                    return@MaterialTheme
                }
                HomeScreen(
                    lightTheme = lightTheme,
                    onLightThemeChange = { enabled ->
                        appearance = if (enabled) Appearance.LIGHT else Appearance.DARK
                        preferences.edit().putString("theme", appearance.preferenceValue).apply()
                        updateSystemBars()
                    },
                ) {
                    ExportPanel(exported, exportActions)
                    ScanDashboard(mediaAccess, scan, requestDeclined, scanActions)
                    if (mediaAccess.canRead && scan?.status == ScanStatus.COMPLETE) {
                        ReviewPanel(mediaAccess, review.session::open)
                    }
                    if (mediaAccess.canRead) TrashPanel(marked, trash, review.trash::open)
                }
            }
        }
    }

    private fun askLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            locationRequest.launch(android.Manifest.permission.ACCESS_MEDIA_LOCATION)
        }
    }

    private fun updateSystemBars() {
        val transparent = android.graphics.Color.TRANSPARENT
        val style = when (appearance) {
            Appearance.LIGHT -> SystemBarStyle.light(transparent, 0x66000000)
            Appearance.DARK -> SystemBarStyle.dark(transparent)
        }
        enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
    }
}

private const val REVIEW = "review"

private val DarkColors = darkColorScheme(
    primary = Color(0xFFA5F4CC),
    onPrimary = Color(0xFF062C1B),
    background = Color.Black,
    onBackground = Color(0xFFF0F5F2),
    surface = Color(0xFF111613),
    onSurface = Color(0xFFF0F5F2),
    surfaceVariant = Color(0xFF202C26),
    onSurfaceVariant = Color(0xFFBCCBC2),
    outline = Color(0xFF82948A),
)

private val LightColors = lightColorScheme(
    primary = Color(0xFF176443),
    onPrimary = Color.White,
    background = Color(0xFFF5FAF7),
    onBackground = Color(0xFF101A16),
    surface = Color.White,
    onSurface = Color(0xFF101A16),
    surfaceVariant = Color(0xFFE2EDE6),
    onSurfaceVariant = Color(0xFF40574B),
    outline = Color(0xFF60776B),
)

@Composable
internal fun HomeScreen(
    lightTheme: Boolean,
    onLightThemeChange: (Boolean) -> Unit,
    dashboard: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    Box(
        modifier = Modifier.fillMaxSize().background(colors.background).safeDrawingPadding(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Column(
            modifier = Modifier.widthIn(max = 560.dp).fillMaxWidth()
                .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 28.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Image(
                    painter = painterResource(R.drawable.ic_rekeep_mark),
                    contentDescription = null,
                    modifier = Modifier.size(36.dp),
                    colorFilter = ColorFilter.tint(colors.primary),
                )
                Text(
                    text = stringResource(R.string.app_name),
                    modifier = Modifier.semantics { heading() },
                    style = typography.headlineMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onBackground,
                )
            }
            Text(
                text = stringResource(R.string.phase),
                color = colors.primary,
                style = typography.labelLarge,
            )
            Spacer(Modifier.height(6.dp))
            dashboard()
            // Without touch the first focus is often here, while the dashboard still loads. Lower it would scroll the page.
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = colors.surface,
                contentColor = colors.onSurface,
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp)
                        .toggleable(lightTheme, role = Role.Switch, onValueChange = onLightThemeChange)
                        .padding(horizontal = 18.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = stringResource(R.string.light_theme),
                        style = typography.titleMedium,
                        modifier = Modifier.weight(1f),
                    )
                    Switch(checked = lightTheme, onCheckedChange = null)
                }
            }
            InfoPanel(stringResource(R.string.build_title)) {
                Text(
                    text = stringResource(
                        R.string.build_details,
                        BuildConfig.VERSION_NAME,
                        BuildConfig.VERSION_CODE,
                    ),
                    color = colors.primary,
                    style = typography.bodyLarge,
                    fontFamily = FontFamily.Monospace,
                )
                DetailText(stringResource(R.string.build_hint))
            }
            InfoPanel(stringResource(R.string.privacy_title)) {
                DetailText(stringResource(R.string.privacy_status))
                DetailText(stringResource(R.string.privacy_similar))
                DetailText(stringResource(R.string.privacy_files))
            }
        }
    }
}

@Composable
internal fun InfoPanel(title: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text(
                text = title,
                modifier = Modifier.semantics { heading() },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
            )
            content()
        }
    }
}

@Composable
internal fun DetailText(text: String) {
    Text(
        text = text,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = MaterialTheme.typography.bodyMedium,
    )
}
