package com.kherio.aduana.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.kherio.aduana.MainViewModel
import com.kherio.aduana.data.Rule
import com.kherio.aduana.data.isAppRule
import com.kherio.aduana.net.AppItem
import com.kherio.aduana.net.Conn
import com.kherio.aduana.net.IptablesEngine
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
private fun Empty(text: String) {
    Box(Modifier.fillMaxSize().padding(24.dp), contentAlignment = Alignment.Center) {
        Text(text, style = MaterialTheme.typography.bodyMedium)
    }
}

// ---------------------------------------------------------------------------------------
// Live connections
// ---------------------------------------------------------------------------------------

@Composable
fun LiveScreen(vm: MainViewModel) {
    val conns by vm.connections.collectAsState()
    var target by remember { mutableStateOf<Conn?>(null) }

    if (conns.isEmpty()) {
        Empty("Sin conexiones activas (o esperando datos…)")
    } else {
        LazyColumn(Modifier.fillMaxSize()) {
            items(conns, key = { it.key }) { c ->
                ListItem(
                    headlineContent = { Text(c.label) },
                    supportingContent = { Text("${c.proto} → ${c.remote()}  ·  ${c.state}") },
                    trailingContent = {
                        TextButton(onClick = { target = c }) { Text("Bloquear") }
                    }
                )
                HorizontalDivider()
            }
        }
    }

    target?.let { c ->
        AlertDialog(
            onDismissRequest = { target = null },
            title = { Text("Bloquear") },
            text = {
                Column {
                    if (c.pkg != null) {
                        TextButton(onClick = { vm.blockConn(c, 0); target = null }) {
                            Text("Toda la red de ${c.label}")
                        }
                        TextButton(onClick = { vm.blockConn(c, 1); target = null }) {
                            Text("${c.label} → ${c.remote()}")
                        }
                    }
                    TextButton(onClick = { vm.blockConn(c, 2); target = null }) {
                        Text("Cualquier app → ${c.remote()}")
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { target = null }) { Text("Cancelar") } }
        )
    }
}

// ---------------------------------------------------------------------------------------
// Per-app switches
// ---------------------------------------------------------------------------------------

@Composable
fun AppsScreen(vm: MainViewModel) {
    val apps by vm.apps.collectAsState()
    val rules by vm.rules.collectAsState()
    var query by remember { mutableStateOf("") }
    val shown = remember(apps, query) {
        apps.filter { it.label.contains(query, true) || it.pkg.contains(query, true) }
    }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Buscar app") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(8.dp)
        )
        LazyColumn(Modifier.fillMaxSize()) {
            items(shown, key = { it.pkg }) { a ->
                val wifi = rules.any { isAppRule(it, a.pkg, "WIFI") }
                val mobile = rules.any { isAppRule(it, a.pkg, "MOBILE") }
                ListItem(
                    headlineContent = { Text(a.label) },
                    supportingContent = { Text(a.pkg, maxLines = 1) },
                    trailingContent = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("Wi-Fi", style = MaterialTheme.typography.labelSmall)
                                Switch(
                                    checked = wifi,
                                    onCheckedChange = { vm.setAppBlocked(a.pkg, "WIFI", it) }
                                )
                            }
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Text("Datos", style = MaterialTheme.typography.labelSmall)
                                Switch(
                                    checked = mobile,
                                    onCheckedChange = { vm.setAppBlocked(a.pkg, "MOBILE", it) }
                                )
                            }
                        }
                    }
                )
                HorizontalDivider()
            }
        }
    }
}

// ---------------------------------------------------------------------------------------
// Rules
// ---------------------------------------------------------------------------------------

@Composable
fun RulesScreen(vm: MainViewModel) {
    val rules by vm.rules.collectAsState()
    val apps by vm.apps.collectAsState()
    val names = remember(apps) { apps.associate { it.pkg to it.label } }
    var adding by remember { mutableStateOf(false) }
    val nflogOn by vm.nflogOn.collectAsState()
    val notifyOn by vm.notifyOn.collectAsState()
    val nflogState by vm.nflogState.collectAsState()
    val ctx = LocalContext.current
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> vm.setNotify(granted) }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(onClick = { vm.reapply() }) { Text("Reaplicar") }
                OutlinedButton(onClick = { vm.installBoot() }) { Text("Instalar arranque") }
            }
            ListItem(
                headlineContent = { Text("Captura NFLOG") },
                supportingContent = { Text("Registra conexiones cortas que el sondeo no ve · estado: $nflogState") },
                trailingContent = { Switch(checked = nflogOn, onCheckedChange = { vm.setNflog(it) }) }
            )
            ListItem(
                headlineContent = { Text("Avisar de apps nuevas") },
                supportingContent = { Text("Notificación con Bloquear / Permitir la primera vez que una app se conecta (usa un servicio en segundo plano)") },
                trailingContent = {
                    Switch(
                        checked = notifyOn,
                        onCheckedChange = { on ->
                            val needsPerm = on && Build.VERSION.SDK_INT >= 33 &&
                                ctx.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                                PackageManager.PERMISSION_GRANTED
                            if (needsPerm) permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                            else vm.setNotify(on)
                        }
                    )
                }
            )
            HorizontalDivider()
            if (rules.isEmpty()) {
                Empty("Sin reglas. Pulsa + o bloquea desde \"En vivo\" / \"Apps\".")
            } else {
                LazyColumn(Modifier.fillMaxSize()) {
                    items(rules, key = { it.id }) { r ->
                        ListItem(
                            headlineContent = { Text(describe(r, names)) },
                            trailingContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Switch(checked = r.enabled, onCheckedChange = { vm.toggleRule(r) })
                                    IconButton(onClick = { vm.deleteRule(r) }) {
                                        Icon(Icons.Filled.Delete, contentDescription = "Borrar")
                                    }
                                }
                            }
                        )
                        HorizontalDivider()
                    }
                }
            }
        }
        FloatingActionButton(
            onClick = { adding = true },
            modifier = Modifier.align(Alignment.BottomEnd).padding(16.dp)
        ) { Icon(Icons.Filled.Add, contentDescription = "Nueva regla") }
    }

    if (adding) {
        AddRuleDialog(apps, onDismiss = { adding = false }) {
            vm.addRule(it)
            adding = false
        }
    }
}

private fun describe(r: Rule, names: Map<String, String>): String {
    val verb = if (r.action == "BLOCK") "Bloquear" else "Permitir"
    val who = r.pkg?.let { names[it] ?: it } ?: "todas las apps"
    val dest = (r.ip ?: "cualquier IP") + (r.port?.let { ":$it" } ?: "")
    return "$verb · $who · $dest · ${r.proto} · ${r.iface}"
}

@Composable
private fun ChipRow(
    title: String,
    options: List<String>,
    selected: String,
    onSelect: (String) -> Unit
) {
    Column {
        Text(title, style = MaterialTheme.typography.labelMedium)
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            options.forEach { o ->
                FilterChip(selected = o == selected, onClick = { onSelect(o) }, label = { Text(o) })
            }
        }
    }
}

@Composable
private fun AddRuleDialog(apps: List<AppItem>, onDismiss: () -> Unit, onAdd: (Rule) -> Unit) {
    var pkg by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var ip by remember { mutableStateOf("") }
    var port by remember { mutableStateOf("") }
    var proto by remember { mutableStateOf("ANY") }
    var iface by remember { mutableStateOf("ANY") }
    var action by remember { mutableStateOf("BLOCK") }
    var error by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Nueva regla") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it; pkg = null },
                    label = { Text("App (vacío = todas)") },
                    singleLine = true
                )
                if (pkg == null && query.isNotBlank()) {
                    apps.filter { it.label.contains(query, true) || it.pkg.contains(query, true) }
                        .take(4)
                        .forEach { a ->
                            TextButton(onClick = { pkg = a.pkg; query = a.label }) {
                                Text("${a.label} (${a.pkg})", maxLines = 1)
                            }
                        }
                }
                OutlinedTextField(
                    value = ip,
                    onValueChange = { ip = it.trim() },
                    label = { Text("IP o CIDR (opcional)") },
                    singleLine = true
                )
                OutlinedTextField(
                    value = port,
                    onValueChange = { port = it.trim() },
                    label = { Text("Puerto o rango 8000:9000 (opcional)") },
                    singleLine = true
                )
                ChipRow("Acción", listOf("BLOCK", "ALLOW"), action) { action = it }
                ChipRow("Protocolo", listOf("ANY", "TCP", "UDP"), proto) { proto = it }
                ChipRow("Red", listOf("ANY", "WIFI", "MOBILE"), iface) { iface = it }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when {
                    query.isNotBlank() && pkg == null ->
                        error = "Elige una app de la lista o vacía el campo"
                    ip.isNotEmpty() && !IptablesEngine.isValidIp(ip) -> error = "IP no válida"
                    port.isNotEmpty() && !IptablesEngine.isValidPort(port) -> error = "Puerto no válido"
                    pkg == null && ip.isEmpty() && port.isEmpty() ->
                        error = "Indica al menos app, IP o puerto (una regla vacía bloquearía todo)"
                    else -> onAdd(
                        Rule(
                            pkg = pkg,
                            proto = proto,
                            ip = ip.ifEmpty { null },
                            port = port.ifEmpty { null },
                            iface = iface,
                            action = action
                        )
                    )
                }
            }) { Text("Añadir") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancelar") } }
    )
}

// ---------------------------------------------------------------------------------------
// First-seen log
// ---------------------------------------------------------------------------------------

@Composable
fun LogScreen(vm: MainViewModel) {
    val log by vm.log.collectAsState()
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    if (log.isEmpty()) {
        Empty("Aquí aparecerá cada conexión nueva la primera vez que se vea.")
    } else {
        LazyColumn(Modifier.fillMaxSize()) {
            items(log) { e ->
                ListItem(
                    headlineContent = { Text(e.label) },
                    supportingContent = { Text("${e.proto} → ${e.remote}") },
                    trailingContent = {
                        Text(fmt.format(Date(e.time)), style = MaterialTheme.typography.labelSmall)
                    }
                )
                HorizontalDivider()
            }
        }
    }
}
