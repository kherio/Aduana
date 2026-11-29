/*
 * nflogger - tiny netfilter NFLOG reader for Aduana.
 *
 * Binds up to three NFLOG groups over one NETLINK_NETFILTER socket (needs CAP_NET_ADMIN, i.e.
 * run as root) and prints one line per interesting packet to stdout:
 *
 *   group "conn" (new outbound connections, first bytes of the packet):
 *       <uid> <TCP|UDP|ICMP|IP<n>> <destination ip> <destination port>
 *   group "sni"  (first data packet of TLS connections, outbound):
 *       H <destination ip> <server name from the ClientHello SNI>
 *   group "dns"  (UDP DNS responses, inbound):
 *       H <resolved ip> <queried name>          (one line per A / AAAA answer)
 *
 * It prints "READY" once the connection group is bound. Errors go to stderr (exit code != 0).
 * A group number of 0 disables that group.
 *
 * Usage: nflogger [conn_group [sni_group [dns_group]]]     (defaults: 17 18 19)
 */
#include <arpa/inet.h>
#include <ctype.h>
#include <errno.h>
#include <linux/netfilter/nfnetlink.h>
#include <linux/netfilter/nfnetlink_log.h>
#include <linux/netlink.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <unistd.h>

#ifndef NETLINK_NETFILTER
#define NETLINK_NETFILTER 12
#endif
#ifndef NLA_ALIGNTO
#define NLA_ALIGNTO 4
#define NLA_ALIGN(len) (((len) + NLA_ALIGNTO - 1) & ~(NLA_ALIGNTO - 1))
#endif
#ifndef NLA_HDRLEN
#define NLA_HDRLEN ((int)NLA_ALIGN(sizeof(struct nlattr)))
#endif

#define NFGEN_LEN NLMSG_ALIGN(sizeof(struct nfgenmsg))

/* ------------------------------------------------------------------------------------------ */
/* netlink plumbing                                                                           */
/* ------------------------------------------------------------------------------------------ */

/* Waits for the kernel ACK of the last request. Returns 0 on success, -errno otherwise. */
static int wait_ack(int fd) {
    char buf[1024];
    for (;;) {
        ssize_t n = recv(fd, buf, sizeof(buf), 0);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -errno;
        }
        int len = (int)n;
        struct nlmsghdr *nlh = (struct nlmsghdr *)buf;
        for (; NLMSG_OK(nlh, len); nlh = NLMSG_NEXT(nlh, len)) {
            if (nlh->nlmsg_type == NLMSG_ERROR) {
                struct nlmsgerr *e = (struct nlmsgerr *)NLMSG_DATA(nlh);
                return e->error;
            }
        }
    }
}

static int send_cfg(int fd, uint16_t group, uint16_t attr, const void *data, uint16_t dlen) {
    char buf[128];
    memset(buf, 0, sizeof(buf));
    struct nlmsghdr *nlh = (struct nlmsghdr *)buf;
    struct nfgenmsg *nfg = (struct nfgenmsg *)(buf + NLMSG_HDRLEN);
    struct nlattr *na = (struct nlattr *)(buf + NLMSG_HDRLEN + NFGEN_LEN);

    nlh->nlmsg_type = (NFNL_SUBSYS_ULOG << 8) | NFULNL_MSG_CONFIG;
    nlh->nlmsg_flags = NLM_F_REQUEST | NLM_F_ACK;
    nlh->nlmsg_seq = attr;
    nfg->nfgen_family = AF_UNSPEC;
    nfg->version = NFNETLINK_V0;
    nfg->res_id = htons(group);

    na->nla_type = attr;
    na->nla_len = NLA_HDRLEN + dlen;
    memcpy((char *)na + NLA_HDRLEN, data, dlen);
    nlh->nlmsg_len = NLMSG_HDRLEN + NFGEN_LEN + NLA_ALIGN(na->nla_len);

    if (send(fd, buf, nlh->nlmsg_len, 0) < 0) return -errno;
    return wait_ack(fd);
}

/* Binds [group] and asks for up to [range] bytes of every logged packet. */
static int setup_group(int fd, uint16_t group, uint32_t range, const char **what) {
    struct nfulnl_msg_config_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.command = NFULNL_CFG_CMD_BIND;
    int err = send_cfg(fd, group, NFULA_CFG_CMD, &cmd, sizeof(cmd));
    if (err) { *what = "bind"; return err; }

    struct nfulnl_msg_config_mode mode;
    memset(&mode, 0, sizeof(mode));
    mode.copy_range = htonl(range);
    mode.copy_mode = NFULNL_COPY_PACKET;
    err = send_cfg(fd, group, NFULA_CFG_MODE, &mode, sizeof(mode));
    if (err) { *what = "mode"; return err; }

    uint32_t qthresh = htonl(1); /* deliver every packet immediately */
    err = send_cfg(fd, group, NFULA_CFG_QTHRESH, &qthresh, sizeof(qthresh));
    if (err) { *what = "qthresh"; return err; }

    uint32_t timeout = htonl(10); /* 1/100 s */
    err = send_cfg(fd, group, NFULA_CFG_TIMEOUT, &timeout, sizeof(timeout));
    if (err) { *what = "timeout"; return err; }
    return 0;
}

/* ------------------------------------------------------------------------------------------ */
/* packet parsing                                                                             */
/* ------------------------------------------------------------------------------------------ */

struct ipinfo {
    int v6;
    uint8_t proto;
    int hdr; /* length of the IP header */
    const uint8_t *src;
    const uint8_t *dst;
};

static int parse_ip(const uint8_t *pl, int plen, struct ipinfo *ip) {
    if (plen < 20) return 0;
    int ver = pl[0] >> 4;
    if (ver == 4) {
        ip->v6 = 0;
        ip->hdr = (pl[0] & 0x0f) * 4;
        if (ip->hdr < 20 || ip->hdr > plen) return 0;
        ip->proto = pl[9];
        ip->src = pl + 12;
        ip->dst = pl + 16;
        return 1;
    }
    if (ver == 6 && plen >= 40) {
        ip->v6 = 1;
        ip->hdr = 40; /* extension headers are not followed */
        ip->proto = pl[6];
        ip->src = pl + 8;
        ip->dst = pl + 24;
        return 1;
    }
    return 0;
}

static const char *ntop(int v6, const uint8_t *a, char *buf, size_t len) {
    return inet_ntop(v6 ? AF_INET6 : AF_INET, a, buf, len);
}

static const char *proto_name(uint8_t p, char *tmp, size_t tmplen) {
    switch (p) {
        case 6: return "TCP";
        case 17: return "UDP";
        case 1:
        case 58: return "ICMP";
        default: snprintf(tmp, tmplen, "IP%u", p); return tmp;
    }
}

/* group "conn" */
static void emit_conn(const uint8_t *pl, int plen, uint32_t uid) {
    struct ipinfo ip;
    char buf[INET6_ADDRSTRLEN], tmp[16];
    if (!parse_ip(pl, plen, &ip)) return;
    if (!ntop(ip.v6, ip.dst, buf, sizeof(buf))) return;
    unsigned dport = 0;
    if ((ip.proto == 6 || ip.proto == 17) && plen >= ip.hdr + 4) {
        dport = ((unsigned)pl[ip.hdr + 2] << 8) | pl[ip.hdr + 3];
    }
    printf("%u %s %s %u\n", uid, proto_name(ip.proto, tmp, sizeof(tmp)), buf, dport);
    fflush(stdout);
}

/* Only plain hostname characters are accepted; the result is lower-cased. */
static int valid_host(char *s, int n) {
    if (n <= 0 || n > 253) return 0;
    for (int i = 0; i < n; i++) {
        unsigned char c = (unsigned char)s[i];
        if (!(isalnum(c) || c == '.' || c == '-' || c == '_')) return 0;
        s[i] = (char)tolower(c);
    }
    return 1;
}

/* TLS ClientHello -> server_name. [p, len) starts at the TLS record. */
static int parse_sni(const uint8_t *p, int len, char *out, int outlen) {
    if (len < 9 || p[0] != 0x16) return 0; /* handshake record */
    p += 5; len -= 5;
    if (p[0] != 0x01) return 0; /* ClientHello */
    p += 4; len -= 4; /* type + 3-byte length */
    if (len < 34) return 0;
    p += 34; len -= 34; /* version + random */
    if (len < 1) return 0;
    int n = p[0]; p += 1 + n; len -= 1 + n; /* session id */
    if (len < 2) return 0;
    n = (p[0] << 8) | p[1]; p += 2 + n; len -= 2 + n; /* cipher suites */
    if (len < 1) return 0;
    n = p[0]; p += 1 + n; len -= 1 + n; /* compression methods */
    if (len < 2) return 0;
    n = (p[0] << 8) | p[1]; p += 2; len -= 2; /* extensions */
    if (n < len) len = n;
    while (len >= 4) {
        int type = (p[0] << 8) | p[1];
        int l = (p[2] << 8) | p[3];
        p += 4; len -= 4;
        if (l > len) return 0;
        if (type == 0) { /* server_name */
            if (l < 5) return 0;
            int name_type = p[2];
            int nl = (p[3] << 8) | p[4];
            if (name_type != 0 || nl <= 0 || 5 + nl > l || nl >= outlen) return 0;
            memcpy(out, p + 5, (size_t)nl);
            out[nl] = 0;
            return valid_host(out, nl);
        }
        p += l; len -= l;
    }
    return 0;
}

/* group "sni" */
static void emit_sni(const uint8_t *pl, int plen) {
    struct ipinfo ip;
    char buf[INET6_ADDRSTRLEN], name[256];
    if (!parse_ip(pl, plen, &ip) || ip.proto != 6 || plen < ip.hdr + 20) return;
    int doff = (pl[ip.hdr + 12] >> 4) * 4;
    int off = ip.hdr + doff;
    if (doff < 20 || off >= plen) return;
    if (!parse_sni(pl + off, plen - off, name, sizeof(name))) return;
    if (!ntop(ip.v6, ip.dst, buf, sizeof(buf))) return;
    printf("H %s %s\n", buf, name);
    fflush(stdout);
}

/* Returns the offset after the (possibly compressed) name at [off], or -1. */
static int dns_skip_name(const uint8_t *m, int len, int off) {
    for (;;) {
        if (off >= len) return -1;
        uint8_t c = m[off];
        if (c == 0) return off + 1;
        if ((c & 0xC0) == 0xC0) return off + 2 <= len ? off + 2 : -1;
        if (c & 0xC0) return -1;
        off += 1 + c;
    }
}

/* group "dns": UDP DNS response -> "H <ip> <qname>" for every A / AAAA record. */
static void emit_dns(const uint8_t *pl, int plen) {
    struct ipinfo ip;
    if (!parse_ip(pl, plen, &ip) || ip.proto != 17 || plen < ip.hdr + 8 + 12) return;
    const uint8_t *m = pl + ip.hdr + 8;
    int len = plen - ip.hdr - 8;

    if (!(m[2] & 0x80) || (m[3] & 0x0f) != 0) return; /* response, NOERROR */
    int qd = (m[4] << 8) | m[5];
    int an = (m[6] << 8) | m[7];
    if (qd != 1 || an < 1) return;

    /* question name (labels, no compression in questions) */
    char qname[256];
    int off = 12, q = 0;
    for (;;) {
        if (off >= len) return;
        int c = m[off++];
        if (c == 0) break;
        if (c & 0xC0) return;
        if (off + c > len || q + c + 1 >= (int)sizeof(qname)) return;
        if (q) qname[q++] = '.';
        memcpy(qname + q, m + off, (size_t)c);
        q += c;
        off += c;
    }
    qname[q] = 0;
    if (!valid_host(qname, q)) return;
    off += 4; /* qtype + qclass */

    for (int i = 0; i < an && i < 32; i++) {
        off = dns_skip_name(m, len, off);
        if (off < 0 || off + 10 > len) return;
        int type = (m[off] << 8) | m[off + 1];
        int rdlen = (m[off + 8] << 8) | m[off + 9];
        off += 10;
        if (off + rdlen > len) return;
        char buf[INET6_ADDRSTRLEN];
        if (type == 1 && rdlen == 4 && inet_ntop(AF_INET, m + off, buf, sizeof(buf))) {
            printf("H %s %s\n", buf, qname);
        } else if (type == 28 && rdlen == 16 && inet_ntop(AF_INET6, m + off, buf, sizeof(buf))) {
            printf("H %s %s\n", buf, qname);
        }
        off += rdlen;
    }
    fflush(stdout);
}

/* ------------------------------------------------------------------------------------------ */

int main(int argc, char **argv) {
    uint16_t g_conn = argc > 1 ? (uint16_t)atoi(argv[1]) : 17;
    uint16_t g_sni = argc > 2 ? (uint16_t)atoi(argv[2]) : 18;
    uint16_t g_dns = argc > 3 ? (uint16_t)atoi(argv[3]) : 19;

    int fd = socket(AF_NETLINK, SOCK_RAW, NETLINK_NETFILTER);
    if (fd < 0) {
        fprintf(stderr, "socket: %s\n", strerror(errno));
        return 1;
    }
    struct sockaddr_nl sa;
    memset(&sa, 0, sizeof(sa));
    sa.nl_family = AF_NETLINK;
    if (bind(fd, (struct sockaddr *)&sa, sizeof(sa)) < 0) {
        fprintf(stderr, "bind: %s\n", strerror(errno));
        return 1;
    }
    int rcvbuf = 2 << 20;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));

    const char *what = "";
    int err;
    if (g_conn) {
        err = setup_group(fd, g_conn, 128, &what);
        if (err) {
            fprintf(stderr, "nflog group %u (%s) failed: %s\n", g_conn, what, strerror(-err));
            return 2;
        }
    }
    /* The name groups are optional: warn and carry on without them. */
    if (g_sni && (err = setup_group(fd, g_sni, 1600, &what))) {
        fprintf(stderr, "warning: sni group %u (%s) failed: %s\n", g_sni, what, strerror(-err));
        g_sni = 0;
    }
    if (g_dns && (err = setup_group(fd, g_dns, 1500, &what))) {
        fprintf(stderr, "warning: dns group %u (%s) failed: %s\n", g_dns, what, strerror(-err));
        g_dns = 0;
    }

    puts("READY");
    fflush(stdout);

    static uint8_t buf[65536];
    for (;;) {
        ssize_t n = recv(fd, buf, sizeof(buf), 0);
        if (n < 0) {
            if (errno == EINTR || errno == ENOBUFS) continue;
            fprintf(stderr, "recv: %s\n", strerror(errno));
            return 3;
        }
        int len = (int)n;
        struct nlmsghdr *nlh = (struct nlmsghdr *)buf;
        for (; NLMSG_OK(nlh, len); nlh = NLMSG_NEXT(nlh, len)) {
            if (nlh->nlmsg_type != ((NFNL_SUBSYS_ULOG << 8) | NFULNL_MSG_PACKET)) continue;

            struct nfgenmsg *nfg = (struct nfgenmsg *)NLMSG_DATA(nlh);
            uint16_t group = ntohs(nfg->res_id);

            struct nlattr *na = (struct nlattr *)((char *)nlh + NLMSG_HDRLEN + NFGEN_LEN);
            int alen = (int)nlh->nlmsg_len - NLMSG_HDRLEN - (int)NFGEN_LEN;
            const uint8_t *payload = NULL;
            int plen = 0;
            uint32_t uid = 0;
            int has_uid = 0;

            while (alen >= NLA_HDRLEN && na->nla_len >= NLA_HDRLEN && (int)na->nla_len <= alen) {
                int type = na->nla_type & 0x3fff;
                const uint8_t *d = (const uint8_t *)na + NLA_HDRLEN;
                int dl = (int)na->nla_len - NLA_HDRLEN;
                if (type == NFULA_PAYLOAD) {
                    payload = d;
                    plen = dl;
                } else if (type == NFULA_UID && dl >= 4) {
                    uint32_t v;
                    memcpy(&v, d, 4);
                    uid = ntohl(v);
                    has_uid = 1;
                }
                int adv = NLA_ALIGN(na->nla_len);
                na = (struct nlattr *)((char *)na + adv);
                alen -= adv;
            }
            if (!payload) continue;

            if (group == g_conn) {
                if (has_uid) emit_conn(payload, plen, uid);
            } else if (group == g_sni && g_sni) {
                emit_sni(payload, plen);
            } else if (group == g_dns && g_dns) {
                emit_dns(payload, plen);
            }
        }
    }
}
