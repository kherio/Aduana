/*
 * nflogger - tiny netfilter NFLOG reader for Aduana.
 *
 * Binds to an NFLOG group over a NETLINK_NETFILTER socket (needs CAP_NET_ADMIN, i.e. run as
 * root) and prints one line per logged packet to stdout:
 *
 *     <uid> <TCP|UDP|ICMP|IP<n>> <destination ip> <destination port>
 *
 * It prints "READY" once the group is bound. Errors go to stderr (exit code != 0).
 * Usage: nflogger [group] [raw]   (default group 17)
 *
 * In "raw" mode it prints "P <hex of the first 1500 bytes of the packet>" per packet instead
 * (used to read DNS responses).
 */
#include <arpa/inet.h>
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

static int cfg_or_die(int fd, uint16_t group, uint16_t attr, const void *data, uint16_t dlen) {
    int err = send_cfg(fd, group, attr, data, dlen);
    if (err != 0) {
        fprintf(stderr, "nflog config (attr %u) failed: %s\n", attr, strerror(-err));
        exit(2);
    }
    return 0;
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

static void emit(const uint8_t *pl, int plen, uint32_t uid) {
    char ip[INET6_ADDRSTRLEN];
    char tmp[16];
    uint8_t proto;
    int hdr;

    if (plen < 20) return;
    if ((pl[0] >> 4) == 4) {
        hdr = (pl[0] & 0x0f) * 4;
        proto = pl[9];
        if (!inet_ntop(AF_INET, pl + 16, ip, sizeof(ip))) return;
    } else if ((pl[0] >> 4) == 6 && plen >= 40) {
        hdr = 40;
        proto = pl[6];
        if (!inet_ntop(AF_INET6, pl + 24, ip, sizeof(ip))) return;
    } else {
        return;
    }

    unsigned dport = 0;
    if ((proto == 6 || proto == 17) && plen >= hdr + 4) {
        dport = ((unsigned)pl[hdr + 2] << 8) | pl[hdr + 3];
    }
    printf("%u %s %s %u\n", uid, proto_name(proto, tmp, sizeof(tmp)), ip, dport);
    fflush(stdout);
}

int main(int argc, char **argv) {
    uint16_t group = argc > 1 ? (uint16_t)atoi(argv[1]) : 17;
    int raw = argc > 2 && strcmp(argv[2], "raw") == 0;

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
    int rcvbuf = 1 << 20;
    setsockopt(fd, SOL_SOCKET, SO_RCVBUF, &rcvbuf, sizeof(rcvbuf));

    struct nfulnl_msg_config_cmd cmd;
    memset(&cmd, 0, sizeof(cmd));
    cmd.command = NFULNL_CFG_CMD_BIND;
    cfg_or_die(fd, group, NFULA_CFG_CMD, &cmd, sizeof(cmd));

    struct nfulnl_msg_config_mode mode;
    memset(&mode, 0, sizeof(mode));
    mode.copy_range = htonl(raw ? 1500 : 128);
    mode.copy_mode = NFULNL_COPY_PACKET;
    cfg_or_die(fd, group, NFULA_CFG_MODE, &mode, sizeof(mode));

    uint32_t qthresh = htonl(1); /* deliver every packet immediately */
    cfg_or_die(fd, group, NFULA_CFG_QTHRESH, &qthresh, sizeof(qthresh));
    uint32_t timeout = htonl(10); /* 1/100 s */
    cfg_or_die(fd, group, NFULA_CFG_TIMEOUT, &timeout, sizeof(timeout));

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
            if (payload && raw) {
                fputs("P ", stdout);
                for (int i = 0; i < plen; i++) printf("%02x", payload[i]);
                fputc('\n', stdout);
                fflush(stdout);
            } else if (payload && has_uid) {
                emit(payload, plen, uid);
            }
        }
    }
}
