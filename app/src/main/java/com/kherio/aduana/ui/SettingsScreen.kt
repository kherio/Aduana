package com.kherio.aduana.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.kherio.aduana.MainViewModel
import com.kherio.aduana.update.Updater

@Composable
fun SettingsScreen(vm: MainViewModel) {
    val ctx = LocalContext.current
    val nflogOn by vm.nflogOn.collectAsState()
    val notifyOn by vm.notifyOn.collectAsState()
    val nflogState by vm.nflogState.collectAsState()
    val domainsOn by vm.domainsOn.collectAsState()
    val dnsState by vm.dnsState.collectAsState()
    val autoUpdate by vm.autoUpdate.collectAsState()
    val update by vm.updateState.collectAsState()
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> vm.setNotify(granted) }

    val updateText = when (val s = update) {
        Updater.State.Idle -> "Versión ${Updater.currentVersion(ctx)}"
        Updater.State.Checking -> "Buscando actualizaciones…"
        Updater.State.UpToDate -> "Versión ${Updater.currentVersion(ctx)} · estás al día"
        is Updater.State.Available -> "Versión ${Updater.currentVersion(ctx)} · disponible ${s.version}"
        is Updater.State.Downloading -> "Descargando ${s.percent}%…"
        Updater.State.Installing -> "Instalando…"
        is Updater.State.Error -> s.msg
    }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        Text(
            "Actualizaciones",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(start = 16.dp, top = 12.dp)
        )
        ListItem(
            headlineContent = { Text("Aduana") },
            supportingContent = { Text(updateText) },
            trailingContent = {
                TextButton(onClick = { vm.checkUpdates() }) { Text("Buscar") }
            }
        )
        ListItem(
            headlineContent = { Text("Actualizar automáticamente") },
            supportingContent = {
                Text("Instala las versiones nuevas de GitHub sin preguntar (firmadas con la misma clave)")
            },
            trailingContent = { Switch(checked = autoUpdate, onCheckedChange = { vm.setAutoUpdate(it) }) }
        )
        HorizontalDivider()

        Text(
            "Monitorización",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(start = 16.dp, top = 12.dp)
        )
        ListItem(
            headlineContent = { Text("Captura NFLOG") },
            supportingContent = { Text("Registra conexiones cortas que el sondeo no ve · estado: $nflogState") },
            trailingContent = { Switch(checked = nflogOn, onCheckedChange = { vm.setNflog(it) }) }
        )
        ListItem(
            headlineContent = { Text("Nombres de dominio") },
            supportingContent = {
                Text(
                    "Lee las respuestas DNS para mostrar el dominio de cada IP y permitir reglas por dominio. " +
                        "No ve el DNS cifrado (DNS privado / DoH) · estado: $dnsState"
                )
            },
            trailingContent = { Switch(checked = domainsOn, onCheckedChange = { vm.setDomains(it) }) }
        )
        ListItem(
            headlineContent = { Text("Avisar de apps nuevas") },
            supportingContent = {
                Text("Notificación con Bloquear / Permitir la primera vez que una app se conecta (usa un servicio en segundo plano)")
            },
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

        Text(
            "Reglas",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(start = 16.dp, top = 12.dp)
        )
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(onClick = { vm.reapply() }) { Text("Reaplicar reglas") }
            OutlinedButton(onClick = { vm.installBoot() }) { Text("Instalar arranque") }
        }
    }
}

/** Banner shown above every tab while an update is available / in progress / failed. */
@Composable
fun UpdateBar(vm: MainViewModel) {
    val st by vm.updateState.collectAsState()

    @Composable
    fun Bar(text: String, action: @Composable () -> Unit) {
        Surface(color = MaterialTheme.colorScheme.secondaryContainer, modifier = Modifier.fillMaxWidth()) {
            Row(
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                action()
            }
        }
    }

    when (val s = st) {
        is Updater.State.Available -> Bar("Nueva versión ${s.version} disponible") {
            TextButton(onClick = { vm.installUpdate(s) }) { Text("Actualizar") }
        }
        is Updater.State.Downloading -> Bar("Descargando actualización… ${s.percent}%") {}
        Updater.State.Installing -> Bar("Instalando… la app se reiniciará sola") {}
        is Updater.State.Error -> Bar(s.msg) {
            TextButton(onClick = { vm.dismissUpdate() }) { Text("OK") }
        }
        else -> {}
    }
}
