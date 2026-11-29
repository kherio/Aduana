package com.kherio.aduana

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DateRange
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.kherio.aduana.ui.AppsScreen
import com.kherio.aduana.ui.LiveScreen
import com.kherio.aduana.ui.LogScreen
import com.kherio.aduana.ui.PortsScreen
import com.kherio.aduana.ui.RulesScreen
import com.kherio.aduana.ui.SettingsScreen
import com.kherio.aduana.ui.TrafficScreen
import com.kherio.aduana.ui.UpdateBar

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val dark = isSystemInDarkTheme()
            val ctx = LocalContext.current
            val scheme = when {
                Build.VERSION.SDK_INT >= 31 ->
                    if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
                dark -> darkColorScheme()
                else -> lightColorScheme()
            }
            MaterialTheme(colorScheme = scheme) { Root(vm) }
        }
    }

    override fun onStart() {
        super.onStart()
        vm.start()
        if (Prefs.notifyEnabled(this)) MonitorService.start(this)
    }

    override fun onStop() {
        super.onStop()
        vm.stop()
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun Root(vm: MainViewModel) {
    var tab by remember { mutableIntStateOf(0) }
    val root by vm.rootOk.collectAsState()
    val status by vm.status.collectAsState()
    val snack = remember { SnackbarHostState() }

    LaunchedEffect(status) {
        status?.let {
            snack.showSnackbar(it)
            vm.clearStatus()
        }
    }

    val tabs = listOf(
        "En vivo" to Icons.Filled.Refresh,
        "Apps" to Icons.Filled.Menu,
        "Reglas" to Icons.Filled.Lock,
        "Tráfico" to Icons.Filled.Info,
        "Registro" to Icons.Filled.DateRange,
        "Puertos" to Icons.Filled.Search,
        "Ajustes" to Icons.Filled.Settings
    )

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Aduana") },
                actions = { TextButton(onClick = { vm.panic() }) { Text("Desactivar") } }
            )
        },
        bottomBar = {
            NavigationBar {
                tabs.forEachIndexed { i, (label, icon) ->
                    NavigationBarItem(
                        selected = tab == i,
                        onClick = { tab = i },
                        icon = { Icon(icon, contentDescription = null) },
                        label = { Text(label) }
                    )
                }
            }
        },
        snackbarHost = { SnackbarHost(snack) }
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            UpdateBar(vm)
            Box(Modifier.fillMaxWidth().weight(1f)) {
                if (root == false) {
                    NoRoot()
                } else {
                    when (tab) {
                        0 -> LiveScreen(vm)
                        1 -> AppsScreen(vm)
                        2 -> RulesScreen(vm)
                        3 -> TrafficScreen(vm)
                        4 -> LogScreen(vm)
                        5 -> PortsScreen(vm)
                        else -> SettingsScreen(vm)
                    }
                }
            }
        }
    }
}

@Composable
private fun NoRoot() {
    Column(
        Modifier.fillMaxSize().padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text("Sin acceso root", style = MaterialTheme.typography.titleLarge)
        Text(
            "Aduana necesita root (KernelSU/Magisk) para leer las conexiones y aplicar " +
                "reglas iptables. Concede el permiso y reabre la app.",
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(top = 12.dp)
        )
    }
}
