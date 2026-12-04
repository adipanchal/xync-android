package com.theadidev.xync.ui

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.BlurEffect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TileMode
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.layer.GraphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.theadidev.xync.clipboard.readClipboardText
import com.theadidev.xync.connection.XyncService
import com.theadidev.xync.connection.QrPairing
import kotlinx.coroutines.flow.MutableStateFlow
import com.theadidev.xync.graph
import kotlinx.coroutines.launch

enum class Screen { Home, Battery, Pair }

enum class Tab { Home, Permissions, Settings }

class MainActivity : ComponentActivity() {
    /** While Xync is in the foreground Android lets us see clipboard changes directly. */
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener {
        graph.clipboard.sendLocal(readClipboardText(this))
    }

    override fun onResume() {
        super.onResume()
        XyncService.start(this) // also drops the status notification once the permissions it stands in for are there
        graph.wallpaper.recheckAccess() // just granted All files access: the Mac gets the real wallpaper
        getSystemService(ClipboardManager::class.java).addPrimaryClipChangedListener(clipListener)
    }

    override fun onPause() {
        getSystemService(ClipboardManager::class.java).removePrimaryClipChangedListener(clipListener)
        super.onPause()
    }

    /** A pairing QR code opened from outside the app (camera app), waiting for the user's OK. */
    private val linkedQr = MutableStateFlow<QrPairing?>(null)

    private fun takeLink(intent: Intent?) {
        val data = intent?.data ?: return
        if (intent.action != Intent.ACTION_VIEW || !QrPairing.looksLikeOne(data.toString())) return
        linkedQr.value = QrPairing.parse(data.toString())
        if (linkedQr.value == null) Toast.makeText(this, "That Xync code isn't valid. Scan the one on your Mac's screen.", Toast.LENGTH_LONG).show()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        takeLink(intent)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        if (savedInstanceState == null) takeLink(intent)
        val prefs = getSharedPreferences("xync_ui", MODE_PRIVATE)
        if (graph.pairing.current != null) prefs.edit().putBoolean("onboarded", true).apply() // existing users skip the intro
        setContent {
            XyncTheme {
                RuntimePermissions()
                val link by linkedQr.collectAsStateWithLifecycle()
                link?.let { QrLinkDialog(it) { linkedQr.value = null } }
                val paired by graph.pairing.paired.collectAsStateWithLifecycle()
                var onboarded by rememberSaveable { mutableStateOf(prefs.getBoolean("onboarded", false)) }
                var screen by rememberSaveable { mutableStateOf(Screen.Home) }
                var tab by rememberSaveable { mutableStateOf(Tab.Home) }
                BackHandler(enabled = screen != Screen.Home || tab != Tab.Home) { if (screen != Screen.Home) screen = Screen.Home else tab = Tab.Home }
                if (!onboarded || (paired == null && screen != Screen.Battery)) {
                    if (screen == Screen.Battery) BatteryScreen(onBack = { screen = Screen.Home })
                    else OnboardingScreen(startAtConnect = onboarded, onBattery = { screen = Screen.Battery }) {
                        prefs.edit().putBoolean("onboarded", true).apply(); onboarded = true; screen = Screen.Home; tab = Tab.Home
                    }
                } else when (screen) {
                    Screen.Home -> MainTabs(tab, onTab = { tab = it }, onOpen = { screen = it })
                    Screen.Battery -> BatteryScreen(onBack = { screen = Screen.Home })
                    Screen.Pair -> PairScreen(onDone = { screen = Screen.Home })
                }
            }
        }
    }
}

/** The three tabs, with a bar floating over the page. */
@Composable
private fun MainTabs(tab: Tab, onTab: (Tab) -> Unit, onOpen: (Screen) -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) { tick++; onPauseOrDispose { } }
    @Suppress("UNUSED_EXPRESSION") tick
    val left = setupStepsLeft(ctx)
    val page = rememberGraphicsLayer() // the page as drawn, for the blur behind the bar
    Box(Modifier.fillMaxSize()) {
        Box(Modifier.fillMaxSize().drawWithContent { page.record { this@drawWithContent.drawContent() }; drawLayer(page) }) {
            when (tab) {
                Tab.Home -> HomeTab(onOpen = onOpen, onPermissions = { onTab(Tab.Permissions) })
                Tab.Permissions -> PermissionsTab(onBattery = { onOpen(Screen.Battery) })
                Tab.Settings -> SettingsTab(onOpen = onOpen)
            }
        }
        TabBar(tab, left, onTab, page, Modifier.align(Alignment.BottomCenter))
    }
    PairingPrompt()
}

/** Small floating pill like the one in Samsung's own apps: translucent, with the [page] blurred behind it. */
@Composable
private fun TabBar(tab: Tab, badge: Int, onTab: (Tab) -> Unit, page: GraphicsLayer, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    val dark = isSystemInDarkTheme()
    val canBlur = Build.VERSION.SDK_INT >= 31
    val glass = Color(if (dark) 0xFF2E2E33 else 0xFFF4F4F8).copy(alpha = if (canBlur) 0.72f else 0.97f)
    val highlight = tonal(colors.primary)
    val edge = if (dark) Color.White.copy(alpha = 0.12f) else Color.Black.copy(alpha = 0.06f)
    val blurred = rememberGraphicsLayer()
    var position by remember { mutableStateOf(Offset.Zero) }
    Row(
        modifier.navigationBarsPadding().padding(bottom = 8.dp)
            .shadow(14.dp, CircleShape, ambientColor = Color.Black.copy(alpha = 0.25f), spotColor = Color.Black.copy(alpha = 0.35f)).clip(CircleShape)
            .border(1.dp, edge, CircleShape)
            .onGloballyPositioned { position = it.positionInRoot() }
            .drawBehind {
                if (canBlur) {
                    val radius = 18.dp.toPx()
                    blurred.renderEffect = BlurEffect(radius, radius, TileMode.Clamp)
                    blurred.record { drawRect(colors.background); translate(-position.x, -position.y) { drawLayer(page) } }
                    drawLayer(blurred)
                }
                drawRect(glass)
            }
            .padding(4.dp),
    ) {
        listOf(
            Triple(Tab.Home, "Home", Icons.Outlined.Home to Icons.Rounded.Home),
            Triple(Tab.Permissions, "Permissions", Icons.Outlined.VerifiedUser to Icons.Rounded.VerifiedUser),
            Triple(Tab.Settings, "Settings", Icons.Outlined.Settings to Icons.Rounded.Settings),
        ).forEach { (t, label, icons) ->
            val selected = tab == t
            Column(
                Modifier.clip(CircleShape).background(if (selected) highlight else Color.Transparent)
                    .selectable(selected, role = Role.Tab) { onTab(t) }.widthIn(min = 80.dp).heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 5.dp),
                horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center,
            ) {
                val tint = if (selected) colors.primary else colors.onSurface.copy(alpha = 0.75f)
                Box {
                    Icon(if (selected) icons.second else icons.first, null, tint = tint, modifier = Modifier.size(21.dp))
                    if (t == Tab.Permissions && badge > 0) {
                        Box(Modifier.align(Alignment.TopEnd).offset(x = 10.dp, y = (-2).dp).size(14.dp).background(StatusRed, CircleShape), contentAlignment = Alignment.Center) {
                            Text("$badge", style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, lineHeight = 11.sp), color = Color.White)
                        }
                    }
                }
                Text(label, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1, fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
            }
        }
    }
}

/** "Use a different Mac": the connect step, back to Home once paired. */
@Composable
private fun PairScreen(onDone: () -> Unit) {
    val ctx = LocalContext.current
    val pairingMode by ctx.graph.connection.pairingMode.collectAsStateWithLifecycle()
    var started by remember { mutableStateOf(false) }
    LaunchedEffect(pairingMode) { if (pairingMode) started = true else if (started) onDone() }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).systemBarsPadding()) {
        ConnectStep(onBack = onDone)
        PairingPrompt()
    }
}

/** Notifications (status notification) and, on Android 17+, local-network access. */
@Composable
private fun RuntimePermissions() {
    val ctx = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }
    LaunchedEffect(Unit) {
        val wanted = buildList {
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
            if (Build.VERSION.SDK_INT >= 37) add("android.permission.ACCESS_LOCAL_NETWORK")
        }.filter { ContextCompat.checkSelfPermission(ctx, it) != PackageManager.PERMISSION_GRANTED }
        if (wanted.isNotEmpty()) launcher.launch(wanted.toTypedArray())
    }
}
