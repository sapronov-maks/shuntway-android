/*
 ============================================================================
 Name        : sw-direct.c
 Description : shuntway: выход «напрямую» — встроенный SOCKS5-сервер.

 Слушает 127.0.0.1 на случайном порту, со случайными логином и паролем
 (их знает только таблица выходов) — иначе чужое приложение из VPN могло
 бы уйти через него мимо прокси. Имена сайтов сервер разрешает сам
 (системный DNS процесса VPN, мимо туннеля).
 ============================================================================
 */

#include <errno.h>
#include <string.h>
#include <unistd.h>
#include <netinet/in.h>
#include <sys/socket.h>

#include <hev-task.h>
#include <hev-task-io.h>
#include <hev-task-io-socket.h>
#include <hev-memory-allocator.h>
#include <hev-socks5-misc.h>
#include <hev-socks5-server.h>
#include <hev-socks5-user.h>
#include <hev-socks5-authenticator.h>
#include <stdlib.h>

#include "hev-list.h"
#include "hev-config.h"
#include "hev-logger.h"
#include "sw-exits.h"

#include "sw-direct.h"

typedef struct _XaConn SwConn;

struct _XaConn
{
    HevListNode node;
    HevSocks5Server *server;
    HevTask *task;
};

static int listen_fd = -1;
static int stopping;
static HevTask *listener;
static HevList conns;
static HevSocks5Authenticator *auth;

static int
stop_yielder (HevTaskYieldType type, void *data)
{
    if (stopping)
        return -1;
    hev_task_yield (type);
    return stopping ? -1 : 0;
}

/* Случайная строка из букв и цифр. */
static void
random_token (char *out, size_t len)
{
    static const char abc[] = "abcdefghijkmnpqrstuvwxyz23456789";
    unsigned char raw[64];
    size_t i;

    arc4random_buf (raw, len);
    for (i = 0; i < len; i++)
        out[i] = abc[raw[i] % 32];
    out[len] = '\0';
}

static void
conn_entry (void *data)
{
    SwConn *c = data;

    hev_socks5_server_run (c->server);

    hev_list_del (&conns, &c->node);
    hev_object_unref (HEV_OBJECT (c->server));
    hev_free (c);
}

static void
listener_entry (void *data)
{
    HevTask *self = hev_task_self ();
    int stack_size = hev_config_get_misc_task_stack_size ();

    hev_task_add_fd (self, listen_fd, POLLIN);

    while (!stopping) {
        SwConn *c;
        int fd;

        fd = hev_task_io_socket_accept (listen_fd, NULL, NULL, stop_yielder,
                                        NULL);
        if (fd < 0) {
            if (stopping)
                break;
            if (errno == EINTR || errno == ECONNABORTED || errno == EAGAIN)
                continue;
            LOG_E ("sw direct accept %d", errno);
            break;
        }
        if (stopping) {
            close (fd);
            continue;
        }

        c = hev_malloc0 (sizeof (SwConn));
        if (!c) {
            close (fd);
            continue;
        }
        c->server = hev_socks5_server_new (fd);
        if (!c->server) {
            close (fd);
            hev_free (c);
            continue;
        }
        hev_socks5_server_set_auth (c->server, auth);
        /* Имена — только в IPv4: работает везде (и в сетях IPv6 с CLAT),
         * а «первый адрес IPv6» без настоящей связи IPv6 ждал бы 10 с. */
        hev_socks5_set_addr_family (HEV_SOCKS5 (c->server),
                                    HEV_SOCKS5_ADDR_FAMILY_IPV4);
        c->task = hev_task_new (stack_size);
        if (!c->task) {
            hev_object_unref (HEV_OBJECT (c->server));
            hev_free (c);
            continue;
        }
        hev_list_add_tail (&conns, &c->node);
        hev_task_run (c->task, conn_entry, c);
    }

    hev_task_del_fd (self, listen_fd);
    close (listen_fd);
    listen_fd = -1;
    listener = NULL;
    /* Соединения держат свою ссылку на проверку логина. */
    hev_object_unref (HEV_OBJECT (auth));
    auth = NULL;
}

int
sw_direct_start (void)
{
    /* IPv6 с IPv4 (::ffff:127.0.0.1): сервер hev рассчитан на сокеты IPv6 —
     * иначе не привяжет UDP для UDP ASSOCIATE. */
    struct sockaddr_in6 addr;
    socklen_t len = sizeof (addr);
    int zero = 0;
    HevSocks5User *user;
    char name[17], pass[33];
    int fd;

    stopping = 0;
    memset (&conns, 0, sizeof (conns));

    if (!sw_exits_direct_wanted ())
        return 0;

    fd = socket (AF_INET6, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0)
        return -1;

    memset (&addr, 0, sizeof (addr));
    addr.sin6_family = AF_INET6;
    addr.sin6_addr.s6_addr[10] = 0xff;
    addr.sin6_addr.s6_addr[11] = 0xff;
    addr.sin6_addr.s6_addr[12] = 127;
    addr.sin6_addr.s6_addr[15] = 1;
    if (setsockopt (fd, IPPROTO_IPV6, IPV6_V6ONLY, &zero, sizeof (zero)) < 0 ||
        bind (fd, (struct sockaddr *)&addr, sizeof (addr)) < 0 ||
        listen (fd, 64) < 0 ||
        getsockname (fd, (struct sockaddr *)&addr, &len) < 0) {
        close (fd);
        return -1;
    }

    random_token (name, 16);
    random_token (pass, 32);
    auth = hev_socks5_authenticator_new ();
    user = hev_socks5_user_new (name, 16, pass, 32);
    if (!auth || !user || hev_socks5_authenticator_add (auth, user) < 0) {
        if (user)
            hev_object_unref (HEV_OBJECT (user));
        if (auth)
            hev_object_unref (HEV_OBJECT (auth));
        auth = NULL;
        close (fd);
        return -1;
    }

    listener = hev_task_new (-1);
    if (!listener) {
        hev_object_unref (HEV_OBJECT (auth));
        auth = NULL;
        close (fd);
        return -1;
    }

    listen_fd = fd;
    sw_exits_set_direct (ntohs (addr.sin6_port), name, pass);
    memset (pass, 0, sizeof (pass));
    hev_task_run (listener, listener_entry, NULL);
    return 0;
}

void
sw_direct_stop (void)
{
    HevListNode *node;

    stopping = 1;
    if (listener)
        hev_task_wakeup (listener);

    /* Как hev_socks5_session_terminate: время ожидания 0 — задача выходит. */
    for (node = hev_list_first (&conns); node; node = hev_list_node_next (node)) {
        SwConn *c = (SwConn *)node;

        hev_socks5_set_timeout (HEV_SOCKS5 (c->server), 0);
        hev_task_wakeup (c->task);
    }
}
