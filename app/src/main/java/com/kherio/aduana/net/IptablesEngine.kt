package com.kherio.aduana.net

import android.content.Context
import com.kherio.aduana.Prefs
import com.kherio.aduana.data.Rule
import com.topjohnwu.superuser.Shell
import java.io.File
import java.net.InetAddress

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
    const val DNS_GROUP = 18
    const val CHAIN_IN = "ADUANA_IN"
    private const val DATA_DIR = "/data/adb/aduana"
    private const val MODULE_DIR = "/data/adb/modules/aduana"

    private val IP_RE = Regex("^[0-9a-fA-F:.]+(/\\d{1,3})?$")
    private val PORT_RE = Regex("^\\d{1,5}(:\\d{1,5})?$")
    private val DOMAIN_RE = Regex("^(\\*\\.)?[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)+$")
    private const val WATCH_PID = "$DATA_DIR/expire.pid"

    data class ApplyResult(val ok: Boolean, val message: String)

    fun isValidIp(s: String) = IP_RE.matches(s)
    fun isValidPort(s: String) = PORT_RE.matches(s)
    fun isValidDomain(s: String) = DOMAIN_RE.matches(s)

    /**
     * [domainIps] expands a domain rule to the IPs to block. Rules with an expiry get a guard
     * so the stored script (re-run at boot or by the expiry watcher) skips them once expired.
     */
    fun buildScript(
        rules: List<Rule>,
        uidOf: (String) -> Int?,
        nflog: Boolean,
        dns: Boolean = false,
        domainIps: (String) -> Set<String> = { emptySet() },
        now: Long = System.currentTimeMillis()
    ): List<String> {
        val cmds = ArrayList<String>()
        // ALLOW rules first so they work as exceptions to later BLOCK rules.
        val active = rules.filter { it.enabled && (it.expiresAt == null || it.expiresAt > now) }
        val ordered = active.sortedBy { if (it.action == "ALLOW") 0 else 1 }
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
            for (r in ordered) {
                val rc = ruleCmds(t, r, uidOf, domainIps)
                val exp = r.expiresAt
                for (c in rc) {
                    cmds += if (exp != null) "[ \"\$(date +%s)\" -lt ${exp / 1000} ] && $c" else c
                }
            }

            // DNS responses (UDP source port 53) are copied to a second NFLOG group so the
            // helper can learn which domain each IP belongs to.
            cmds += "$t -w -N $CHAIN_IN 2>/dev/null"
            cmds += "$t -w -F $CHAIN_IN"
            cmds += "$t -w -C INPUT -j $CHAIN_IN 2>/dev/null || $t -w -I INPUT 1 -j $CHAIN_IN"
            if (dns) {
                cmds += "$t -w -A $CHAIN_IN -p udp --sport 53 " +
                    "-j NFLOG --nflog-group $DNS_GROUP --nflog-size 1500"
            }
        }
        cmds += watcherCmds(ordered.mapNotNull { it.expiresAt }.filter { it > now }.sorted().map { it / 1000 })
        return cmds
    }

    /**
     * Re-runs the stored script at every expiry so temporary rules disappear on time even when
     * the app is closed. The watcher replaces itself on each apply (pid file).
     */
    private fun watcherCmds(expiries: List<Long>): List<String> {
        val kill = "[ -f $WATCH_PID ] && grep -q aduana_watch /proc/\$(cat $WATCH_PID)/cmdline 2>/dev/null && " +
            "kill \$(cat $WATCH_PID)"
        if (expiries.isEmpty()) return listOf(kill)
        val list = expiries.distinct().joinToString(" ")
        val body = "echo \$\$ > $WATCH_PID; for t in $list; do n=\$(date +%s); " +
            "if [ \$t -gt \$n ]; then sleep \$((t-n+1)); sh $DATA_DIR/apply.sh; fi; done"
        return listOf(
            kill,
            "nohup sh -c '$body' aduana_watch >/dev/null 2>&1 </dev/null &"
        )
    }

    private fun ruleCmds(
        t: String, r: Rule, uidOf: (String) -> Int?, domainIps: (String) -> Set<String>
    ): List<String> {
        val base = StringBuilder("$t -w -A $CHAIN")

        if (r.pkg != null) {
            val uid = uidOf(r.pkg) ?: return emptyList()
            base.append(" -m owner --uid-owner $uid")
        }
        when (r.iface) {
            "WIFI" -> base.append(" -o wlan+")
            "MOBILE" -> base.append(" -o rmnet+")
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

        // Destinations: a literal IP/CIDR, the IPs of a domain, or anything.
        val dests: List<String?> = when {
            r.domain != null -> {
                if (!isValidDomain(r.domain)) return emptyList()
                domainIps(r.domain)
                    .filter { isValidIp(it) && (':' in it) == (t == "ip6tables") }
                    .ifEmpty { return emptyList() }
            }
            r.ip != null -> {
                if (!isValidIp(r.ip)) return emptyList()
                if ((':' in r.ip) != (t == "ip6tables")) return emptyList() // other family
                listOf(r.ip)
            }
            else -> listOf(null)
        }

        val out = ArrayList<String>()
        for (d in dests) for (p in protos) {
            out += buildString {
                append(base)
                if (d != null) append(" -d $d")
                if (p != null) append(" -p $p")
                if (port != null) append(" --dport $port")
                append(" -j $target")
            }
        }
        return out
    }

    /** Resolves [host] with a time limit (a blocked or slow resolver must not hang the apply). */
    private fun resolve(host: String): List<String> {
        var res: List<String> = emptyList()
        val th = Thread {
            res = try {
                InetAddress.getAllByName(host).mapNotNull { it.hostAddress }
            } catch (e: Exception) {
                emptyList()
            }
        }
        th.isDaemon = true
        th.start()
        th.join(3000)
        return res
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
        val dns = nflog && Prefs.domainsEnabled(ctx)
        val patterns = rules.filter { it.enabled && it.domain != null }.mapNotNull { it.domain }
        DomainCache.watched = patterns
        val resolved = HashMap<String, Set<String>>()
        for (d in patterns.distinct()) {
            resolved[d] = DomainCache.ipsFor(d) + resolve(d.removePrefix("*."))
        }
        val cmds = buildScript(rules, uidOf, nflog, dns, { resolved[it] ?: emptySet() })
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

        val active = rules.count { it.enabled && (it.expiresAt == null || it.expiresAt > System.currentTimeMillis()) }
        return if (res.err.isEmpty()) {
            ApplyResult(true, "Reglas aplicadas ($active activas)")
        } else {
            ApplyResult(false, "Errores al aplicar: " + res.err.take(2).joinToString(" | "))
        }
    }

    /** True if the IPv4 chain currently contains the NFLOG logging rule. */
    fun hasNflogRule(): Boolean =
        Shell.cmd("iptables -w -S $CHAIN 2>/dev/null").exec().out.any { it.contains("NFLOG") }

    /** True if the IPv4 input chain currently contains the DNS logging rule. */
    fun hasDnsRule(): Boolean =
        Shell.cmd("iptables -w -S $CHAIN_IN 2>/dev/null").exec().out.any { it.contains("NFLOG") }

    /** Panic button: remove the chain and its hook (IPv4 and IPv6). */
    fun clear(): ApplyResult {
        val cmds = ArrayList<String>()
        for (t in listOf("iptables", "ip6tables")) {
            cmds += "$t -w -D OUTPUT -j $CHAIN 2>/dev/null"
            cmds += "$t -w -F $CHAIN 2>/dev/null"
            cmds += "$t -w -X $CHAIN 2>/dev/null"
            cmds += "$t -w -D INPUT -j $CHAIN_IN 2>/dev/null"
            cmds += "$t -w -F $CHAIN_IN 2>/dev/null"
            cmds += "$t -w -X $CHAIN_IN 2>/dev/null"
        }
        cmds += watcherCmds(emptyList())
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
