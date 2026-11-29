package com.kherio.aduana.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.kherio.aduana.MainViewModel
import java.util.Locale

fun formatBytes(b: Long): String {
    val units = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = b.toDouble()
    var i = 0
    while (v >= 1024 && i < units.size - 1) {
        v /= 1024
        i++
    }
    return if (i == 0) "$b B" else String.format(Locale.getDefault(), "%.1f %s", v, units[i])
}

@Composable
fun TrafficScreen(vm: MainViewModel) {
    val list by vm.traffic.collectAsState()
    val busy by vm.trafficBusy.collectAsState()
    var period by remember { mutableIntStateOf(1) }

    LaunchedEffect(period) { vm.loadTraffic(period) }

    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf("Hoy" to 1, "7 días" to 7, "30 días" to 30).forEach { (label, d) ->
                FilterChip(selected = period == d, onClick = { period = d }, label = { Text(label) })
            }
            TextButton(onClick = { vm.loadTraffic(period) }) { Text(if (busy) "…" else "Actualizar") }
        }

        val wifi = list.sumOf { it.wifiRx + it.wifiTx }
        val mobile = list.sumOf { it.mobRx + it.mobTx }
        Text(
            "Wi-Fi ${formatBytes(wifi)}  ·  Datos ${formatBytes(mobile)}",
            style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)
        )
        HorizontalDivider()

        if (list.isEmpty()) {
            Text(
                if (busy) "Leyendo estadísticas…"
                else "Sin datos (Aduana concede el acceso a estadísticas de uso por root; pulsa Actualizar).",
                modifier = Modifier.padding(24.dp),
                style = MaterialTheme.typography.bodyMedium
            )
        } else {
            val max = list.first().total.coerceAtLeast(1L)
            LazyColumn(Modifier.fillMaxSize()) {
                items(list, key = { it.uid }) { u ->
                    Column {
                        ListItem(
                            headlineContent = { Text(u.label) },
                            supportingContent = {
                                Text(
                                    "↓ ${formatBytes(u.rx)}  ·  ↑ ${formatBytes(u.tx)}\n" +
                                        "Wi-Fi ${formatBytes(u.wifiRx + u.wifiTx)}  ·  " +
                                        "Datos ${formatBytes(u.mobRx + u.mobTx)}"
                                )
                            },
                            trailingContent = {
                                Text(formatBytes(u.total), style = MaterialTheme.typography.titleSmall)
                            }
                        )
                        LinearProgressIndicator(
                            progress = { u.total.toFloat() / max },
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp)
                        )
                        HorizontalDivider(Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }
}
