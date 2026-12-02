/*
 ============================================================================
 Name        : hev-socks5-session.c
 Author      : hev <r@hev.cc>
 Copyright   : Copyright (c) 2017 - 2023 hev
 Description : Socks5 Session
 ============================================================================
 */

#include <string.h>
#include <netinet/in.h>

#include <lwip/ip_addr.h>

#include "hev-utils.h"
#include "hev-logger.h"
#include "hev-config.h"
#include "hev-config-const.h"
#include "hev-socks5-client.h"
#include "hev-socks5-tunnel.h"
#include "hev-socks5-client-tcp.h"
#include "sw-exits.h"
#include "sw-http.h"
#include "hev-mapped-dns.h"

#include "hev-socks5-session.h"

static void
sw_to_sockaddr (const ip_addr_t *ip, u16_t port, struct sockaddr_storage *ss)
{
    memset (ss, 0, sizeof (*ss));
    if (IP_IS_V6 (ip)) {
        struct sockaddr_in6 *s6 = (struct sockaddr_in6 *)ss;
        s6->sin6_family = AF_INET6;
        memcpy (&s6->sin6_addr, ip_2_ip6 (ip)->addr, 16);
        s6->sin6_port = htons (port);
    } else {
        struct sockaddr_in *s4 = (struct sockaddr_in *)ss;
        s4->sin_family = AF_INET;
        s4->sin_addr.s_addr = ip_2_ip4 (ip)->addr;
        s4->sin_port = htons (port);
    }
}

void
sw_session_set_addrs (HevSocks5SessionData *data, int proto,
                      const void *src_ip, unsigned short src_port,
                      const void *dst_ip, unsigned short dst_port)
{
    const ip_addr_t *dip = dst_ip;
    HevMappedDNS *dns;

    data->sw_proto = proto;
    sw_to_sockaddr (src_ip, src_port, &data->sw_src);
    sw_to_sockaddr (dst_ip, dst_port, &data->sw_dst);

    data->sw_host[0] = '\0';
    dns = hev_mapped_dns_get ();
    if (dns && !IP_IS_V6 (dip)) {
        const char *name =
            hev_mapped_dns_lookup (dns, ntohl (ip_2_ip4 (dip)->addr));
        if (name) {
            strncpy (data->sw_host, name, sizeof (data->sw_host) - 1);
            data->sw_host[sizeof (data->sw_host) - 1] = '\0';
        }
    }
}

/*
 * shuntway: UDP в блок. Без этого сессия кончалась сразу, и каждый следующий
 * пакет того же потока (QUIC повторяет их по многу раз) заводил новую задачу и
 * заново спрашивал Android «чьё соединение». Теперь поток глотается одной
 * сессией, пока не затихнет на время UDP (или туннель не остановят).
 * TCP — сразу отказ, как раньше: приложение узнаёт об этом тут же.
 */
static void
sw_udp_drop (HevSocks5Session *self, HevSocks5SessionData *data)
{
    int released = 0;

    if (data->sw_proto != IPPROTO_UDP)
        return;
    data->sw_drop = 1;
    if (hev_socks5_get_timeout (HEV_SOCKS5 (self)))
        hev_socks5_set_timeout (HEV_SOCKS5 (self),
                                hev_config_get_misc_udp_read_write_timeout ());
    for (;;) {
        released = hev_socks5_session_idle_wait (self, released);
        if (released < 0)
            break;
    }
}

void
hev_socks5_session_run (HevSocks5Session *self)
{
    HevSocks5SessionIface *iface;
    HevSocks5SessionData *data;
    const SwExit *exit;
    HevConfigServer *srv;
    unsigned key;
    int res;

    LOG_D ("%p socks5 session run", self);

    if (!hev_socks5_get_timeout (HEV_SOCKS5 (self)))
        return;

    /* shuntway: выход — по приложению, открывшему соединение. */
    data = (HevSocks5SessionData *)hev_socks5_session_get_node (self);
    exit = sw_exits_route (data->sw_proto, (struct sockaddr *)&data->sw_src,
                           (struct sockaddr *)&data->sw_dst,
                           data->sw_host[0] ? data->sw_host : NULL);
    if (!exit) {
        LOG_D ("%p session blocked", self);
        sw_udp_drop (self, data);
        return;
    }
    /* HTTP-прокси возит только TCP: UDP через него блокируется, не уходит мимо.
     * Так же — SOCKS5 с выключенным UDP. */
    if ((exit->type == SW_EXIT_HTTP || exit->type == SW_EXIT_SOCKS5_TCP) &&
        data->sw_proto != IPPROTO_TCP) {
        sw_udp_drop (self, data);
        return;
    }

    srv = (HevConfigServer *)&exit->srv;
    key = sw_exits_key ((struct sockaddr *)&data->sw_dst,
                        data->sw_host[0] ? data->sw_host : NULL);
    data->sw_exit = exit;
    data->sw_key = key;

    res = hev_socks5_client_connect (HEV_SOCKS5_CLIENT (self), srv->addr,
                                     srv->port);
    if (res < 0) {
        LOG_I ("%p socks5 session connect", self);
        sw_exits_report (exit, 0, key);
        return;
    }

    if (exit->type == SW_EXIT_HTTP) {
        HevSocks5ClientTCP *tcp = HEV_SOCKS5_CLIENT_TCP (self);

        /* Как в hev_socks5_client_handshake: рукопожатие — со временем
         * подключения (оно уже стоит после connect), дальше — простой TCP. */
        res = sw_http_connect (HEV_SOCKS5 (self), tcp->addr, srv->user,
                               srv->pass);
        if (res < 0) {
            LOG_I ("%p http session handshake", self);
            sw_exits_report (exit, 0, key);
            return;
        }
        if (hev_socks5_get_timeout (HEV_SOCKS5 (self)))
            hev_socks5_set_timeout (
                HEV_SOCKS5 (self),
                hev_config_get_misc_tcp_read_write_timeout ());
    } else {
        if (srv->user && srv->pass) {
            hev_socks5_client_set_auth (HEV_SOCKS5_CLIENT (self), srv->user,
                                        srv->pass);
        }

        res = hev_socks5_client_handshake (HEV_SOCKS5_CLIENT (self),
                                           srv->pipeline);
        if (res < 0) {
            LOG_I ("%p socks5 session handshake", self);
            sw_exits_report (exit, 0, key);
            return;
        }
    }
    /* Xray отвечает на рукопожатие сразу, ещё не дозвонившись до сервера:
     * у таких выходов итог — по ответу сервера (первые байты — отвечает;
     * приложение отправило данные, а соединение закрылось без ответа — нет).
     * UDP через них не оценить — без отчёта. */
    if (!exit->late)
        sw_exits_report (exit, 1, key);
    else if (data->sw_proto == IPPROTO_TCP)
        data->sw_late = exit;

    iface = HEV_OBJECT_GET_IFACE (self, HEV_SOCKS5_SESSION_TYPE);
    iface->splicer (self);

    if (data->sw_late && data->sw_up && !data->sw_up_eof && !data->sw_slow)
        sw_exits_report (data->sw_late, 0, key);
    data->sw_late = NULL;
}

/*
 * shuntway: через Xray приложение отправило запрос, а ответа нет дольше срока
 * подключения (10 с). Раньше соединение тут же рвалось — и медленный, но живой
 * ответ (долгий опрос, тяжёлый запрос) не доходил. Теперь неудача засчитывается
 * сразу (по ней «Авто» заметит мёртвый сервер так же быстро), а соединение ждёт
 * до потолка SW_LATE_CEIL_MS от начала ожидания.
 */
int
sw_session_late_slow (HevSocks5Session *self)
{
    HevSocks5SessionData *data;
    int wait;

    data = (HevSocks5SessionData *)hev_socks5_session_get_node (self);
    if (!data->sw_late || !data->sw_up || data->sw_up_eof || data->sw_slow)
        return 0;
    /* Срок 0 — сессию закрывают (terminate): не продлевать. */
    if (!hev_socks5_get_timeout (HEV_SOCKS5 (self)))
        return 0;
    wait = SW_LATE_CEIL_MS - hev_config_get_misc_connect_timeout ();
    if (wait <= 0)
        return 0;
    data->sw_slow = 1;
    sw_exits_report (data->sw_late, 0, data->sw_key);
    hev_socks5_set_timeout (HEV_SOCKS5 (self), wait);
    return 1;
}

void
hev_socks5_session_terminate (HevSocks5Session *self)
{
    HevSocks5SessionIface *iface;

    LOG_D ("%p socks5 session terminate", self);

    iface = HEV_OBJECT_GET_IFACE (self, HEV_SOCKS5_SESSION_TYPE);
    hev_socks5_set_timeout (HEV_SOCKS5 (self), 0);
    hev_task_wakeup (iface->get_task (self));
}

/*
 * Wait for I/O while the session has nothing in flight. The caller must have
 * left the frame that holds its buffers, so that after an idle period the
 * stack memory below can be released. A timeout not longer than the idle
 * period is waited as is, without releasing.
 *
 * Returns 1 when the stack has been released. The caller must poll its I/O
 * again, as a wakeup arriving with the idle timer is not seen here, and pass
 * released as nonzero to the next wait if it still has nothing to do.
 */
int
hev_socks5_session_idle_wait (HevSocks5Session *self, int released)
{
    HevSocks5 *s5 = HEV_SOCKS5 (self);
    int timeout = s5->timeout;
    int remain;

    if (!released && (timeout < 0 || timeout > SESSION_IDLE_RELEASE_TIME)) {
        remain = hev_task_sleep (SESSION_IDLE_RELEASE_TIME);
        if (remain > 0)
            goto woken;

        hev_task_release_stack (hev_task_self ());
        return 1;
    }

    if (timeout < 0) {
        hev_task_yield (HEV_TASK_WAITIO);
        goto woken;
    }

    /* The timeout may be changed (terminate) while sleeping. */
    if (released && timeout > SESSION_IDLE_RELEASE_TIME)
        timeout -= SESSION_IDLE_RELEASE_TIME;

    remain = hev_task_sleep (timeout);
    if (remain <= 0) {
        if (sw_session_late_slow (self))
            goto woken;
        LOG_I ("%p io timeout", self);
        return -1;
    }

woken:
    hev_socks5_tunnel_update_session (hev_socks5_session_get_node (self));
    return 0;
}

void
hev_socks5_session_set_task (HevSocks5Session *self, HevTask *task)
{
    HevSocks5SessionIface *iface;

    iface = HEV_OBJECT_GET_IFACE (self, HEV_SOCKS5_SESSION_TYPE);
    iface->set_task (self, task);
}

HevListNode *
hev_socks5_session_get_node (HevSocks5Session *self)
{
    HevSocks5SessionIface *iface;

    iface = HEV_OBJECT_GET_IFACE (self, HEV_SOCKS5_SESSION_TYPE);
    return iface->get_node (self);
}

int
hev_socks5_session_bind (HevSocks5 *self, int fd, const struct sockaddr *dest)
{
    HevConfigServer *srv;
    unsigned int mark;

    LOG_D ("%p socks5 session bind", self);

    srv = hev_config_get_socks5_server ();
    mark = srv->mark;

    if (mark) {
        int res;

        res = set_sock_mark (fd, mark);
        if (res < 0)
            return -1;
    }

    set_sock_tcp_fastopen (fd, srv->fastopen);

    return 0;
}

void *
hev_socks5_session_iface (void)
{
    static char type;

    return &type;
}
