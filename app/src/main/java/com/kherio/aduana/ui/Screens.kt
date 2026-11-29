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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.kherio.aduana.MainViewModel
import com.kherio.aduana.data.LogRow
import com.kherio.aduana.data.Rule
import com.kherio.aduana.data.isWhitelistRule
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
    val grouped by vm.liveGrouped.collectAsState()
    var target by remember { mutableStateOf<Conn?>(null) }
    var blockApp by remember { mutableStateOf<Conn?>(null) }
    var expanded by remember { mutableStateOf<Set<String>>(emptySet()) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(selected = grouped, onClick = { vm.setLiveGrouped(true) }, label = { Text("Por app") })
            FilterChip(selected = !grouped, onClick = { vm.setLiveGrouped(false) }, label = { Text("Lista") })
            Text(
                "${conns.size} conexiones",
                style = MaterialTheme.typography.labelMedium,
                modifier = Modifier.padding(start = 4.dp)
            )
        }
        HorizontalDivider()

        if (conns.isEmpty()) {
            Empty("Sin conexiones activas (o esperando datos…)")
        } else if (!grouped) {
            LazyColumn(Modifier.fillMaxSize()) {
                items(conns, key = { it.key }) { c ->
                    ConnRow(c) { target = c }
                }
            }
        } else {
            // One group per app (apps without a package name are grouped by UID).
            val groups = remember(conns) {
                conns.groupBy { it.pkg ?: "uid:${it.uid}" }.entries.toList()
            }
            LazyColumn(Modifier.fillMaxSize()) {
                groups.forEach { (gk, list) ->
                    val open = gk in expanded
                    val first = list.first()
                    item(key = "g:$gk") {
                        ListItem(
                            headlineContent = { Text(first.label) },
                            supportingContent = {
                                val tcp = list.count { it.proto == "TCP" }
                                Text(
                                    "${list.size} conexiones · " +
                                        "${list.map { it.remoteIp }.distinct().size} destinos · " +
                                        "$tcp TCP, ${list.size - tcp} UDP"
                                )
                            },
                            leadingContent = { Text(if (open) "▾" else "▸") },
                            trailingContent = {
                                if (first.pkg != null) {
                                    TextButton(onClick = { blockApp = first }) { Text("Bloquear") }
                                }
                            },
                            modifier = Modifier.clickable {
                                expanded = if (open) expanded - gk else expanded + gk
                            }
                        )
                        HorizontalDivider()
                    }
                    if (open) {
                        items(list, key = { "c:" + it.key }) { c ->
                            Box(Modifier.padding(start = 24.dp)) { ConnRow(c, showApp = false) { target = c } }
                        }
                    }
                }
            }
        }
    }

    var dur by remember { mutableStateOf<Long?>(null) }
    LaunchedEffect(target == null && blockApp == null) {
        if (target == null && blockApp == null) dur = null
    }

    target?.let { c ->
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
                    }
                    TextButton(onClick = { vm.blockConn(c, 2, dur); target = null }) {
                        Text("Cualquier app → ${c.remote()}")
                    }
                    val dom = c.host?.let { IptablesEngine.normalizeDomain(it) }
                    if (dom != null) {
                        if (c.pkg != null) {
                            TextButton(onClick = { vm.blockConn(c, 3, dur); target = null }) {
                                Text("${c.label} → dominio $dom")
                            }
                        }
                        TextButton(onClick = { vm.blockConn(c, 4, dur); target = null }) {
                            Text("Cualquier app → dominio $dom")
                        }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { target = null }) { Text("Cancelar") } }
        )
    }

    blockApp?.let { c ->
        AlertDialog(
            onDismissRequest = { blockApp = null },
            title = { Text("¿Bloquear ${c.label}?") },
            text = {
                Column {
                    Text("Se cortará toda su red (Wi-Fi y datos). Puedes deshacerlo en Apps o Reglas.")
                    DurationRow(dur) { dur = it }
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.blockConn(c, 0, dur); blockApp = null }) { Text("Bloquear") }
            },
            dismissButton = { TextButton(onClick = { blockApp = null }) { Text("Cancelar") } }
        )
    }
}

@Composable
private fun ConnRow(c: Conn, showApp: Boolean = true, onBlock: () -> Unit) {
    ListItem(
        headlineContent = {
            Text(if (showApp) c.label else c.display(), maxLines = 1, overflow = TextOverflow.Ellipsis)
        },
        supportingContent = {
            val ipPart = if (c.host != null) "  ·  ${c.remote()}" else ""
            Text(
                if (showApp) "${c.proto} → ${c.display()}  ·  ${c.state}"
                else "${c.proto}  ·  ${c.state}$ipPart"
            )
        },
        trailingContent = { TextButton(onClick = onBlock) { Text("Bloquear") } }
    )
    HorizontalDivider()
}

// ---------------------------------------------------------------------------------------
// Per-app switches
// ---------------------------------------------------------------------------------------

@Composable
fun AppsScreen(vm: MainViewModel) {
    val apps by vm.apps.collectAsState()
    val rules by vm.rules.collectAsState()
    val strict by vm.strictOn.collectAsState()
    val counters by vm.counters.collectAsState()
    var query by remember { mutableStateOf("") }
    val shown = remember(apps, query) {
        apps.filter { it.label.contains(query, true) || it.pkg.contains(query, true) }
    }

    Column(Modifier.fillMaxSize()) {
        ListItem(
            headlineContent = { Text("Modo estricto (lista blanca)") },
            supportingContent = {
                val n = counters[IptablesEngine.STRICT_ID] ?: 0L
                Text(
                    if (strict) "Solo las apps marcadas con Permitir salen a la red · $n paquetes rechazados"
                    else "Bloquea todas las apps salvo las que permitas"
                )
            },
            trailingContent = { Switch(checked = strict, onCheckedChange = { vm.setStrict(it) }) }
        )
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Buscar app") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
        )
        LazyColumn(Modifier.fillMaxSize()) {
            items(shown, key = { it.pkg }) { a ->
                val wifi = rules.any { isAppRule(it, a.pkg, "WIFI") }
                val mobile = rules.any { isAppRule(it, a.pkg, "MOBILE") }
                val allowed = rules.any { isWhitelistRule(it, a.pkg) }
                ListItem(
                    headlineContent = { Text(a.label) },
                    supportingContent = { Text(a.pkg, maxLines = 1) },
                    trailingContent = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            if (strict) {
                                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                    Text("Permitir", style = MaterialTheme.typography.labelSmall)
                                    Switch(
                                        checked = allowed,
                                        onCheckedChange = { vm.setWhitelisted(a.pkg, it) }
                                    )
                                }
                            }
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
    val counters by vm.counters.collectAsState()
    var adding by remember { mutableStateOf(false) }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            if (rules.isEmpty()) {
                Empty("Sin reglas. Pulsa + o bloquea desde \"En vivo\" / \"Apps\".")
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("Paquetes por regla desde que se crearon", style = MaterialTheme.typography.labelMedium)
                    TextButton(onClick = { vm.resetCounters() }) { Text("Poner a 0") }
                }
                HorizontalDivider()
                LazyColumn(Modifier.fillMaxSize()) {
                    items(rules, key = { it.id }) { r ->
                        ListItem(
                            headlineContent = { Text(describe(r, names)) },
                            supportingContent = {
                                val n = counters[r.id] ?: 0L
                                val what = if (r.action == "BLOCK") "bloqueados" else "permitidos"
                                Text("$n paquetes $what")
                            },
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
    val dest = (r.domain?.let { "dominio $it" } ?: r.ip ?: "cualquier IP") +
        (r.port?.let { ":$it" } ?: "")
    val screen = if (r.screenOffOnly) " · pantalla apagada" else ""
    val until = r.expiresAt?.let {
        if (it <= System.currentTimeMillis()) " · expirada"
        else " · hasta " + SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(Date(it))
    } ?: ""
    return "$verb · $who · $dest · ${r.proto} · ${r.iface}$screen$until"
}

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
    var domain by remember { mutableStateOf("") }
    var screenOff by remember { mutableStateOf(false) }
    var dur by remember { mutableStateOf<Long?>(null) }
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
                    onValueChange = { domain = it.trim() },
                    label = { Text("Dominio, p. ej. ads.example.com (opcional)") },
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
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Solo con la pantalla apagada", modifier = Modifier.weight(1f))
                    Switch(checked = screenOff, onCheckedChange = { screenOff = it })
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                when {
                    query.isNotBlank() && pkg == null ->
                        error = "Elige una app de la lista o vacía el campo"
                    ip.isNotEmpty() && domain.isNotEmpty() -> error = "Usa IP o dominio, no ambos"
                    domain.isNotEmpty() && IptablesEngine.normalizeDomain(domain) == null ->
                        error = "Dominio no válido (ejemplo: ads.example.com)"
                    ip.isNotEmpty() && !IptablesEngine.isValidIp(ip) -> error = "IP no válida"
                    port.isNotEmpty() && !IptablesEngine.isValidPort(port) -> error = "Puerto no válido"
                    pkg == null && ip.isEmpty() && port.isEmpty() && domain.isEmpty() ->
                        error = "Indica al menos app, IP, dominio o puerto (una regla vacía bloquearía todo)"
                    else -> onAdd(
                        Rule(
                            pkg = pkg,
                            proto = proto,
                            ip = ip.ifEmpty { null },
                            port = port.ifEmpty { null },
                            iface = iface,
                            action = action,
                            domain = IptablesEngine.normalizeDomain(domain),
                            screenOffOnly = screenOff,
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
// History (persistent, searchable)
// ---------------------------------------------------------------------------------------

private const val DAY = 24 * 60 * 60 * 1000L

private fun startOfToday(): Long {
    val c = java.util.Calendar.getInstance()
    c.set(java.util.Calendar.HOUR_OF_DAY, 0)
    c.set(java.util.Calendar.MINUTE, 0)
    c.set(java.util.Calendar.SECOND, 0)
    c.set(java.util.Calendar.MILLISECOND, 0)
    return c.timeInMillis
}

@Composable
fun LogScreen(vm: MainViewModel) {
    val live by vm.log.collectAsState()
    val fmt = remember { SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault()) }
    var query by remember { mutableStateOf("") }
    var range by remember { mutableStateOf("Hoy") }
    var rows by remember { mutableStateOf<List<LogRow>>(emptyList()) }
    var confirmClear by remember { mutableStateOf(false) }

    // Reload when the filters change and whenever a new connection is recorded.
    LaunchedEffect(query, range, live.size, live.firstOrNull()?.time) {
        val today = startOfToday()
        val (from, to) = when (range) {
            "Hoy" -> today to Long.MAX_VALUE
            "Ayer" -> (today - DAY) to today
            "7 días" -> (today - 6 * DAY) to Long.MAX_VALUE
            "30 días" -> (today - 29 * DAY) to Long.MAX_VALUE
            else -> 0L to Long.MAX_VALUE
        }
        rows = vm.searchLog(query, from, to)
    }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            label = { Text("Buscar por app, dominio o IP") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 4.dp)
        )
        Row(
            Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            listOf("Hoy", "Ayer", "7 días", "30 días", "Todo").forEach {
                FilterChip(selected = range == it, onClick = { range = it }, label = { Text(it) })
            }
        }
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("${rows.size} conexiones", style = MaterialTheme.typography.labelMedium)
            Row {
                TextButton(onClick = { vm.exportCsv(rows) }, enabled = rows.isNotEmpty()) { Text("Exportar CSV") }
                TextButton(onClick = { confirmClear = true }) { Text("Borrar") }
            }
        }
        HorizontalDivider()

        if (rows.isEmpty()) {
            Empty("Sin conexiones en este filtro. Cada conexión nueva se guarda aquí la primera vez que se ve.")
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                items(rows, key = { it.id }) { e ->
                    val dest = if (':' in e.ip) "[${e.ip}]:${e.port}" else "${e.ip}:${e.port}"
                    ListItem(
                        headlineContent = { Text(e.label) },
                        supportingContent = {
                            Text(
                                if (e.host != null) "${e.proto} → ${e.host}:${e.port}  ·  $dest"
                                else "${e.proto} → $dest",
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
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

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("¿Borrar todo el historial?") },
            text = { Text("Se eliminan todas las conexiones guardadas (no las reglas).") },
            confirmButton = {
                TextButton(onClick = { vm.clearLog(); rows = emptyList(); confirmClear = false }) { Text("Borrar") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancelar") } }
        )
    }
}

// ---------------------------------------------------------------------------------------
// Listening ports
// ---------------------------------------------------------------------------------------

@Composable
fun PortsScreen(vm: MainViewModel) {
    val all by vm.listeners.collectAsState()
    var onlyExposed by remember { mutableStateOf(false) }
    val shown = remember(all, onlyExposed) { if (onlyExposed) all.filter { it.exposed } else all }
    val groups = remember(shown) { shown.groupBy { it.pkg ?: "uid:${it.uid}" }.values.toList() }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilterChip(
                selected = onlyExposed,
                onClick = { onlyExposed = !onlyExposed },
                label = { Text("Solo accesibles desde la red") }
            )
            Text("${shown.size} puertos", style = MaterialTheme.typography.labelMedium)
        }
        HorizontalDivider()
        if (groups.isEmpty()) {
            Empty("Ninguna app tiene puertos abiertos (o esperando datos…)")
        } else {
            LazyColumn(Modifier.fillMaxSize()) {
                groups.forEach { list ->
                    val first = list.first()
                    item(key = "p:" + (first.pkg ?: first.uid)) {
                        ListItem(
                            headlineContent = { Text(first.label) },
                            supportingContent = {
                                Text(list.joinToString("  ") { "${it.proto.lowercase()}/${it.localPort}" })
                            },
                            trailingContent = { Text("${list.size}") }
                        )
                        list.forEach { l ->
                            val where = if (l.exposed) "accesible desde la red · ${l.localIp}" else "solo local"
                            ListItem(
                                headlineContent = { Text("${l.proto} ${l.localPort}") },
                                supportingContent = { Text(where) },
                                modifier = Modifier.padding(start = 24.dp)
                            )
                        }
                        HorizontalDivider()
                    }
                }
            }
        }
    }
}
