package com.kherio.aduana.net

import android.content.Context
import com.kherio.aduana.data.Rule
import com.topjohnwu.superuser.Shell
import java.io.File
import com.kherio.aduana.Prefs

/**
 * Translates [Rule]s into iptables / ip6tables commands in a dedicated chain (ADUANA_OUT),
 * hooked at the top of OUTPUT. Everything is rebuilt from scratch on every apply.
 *
 * Commands run as root, so every value that reaches a command line is validated here
 * (the UI validation is not trusted).
 */
object IptablesEngine {
    const val CHAIN = "ADUANA_OUT"
    const val CHAIN_IN = "ADUANA_IN"
    const val NFLOG_GROUP = 17
    const val SNI_GROUP = 18
    const val DNS_GROUP = 19

    /** Pseudo rule id used for the "block everything else" rule of the strict mode. */
    const val STRICT_ID = -1L

    private const val DATA_DIR = "/data/adb/aduana"
    private const val MODULE_DIR = "/data/adb/modules/aduana"
    private const val MAX_IPS_PER_RULE = 64

    private val IP_RE = Regex("^[0-9a-fA-F:.]+(/\\d{1,3})?$")
    private val PORT_RE = Regex("^\\d{1,5}(:\\d{1,5})?$")
    private val DOMAIN_RE = Regex("^[a-z0-9]([a-z0-9._-]{0,251}[a-z0-9])?$")

    data class ApplyResult(val ok: Boolean, val message: String)

    /** What to build besides the user rules. */
    data class Options(
        val nflog: Boolean,
        val captureHosts: Boolean,
        val strict: Boolean,
        val screenOff: Boolean,
        val ownUid: Int
    )

    /** Position (1-based) of a rule inside its chain, used to map iptables counters back to rules. */
    data class Pos(val table: String, val line: Int, val ruleId: Long)

    class Built(val cmds: List<String>, val positions: List<Pos>)

    fun isValidIp(s: String) = IP_RE.matches(s)
    fun isValidPort(s: String) = PORT_RE.matches(s)

    /** Lower-cases and strips a leading "*." / "."; returns null when it is not a valid host name. */
    fun normalizeDomain(s: String): String? {
        val d = s.trim().lowercase().removePrefix("*.").removePrefix(".").trimEnd('.')
        return if (DOMAIN_RE.matches(d) && '.' in d) d else null
    }

    fun buildScript(
        rules: List<Rule>,
        uidOf: (String) -> Int?,
        o: Options,
        domainIps: (String) -> List<String>
    ): Built {
        val cmds = ArrayList<String>()
        val positions = ArrayList<Pos>()
        // ALLOW rules first so they work as exceptions to later BLOCK rules.
        val now = System.currentTimeMillis()
        val ordered = rules
            .filter { it.enabled && (!it.screenOffOnly || o.screenOff) }
            .filter { it.expiresAt == null || it.expiresAt > now }
            .sortedBy { if (it.action == "ALLOW") 0 else 1 }

        for (t in listOf("iptables", "ip6tables")) {
            var n = 0
            fun add(cmd: String, id: Long? = null) {
                cmds += cmd
                n++
                if (id != null) positions += Pos(t, n, id)
            }
            cmds += "$t -w -N $CHAIN 2>/dev/null"
            cmds += "$t -w -F $CHAIN"
            cmds += "$t -w -C OUTPUT -j $CHAIN 2>/dev/null || $t -w -I OUTPUT 1 -j $CHAIN"
            add("$t -w -A $CHAIN -o lo -j RETURN")
            if (o.nflog) {
                // Non-terminating: logs every NEW outbound connection (even ones blocked below).
                add("$t -w -A $CHAIN -m conntrack --ctstate NEW -j NFLOG --nflog-group $NFLOG_GROUP")
                if (o.captureHosts) {
                    // The first packets of every TLS connection carry the ClientHello (SNI).
                    add(
                        "$t -w -A $CHAIN -p tcp --dport 443 -m connbytes --connbytes 1:8 " +
                            "--connbytes-dir original --connbytes-mode packets " +
                            "-j NFLOG --nflog-group $SNI_GROUP"
                    )
                }
            }
            for (r in ordered) {
                // Rules with an expiry carry a time guard, so the stored script (boot, watcher)
                // skips them once they are over.
                val guard = r.expiresAt?.let { "[ \"\$(date +%s)\" -lt ${it / 1000} ] && " } ?: ""
                for (c in ruleCmds(t, r, uidOf, domainIps)) add(guard + c, r.id)
            }
            if (o.strict) {
                // Whitelist mode: ALLOW rules above act as the whitelist, every other app is rejected.
                add("$t -w -A $CHAIN -m owner --uid-owner ${o.ownUid} -j RETURN")
                add("$t -w -A $CHAIN -m owner --uid-owner 10000-99999 -j REJECT", STRICT_ID)
            }

            // Incoming DNS answers -> host names for the connections list.
            cmds += "$t -w -N $CHAIN_IN 2>/dev/null"
            cmds += "$t -w -F $CHAIN_IN"
            cmds += "$t -w -C INPUT -j $CHAIN_IN 2>/dev/null || $t -w -I INPUT 1 -j $CHAIN_IN"
            if (o.nflog && o.captureHosts) {
                cmds += "$t -w -A $CHAIN_IN -p udp --sport 53 -j NFLOG --nflog-group $DNS_GROUP"
            }
        }
        cmds += watcherCmds(ordered.mapNotNull { it.expiresAt }.filter { it > now }.map { it / 1000 }.sorted())
        return Built(cmds, positions)
    }

    private const val WATCH_PID = "$DATA_DIR/expire.pid"

    /**
     * Re-runs the stored script at each expiry so temporary rules end on time even with the app
     * closed. Every apply replaces the previous watcher (pid file, checked by its argv[0]).
     */
    private fun watcherCmds(expiries: List<Long>): List<String> {
        val kill = "[ -f $WATCH_PID ] && grep -q aduana_watch /proc/\$(cat $WATCH_PID)/cmdline " +
            "2>/dev/null && kill \$(cat $WATCH_PID)"
        if (expiries.isEmpty()) return listOf(kill)
        val body = "echo \$\$ > $WATCH_PID; for t in ${expiries.distinct().joinToString(" ")}; do " +
            "n=\$(date +%s); if [ \$t -gt \$n ]; then sleep \$((t-n+1)); sh $DATA_DIR/apply.sh; fi; done"
        return listOf(kill, "nohup sh -c '$body' aduana_watch >/dev/null 2>&1 </dev/null &")
    }

    private fun ruleCmds(
        t: String,
        r: Rule,
        uidOf: (String) -> Int?,
        domainIps: (String) -> List<String>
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

        // Destination addresses: the explicit IP, or every IP known for the domain.
        val dests: List<String?> = when {
            r.domain != null -> {
                val d = normalizeDomain(r.domain) ?: return emptyList()
                val v6 = t == "ip6tables"
                val ips = domainIps(d).filter { isValidIp(it) && (':' in it) == v6 }
                if (ips.isEmpty()) return emptyList() // nothing known yet for this family
                ips.take(MAX_IPS_PER_RULE)
            }
            r.ip != null -> {
                if (!isValidIp(r.ip)) return emptyList()
                if ((':' in r.ip) != (t == "ip6tables")) return emptyList() // other family
                listOf(r.ip)
            }
            else -> listOf(null)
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
        val out = ArrayList<String>()
        for (d in dests) {
            for (p in protos) {
                out += buildString {
                    append(base)
                    if (d != null) append(" -d $d")
                    if (p != null) append(" -p $p")
                    if (port != null) append(" --dport $port")
                    append(" -j $target")
                }
            }
        }
        return out
    }

    fun apply(
        ctx: Context,
        rules: List<Rule>,
        o: Options,
        domainIps: (String) -> List<String>
    ): ApplyResult {
        val pm = ctx.packageManager
        val uidOf: (String) -> Int? = { pkg ->
            try {
                pm.getPackageUid(pkg, 0)
            } catch (e: Exception) {
                null
            }
        }
        // Keep the packet counts of the rules we are about to flush.
        foldCounters(ctx)

        val built = buildScript(rules, uidOf, o, domainIps)
        val res = Shell.cmd(*built.cmds.toTypedArray()).exec()

        // Keep a copy of the script so the boot module can restore it.
        val script = "#!/system/bin/sh\n" + built.cmds.joinToString("\n") + "\n"
        val f = File(ctx.filesDir, "apply.sh")
        f.writeText(script)
        Shell.cmd(
            "mkdir -p $DATA_DIR",
            "cp ${f.absolutePath} $DATA_DIR/apply.sh",
            "chmod 755 $DATA_DIR/apply.sh"
        ).exec()

        val nowMs = System.currentTimeMillis()
        val active = rules.count {
            it.enabled && (!it.screenOffOnly || o.screenOff) && (it.expiresAt == null || it.expiresAt > nowMs)
        }
        return if (res.err.isEmpty()) {
            savePositions(ctx, built.positions)
            val extra = if (o.strict) " · modo estricto" else ""
            ApplyResult(true, "Reglas aplicadas ($active activas)$extra")
        } else {
            // A failed command would shift the line numbers: do not trust the counters.
            savePositions(ctx, emptyList())
            ApplyResult(false, "Errores al aplicar: " + res.err.take(2).joinToString(" | "))
        }
    }

    // ---- packet counters -----------------------------------------------------------------

    private fun posFile(ctx: Context) = File(ctx.filesDir, "positions.txt")

    private fun savePositions(ctx: Context, p: List<Pos>) {
        posFile(ctx).writeText(p.joinToString("\n") { "${it.table} ${it.line} ${it.ruleId}" })
    }

    private fun loadPositions(ctx: Context): List<Pos> = try {
        posFile(ctx).readLines().mapNotNull { l ->
            val x = l.split(' ')
            if (x.size != 3) null else Pos(x[0], x[1].toInt(), x[2].toLong())
        }
    } catch (e: Exception) {
        emptyList()
    }

    /** Live packet counters per rule id (sum of IPv4 + IPv6), since the last apply. */
    fun liveCounters(ctx: Context): Map<Long, Long> {
        val pos = loadPositions(ctx)
        if (pos.isEmpty()) return emptyMap()
        val res = Shell.cmd(
            "iptables -w -nvxL $CHAIN --line-numbers 2>/dev/null",
            "echo '#6'",
            "ip6tables -w -nvxL $CHAIN --line-numbers 2>/dev/null"
        ).exec()
        val pk = HashMap<Pair<String, Int>, Long>()
        var table = "iptables"
        for (line in res.out) {
            if (line == "#6") {
                table = "ip6tables"
                continue
            }
            val p = line.trim().split(Regex("\\s+"))
            if (p.size < 3) continue
            val num = p[0].toIntOrNull() ?: continue
            val pkts = p[1].toLongOrNull() ?: continue
            pk[table to num] = pkts
        }
        val out = HashMap<Long, Long>()
        for (x in pos) out.merge(x.ruleId, pk[x.table to x.line] ?: 0L, Long::plus)
        return out
    }

    private fun foldCounters(ctx: Context) {
        val live = liveCounters(ctx).filterValues { it > 0 }
        if (live.isNotEmpty()) Prefs.addRuleCounts(ctx, live)
    }

    /** Total packets blocked/allowed per rule id: saved history plus the live counters. */
    fun totalCounters(ctx: Context): Map<Long, Long> {
        val saved = Prefs.ruleCounts(ctx)
        val live = liveCounters(ctx)
        val out = HashMap(saved)
        for ((k, v) in live) out.merge(k, v, Long::plus)
        return out
    }

    /** True if the IPv4 chain already has the NFLOG rules the current settings need. */
    fun hasNflogRules(capture: Boolean): Boolean {
        val out = Shell.cmd("iptables -w -S $CHAIN 2>/dev/null").exec().out
        val conn = out.any { it.contains("--nflog-group $NFLOG_GROUP") }
        val sni = out.any { it.contains("--nflog-group $SNI_GROUP") }
        return conn && (!capture || sni)
    }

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
