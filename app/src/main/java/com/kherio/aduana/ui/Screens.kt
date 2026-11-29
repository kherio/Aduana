package com.kherio.aduana.ui

import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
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
import com.kherio.aduana.net.DomainCache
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

private val DURATIONS: List<Pair<String, Long?>> = listOf(
    "Permanente" to null,
    "15 min" to 15 * 60_000L,
    "1 h" to 3_600_000L,
    "8 h" to 8 * 3_600_000L,
    "24 h" to 24 * 3_600_000L
)

@Composable
private fun DurationRow(selected: Long?, onSelect: (Long?) -> Unit) {
    Column {
        Text("Duración", style = MaterialTheme.typography.labelMedium)
        Row(
            Modifier.horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            DURATIONS.forEach { (label, ms) ->
                FilterChip(selected = ms == selected, onClick = { onSelect(ms) }, label = { Text(label) })
            }
        }
    }
}

/** "domain (ip:port)" when the domain is known from sniffed DNS answers, else "ip:port". */
private fun destination(ip: String, remote: String): String {
    val d = DomainCache.nameFor(ip)
    return if (d != null) "$d ($remote)" else remote
}

@Composable
fun LiveScreen(vm: MainViewModel) {
    val conns by vm.connections.collectAsState()
    val grouped by vm.groupLive.collectAsState()
    val domVer by vm.domainVersion.collectAsState()
    var target by remember { mutableStateOf<Conn?>(null) }
    var appTarget by remember { mutableStateOf<Pair<String, String>?>(null) } // pkg to label
    var dur by remember { mutableStateOf<Long?>(null) }
    val expanded = remember { mutableStateMapOf<String, Boolean>() }

    @Composable
    fun ConnRow(c: Conn) {
        val dest = remember(domVer, c.key) { destination(c.remoteIp, c.remote()) }
        ListItem(
            headlineContent = { Text(if (grouped) dest else c.label) },
            supportingContent = {
                Text(if (grouped) "${c.proto}  ·  ${c.state}" else "${c.proto} → $dest  ·  ${c.state}")
            },
            trailingContent = { TextButton(onClick = { dur = null; target = c }) { Text("Bloquear") } }
        )
        HorizontalDivider()
    }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = grouped,
                onClick = { vm.setGroupLive(!grouped) },
                label = { Text("Agrupar por app") }
            )
            Text("${conns.size} conexiones", style = MaterialTheme.typography.labelMedium)
        }
        HorizontalDivider()

        if (conns.isEmpty()) {
            Empty("Sin conexiones activas (o esperando datos…)")
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                if (!grouped) {
                    items(conns, key = { it.key }) { ConnRow(it) }
                } else {
                    val groups = conns.groupBy { it.uid }.values.sortedByDescending { it.size }
                    groups.forEach { g ->
                        val key = g[0].uid.toString()
                        val open = expanded[key] == true
                        item(key = "g$key") {
                            val tcp = g.count { it.proto == "TCP" }
                            val dests = g.map { it.remoteIp }.distinct().size
                            ListItem(
                                modifier = Modifier.clickable { expanded[key] = !open },
                                headlineContent = { Text(g[0].label) },
                                supportingContent = {
                                    Text("${g.size} conexiones  ·  $dests destinos  ·  TCP $tcp / UDP ${g.size - tcp}")
                                },
                                trailingContent = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        val pkg = g[0].pkg
                                        if (pkg != null) {
                                            TextButton(onClick = { dur = null; appTarget = pkg to g[0].label }) {
                                                Text("Bloquear")
                                            }
                                        }
                                        Icon(
                                            if (open) Icons.Filled.KeyboardArrowUp
                                            else Icons.Filled.KeyboardArrowDown,
                                            contentDescription = null
                                        )
                                    }
                                }
                            )
                            HorizontalDivider()
                        }
                        if (open) items(g, key = { "c" + it.key }) { ConnRow(it) }
                    }
                }
            }
        }
    }

    target?.let { c ->
        val dom = remember(domVer, c.key) { DomainCache.nameFor(c.remoteIp) }
        AlertDialog(
            onDismissRequest = { target = null },
            title = { Text("Bloquear") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DurationRow(dur) { dur = it }
                    if (c.pkg != null) {
                        TextButton(onClick = { vm.blockConn(c, 0, dur); target = null }) {
                            Text("Toda la red de ${c.label}")
                        }
                        TextButton(onClick = { vm.blockConn(c, 1, dur); target = null }) {
                            Text("${c.label} → ${c.remote()}")
                        }
                        if (dom != null) {
                            TextButton(onClick = { vm.blockConn(c, 4, dur); target = null }) {
                                Text("${c.label} → $dom")
                            }
                        }
                    }
                    TextButton(onClick = { vm.blockConn(c, 2, dur); target = null }) {
                        Text("Cualquier app → ${c.remote()}")
                    }
                    if (dom != null) {
                        TextButton(onClick = { vm.blockConn(c, 3, dur); target = null }) {
                            Text("Cualquier app → $dom (y subdominios)")
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { target = null }) { Text("Cancelar") } }
        )
    }

    appTarget?.let { (pkg, label) ->
        AlertDialog(
            onDismissRequest = { appTarget = null },
            title = { Text("Bloquear $label") },
            text = {
                Column {
                    DurationRow(dur) { dur = it }
                    TextButton(onClick = { vm.blockApp(pkg, "ANY", dur); appTarget = null }) {
                        Text("Toda su red")
                    }
                    TextButton(onClick = { vm.blockApp(pkg, "WIFI", dur); appTarget = null }) {
                        Text("Solo Wi-Fi")
                    }
                    TextButton(onClick = { vm.blockApp(pkg, "MOBILE", dur); appTarget = null }) {
                        Text("Solo datos móviles")
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { appTarget = null }) { Text("Cancelar") } }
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

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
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
    val dest = (r.domain ?: r.ip ?: "cualquier IP") + (r.port?.let { ":$it" } ?: "")
    val until = r.expiresAt?.let {
        if (it <= System.currentTimeMillis()) " · expirada"
        else " · hasta " + SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(it))
    } ?: ""
    return "$verb · $who · $dest · ${r.proto} · ${r.iface}$until"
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
    var domain by remember { mutableStateOf("") }
    var dur by remember { mutableStateOf<Long?>(null) }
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
                    value = domain,
                    onValueChange = { domain = it.trim().lowercase() },
                    label = { Text("Dominio (opcional, incluye subdominios)") },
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
                DurationRow(dur) { dur = it }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when {
                    query.isNotBlank() && pkg == null ->
                        error = "Elige una app de la lista o vacía el campo"
                    ip.isNotEmpty() && domain.isNotEmpty() -> error = "Usa IP o dominio, no ambos"
                    domain.isNotEmpty() && !IptablesEngine.isValidDomain(domain) ->
                        error = "Dominio no válido (ejemplo: example.com)"
                    ip.isNotEmpty() && !IptablesEngine.isValidIp(ip) -> error = "IP no válida"
                    port.isNotEmpty() && !IptablesEngine.isValidPort(port) -> error = "Puerto no válido"
                    pkg == null && ip.isEmpty() && port.isEmpty() && domain.isEmpty() ->
                        error = "Indica al menos app, IP, dominio o puerto (una regla vacía bloquearía todo)"
                    else -> onAdd(
                        Rule(
                            pkg = pkg,
                            proto = proto,
                            ip = ip.ifEmpty { null },
                            domain = domain.ifEmpty { null },
                            port = port.ifEmpty { null },
                            iface = iface,
                            action = action,
                            expiresAt = dur?.let { System.currentTimeMillis() + it }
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
    val domVer by vm.domainVersion.collectAsState()
    val fmt = remember { SimpleDateFormat("HH:mm:ss", Locale.getDefault()) }
    if (log.isEmpty()) {
        Empty("Aquí aparecerá cada conexión nueva la primera vez que se vea.")
    } else {
        LazyColumn(Modifier.fillMaxSize()) {
            items(log) { e ->
                ListItem(
                    headlineContent = { Text(e.label) },
                    supportingContent = {
                        val dest = remember(domVer, e.time) { destination(e.ip, e.remote) }
                        Text("${e.proto} → $dest")
                    },
                    trailingContent = {
                        Text(fmt.format(Date(e.time)), style = MaterialTheme.typography.labelSmall)
                    }
                )
                HorizontalDivider()
            }
        }
    }
}
