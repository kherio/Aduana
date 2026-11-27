package com.kherio.aduana.net

import android.content.Context
import com.kherio.aduana.data.Rule
import com.topjohnwu.superuser.Shell
import java.io.File

/**
 * Translates [Rule]s into iptables / ip6tables commands in a dedicated chain (ADUANA_OUT),
 * hooked at the top of OUTPUT. Everything is rebuilt from scratch on every apply.
 *
 * Commands run as root, so every value that reaches a command line is validated here
 * (the UI validation is not trusted).
 */
object IptablesEngine {
    const val CHAIN = "ADUANA_OUT"
    const val NFLOG_GROUP = 17
    private const val DATA_DIR = "/data/adb/aduana"
    private const val MODULE_DIR = "/data/adb/modules/aduana"

    private val IP_RE = Regex("^[0-9a-fA-F:.]+(/\\d{1,3})?$")
    private val PORT_RE = Regex("^\\d{1,5}(:\\d{1,5})?$")

    data class ApplyResult(val ok: Boolean, val message: String)

    fun isValidIp(s: String) = IP_RE.matches(s)
    fun isValidPort(s: String) = PORT_RE.matches(s)

    fun buildScript(rules: List<Rule>, uidOf: (String) -> Int?, nflog: Boolean): List<String> {
        val cmds = ArrayList<String>()
        // ALLOW rules first so they work as exceptions to later BLOCK rules.
        val ordered = rules.filter { it.enabled }.sortedBy { if (it.action == "ALLOW") 0 else 1 }
        for (t in listOf("iptables", "ip6tables")) {
            cmds += "$t -w -N $CHAIN 2>/dev/null"
            cmds += "$t -w -F $CHAIN"
            cmds += "$t -w -C OUTPUT -j $CHAIN 2>/dev/null || $t -w -I OUTPUT 1 -j $CHAIN"
            cmds += "$t -w -A $CHAIN -o lo -j RETURN"
            if (nflog) {
                // Non-terminating: logs every NEW outbound connection (even ones blocked below).
                cmds += "$t -w -A $CHAIN -m conntrack --ctstate NEW " +
                    "-j NFLOG --nflog-group $NFLOG_GROUP"
            }
            for (r in ordered) cmds += ruleCmds(t, r, uidOf)
        }
        return cmds
    }

    private fun ruleCmds(t: String, r: Rule, uidOf: (String) -> Int?): List<String> {
        val base = StringBuilder("$t -w -A $CHAIN")

        if (r.pkg != null) {
            val uid = uidOf(r.pkg) ?: return emptyList()
            base.append(" -m owner --uid-owner $uid")
        }
        when (r.iface) {
            "WIFI" -> base.append(" -o wlan+")
            "MOBILE" -> base.append(" -o rmnet+")
        }
        if (r.ip != null) {
            if (!isValidIp(r.ip)) return emptyList()
            val v6 = ':' in r.ip
            if (v6 != (t == "ip6tables")) return emptyList() // rule belongs to the other family
            base.append(" -d ${r.ip}")
        }
        val port = r.port
        if (port != null && !isValidPort(port)) return emptyList()

        val target = if (r.action == "ALLOW") "RETURN" else "REJECT"
        val protos: List<String?> = when {
            r.proto == "TCP" -> listOf("tcp")
            r.proto == "UDP" -> listOf("udp")
            port != null -> listOf("tcp", "udp") // --dport needs an explicit protocol
            else -> listOf(null)
        }
        return protos.map { p ->
            buildString {
                append(base)
                if (p != null) append(" -p $p")
                if (port != null) append(" --dport $port")
                append(" -j $target")
            }
        }
    }

    fun apply(ctx: Context, rules: List<Rule>, nflog: Boolean): ApplyResult {
        val pm = ctx.packageManager
        val uidOf: (String) -> Int? = { pkg ->
            try {
                pm.getPackageUid(pkg, 0)
            } catch (e: Exception) {
                null
            }
        }
        val cmds = buildScript(rules, uidOf, nflog)
        val res = Shell.cmd(*cmds.toTypedArray()).exec()

        // Keep a copy of the script so the boot module can restore it.
        val script = "#!/system/bin/sh\n" + cmds.joinToString("\n") + "\n"
        val f = File(ctx.filesDir, "apply.sh")
        f.writeText(script)
        Shell.cmd(
            "mkdir -p $DATA_DIR",
            "cp ${f.absolutePath} $DATA_DIR/apply.sh",
            "chmod 755 $DATA_DIR/apply.sh"
        ).exec()

        val active = rules.count { it.enabled }
        return if (res.err.isEmpty()) {
            ApplyResult(true, "Reglas aplicadas ($active activas)")
        } else {
            ApplyResult(false, "Errores al aplicar: " + res.err.take(2).joinToString(" | "))
        }
    }

    /** True if the IPv4 chain currently contains the NFLOG logging rule. */
    fun hasNflogRule(): Boolean =
        Shell.cmd("iptables -w -S $CHAIN 2>/dev/null").exec().out.any { it.contains("NFLOG") }

    /** Panic button: remove the chain and its hook (IPv4 and IPv6). */
    fun clear(): ApplyResult {
        val cmds = ArrayList<String>()
        for (t in listOf("iptables", "ip6tables")) {
            cmds += "$t -w -D OUTPUT -j $CHAIN 2>/dev/null"
            cmds += "$t -w -F $CHAIN 2>/dev/null"
            cmds += "$t -w -X $CHAIN 2>/dev/null"
        }
        Shell.cmd(*cmds.toTypedArray()).exec()
        return ApplyResult(true, "Firewall desactivado (las reglas guardadas se conservan)")
    }

    /** Installs a tiny Magisk/KernelSU module whose service.sh re-applies the rules at boot. */
    fun installBootModule(ctx: Context): ApplyResult {
        val dir = File(ctx.filesDir, "mod").apply { mkdirs() }
        File(dir, "module.prop").writeText(
            "id=aduana\nname=Aduana boot\nversion=1.0\nversionCode=1\nauthor=kherio\n" +
                "description=Re-applies Aduana firewall rules at boot\n"
        )
        File(dir, "service.sh").writeText(
            "#!/system/bin/sh\n" +
                "until [ \"\$(getprop sys.boot_completed)\" = \"1\" ]; do sleep 2; done\n" +
                "sleep 10\n" +
                "[ -f $DATA_DIR/apply.sh ] && sh $DATA_DIR/apply.sh\n"
        )
        val r = Shell.cmd(
            "mkdir -p $MODULE_DIR",
            "cp ${dir.absolutePath}/module.prop $MODULE_DIR/module.prop",
            "cp ${dir.absolutePath}/service.sh $MODULE_DIR/service.sh",
            "chmod 755 $MODULE_DIR/service.sh"
        ).exec()
        return if (r.isSuccess) {
            ApplyResult(true, "Módulo de arranque instalado (activo tras reiniciar)")
        } else {
            ApplyResult(false, "No se pudo instalar el módulo de arranque")
        }
    }
}
