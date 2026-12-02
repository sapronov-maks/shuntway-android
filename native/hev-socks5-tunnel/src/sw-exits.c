/*
 ============================================================================
 Name        : sw-exits.c
 Description : shuntway: таблица выходов, правила сайтов и выбор выхода.

 Порядок выбора: правило сайта (домен или IP) → один выход на всех
 (setSingle) → приложение-владелец (вопрос в Java).

 Вопрос «чьё соединение» задаётся Android из Java (getConnectionOwnerUid).
 Сессии туннеля — лёгкие задачи на своих маленьких стеках: Java на них
 вызывать нельзя (ART проверяет стек потока). Поэтому вопрос уходит в
 отдельный обычный поток «sw-route» через пару сокетов: задача пишет
 указатель на запрос и спит, пока поток не ответит. Поток ждёт в read —
 без запросов процессор не тратит.
 ============================================================================
 */

#include <ctype.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <arpa/inet.h>
#include <netinet/in.h>

#include <hev-task.h>
#include <hev-task-io.h>
#include <hev-task-mutex.h>

#include "hev-logger.h"

#include "sw-exits.h"

typedef struct _XaRouteReq SwRouteReq;
typedef struct _XaSite SwSite;

struct _XaRouteReq
{
    int proto;
    const struct sockaddr *src;
    const struct sockaddr *dst;
    const char *host;
    int site;
    int id;
};

struct _XaSite
{
    char *domain; /* NULL — правило по IP */
    size_t dlen;
    int family;
    uint8_t net[16];
    int bits;
    int exit_id;
};

typedef struct
{
    int n;
    volatile int cur;
    /* Переходов подряд без единого ответа: >= n — не отвечает ни один. */
    volatile int down;
    /* Уход с упавшего сервера (с контрольной проверкой) включён. */
    volatile int failover;
    /* Ждём итога контрольной проверки текущего сервера. */
    volatile int suspect;
    int cands[SW_AUTO_CANDS];
} SwAuto;

/* Сайты последних неудач подряд (по выходу) и «прощённые» — неудачи к ним не
 * считаются: контрольная проверка показала, что сервер жив, виноват сайт. */
#define SW_EXCUSED 8
#define SW_EXCUSE_SEC (30 * 60)
static unsigned lastfail[SW_MAX_EXITS][SW_AUTO_FAILS];
static unsigned excused[SW_MAX_EXITS][SW_EXCUSED];
static time_t excused_at[SW_MAX_EXITS][SW_EXCUSED];

static SwSuspectFunc suspect_func;
static volatile int eco;
static int event_fds[2] = { -1, -1 };
static pthread_once_t event_once = PTHREAD_ONCE_INIT;

/* Счёт неудач и состояние «Авто» меняют и задача туннеля (итоги соединений),
 * и потоки Java (⟳, контрольная проверка): одна блокировка на всё это
 * (критика 02.12, №3). Держится на время пары сравнений — не ждёт ввода. */
static pthread_mutex_t auto_lock = PTHREAD_MUTEX_INITIALIZER;

static SwExit exits[SW_MAX_EXITS];
static volatile int fails[SW_MAX_EXITS];
static SwAuto autos[SW_MAX_AUTO];
static SwSite sites[SW_MAX_SITES];
static int n_sites;
static int single = -1;
static int direct_wanted;
static volatile int watch;
static SwRouteFunc route_func;
static SwReadyFunc ready_func;

/* fds[0] — сторона задач (неблокирующая), fds[1] — сторона потока. */
static int route_fds[2] = { -1, -1 };
static pthread_once_t route_once = PTHREAD_ONCE_INIT;
static HevTaskMutex route_mutex;
static int route_mutex_ready;

static void
exit_free (SwExit *e)
{
    free ((void *)e->srv.user);
    free ((void *)e->srv.pass);
    memset (e, 0, sizeof (*e));
}

void
sw_exits_clear (void)
{
    int i;

    for (i = 0; i < SW_MAX_EXITS; i++)
        exit_free (&exits[i]);
    for (i = 0; i < n_sites; i++)
        free (sites[i].domain);
    memset (sites, 0, sizeof (sites));
    n_sites = 0;
    single = -1;
    direct_wanted = 0;
    pthread_mutex_lock (&auto_lock);
    memset ((void *)fails, 0, sizeof (fails));
    memset ((void *)autos, 0, sizeof (autos));
    memset (lastfail, 0, sizeof (lastfail));
    memset (excused, 0, sizeof (excused));
    pthread_mutex_unlock (&auto_lock);
}

int
sw_exits_set_auto (int id, int idx, const int *ids, int n)
{
    int i;

    if (id < 0 || id >= SW_EXIT_DIRECT_ID || idx < 0 || idx >= SW_MAX_AUTO)
        return -1;
    if (n < 1 || n > SW_AUTO_CANDS)
        return -1;
    for (i = 0; i < n; i++)
        if (ids[i] < 0 || ids[i] >= SW_EXIT_DIRECT_ID ||
            exits[ids[i]].type == SW_EXIT_AUTO)
            return -1;

    exit_free (&exits[id]);
    exits[id].type = SW_EXIT_AUTO;
    exits[id].auto_idx = idx;
    pthread_mutex_lock (&auto_lock);
    autos[idx].n = n;
    autos[idx].cur = 0;
    /* Новый план: прежнее подозрение и «не отвечает ни один» — не его. */
    autos[idx].down = 0;
    autos[idx].suspect = 0;
    memcpy (autos[idx].cands, ids, n * sizeof (int));
    pthread_mutex_unlock (&auto_lock);
    return 0;
}

int
sw_exits_reorder_auto (int idx, const int *ids, int n)
{
    SwAuto *a;
    int i, j;

    if (idx < 0 || idx >= SW_MAX_AUTO)
        return -1;
    a = &autos[idx];
    pthread_mutex_lock (&auto_lock);
    if (a->n < 1 || n != a->n)
        goto fail;
    /* Только тот же набор серверов: в порядке ли, проверяется по каждому. */
    for (i = 0; i < n; i++) {
        for (j = 0; j < n && a->cands[j] != ids[i]; j++)
            ;
        if (j == n)
            goto fail;
    }
    for (i = 0; i < n; i++)
        a->cands[i] = ids[i];
    a->cur = 0;
    a->down = 0;
    a->suspect = 0;
    fails[ids[0]] = 0;
    pthread_mutex_unlock (&auto_lock);
    return 0;

fail:
    pthread_mutex_unlock (&auto_lock);
    return -1;
}

int
sw_exits_index (const SwExit *exit)
{
    if (exit < exits || exit >= exits + SW_MAX_EXITS)
        return -1;
    return exit - exits;
}

void
sw_exits_auto_failover (int idx, int on)
{
    if (idx < 0 || idx >= SW_MAX_AUTO)
        return;
    pthread_mutex_lock (&auto_lock);
    autos[idx].failover = on;
    pthread_mutex_unlock (&auto_lock);
}

static time_t
mono_sec (void)
{
    struct timespec ts;

    clock_gettime (CLOCK_MONOTONIC, &ts);
    return ts.tv_sec;
}

void
sw_exits_auto_verdict (int idx, int id, int dead)
{
    SwAuto *a;
    int i, j;

    if (idx < 0 || idx >= SW_MAX_AUTO || id < 0 || id >= SW_MAX_EXITS)
        return;
    a = &autos[idx];
    pthread_mutex_lock (&auto_lock);
    if (a->n < 1)
        goto out;
    if (dead) {
        if (a->n > 1 && a->cands[a->cur] == id) {
            if (a->down < 1000000)
                a->down++;
            a->cur = (a->cur + 1) % a->n;
            fails[a->cands[a->cur]] = 0;
            LOG_I ("auto %d: exit %d dead, next %d", idx, id, a->cands[a->cur]);
            /* Висящие на мёртвом сервере соединения — закрыть: приложения
             * переподключатся уже через следующий, а не ждут до минуты. */
            sw_tunnel_drop (id);
        }
    } else {
        /* Сервер жив: сайты последних неудач — «прощены» на 30 минут. */
        time_t now = mono_sec ();
        for (i = 0; i < SW_AUTO_FAILS; i++) {
            unsigned k = lastfail[id][i];
            int slot = 0;
            if (!k)
                continue;
            for (j = 0; j < SW_EXCUSED; j++) {
                if (excused[id][j] == k) {
                    slot = j;
                    break;
                }
                if (excused_at[id][j] < excused_at[id][slot])
                    slot = j;
            }
            excused[id][slot] = k;
            excused_at[id][slot] = now;
        }
        fails[id] = 0;
        LOG_I ("auto %d: exit %d alive, sites excused", idx, id);
    }
    a->suspect = 0;
out:
    pthread_mutex_unlock (&auto_lock);
}

int
sw_exits_auto_down (int idx)
{
    int res;

    if (idx < 0 || idx >= SW_MAX_AUTO)
        return 0;
    pthread_mutex_lock (&auto_lock);
    res = autos[idx].n > 0 && autos[idx].down >= autos[idx].n;
    pthread_mutex_unlock (&auto_lock);
    return res;
}

int
sw_exits_auto_current (int idx)
{
    int res;

    if (idx < 0 || idx >= SW_MAX_AUTO)
        return -1;
    pthread_mutex_lock (&auto_lock);
    res = autos[idx].n > 0 ? autos[idx].cands[autos[idx].cur] : -1;
    pthread_mutex_unlock (&auto_lock);
    return res;
}

int
sw_exits_set (int id, int type, const char *addr, int port, const char *user,
              const char *pass)
{
    SwExit *e;
    int late = (type & SW_EXIT_LATE) != 0;

    type &= ~SW_EXIT_LATE;
    if (id < 0 || id >= SW_EXIT_DIRECT_ID)
        return -1;
    if (type != SW_EXIT_SOCKS5 && type != SW_EXIT_SOCKS5_TCP &&
        type != SW_EXIT_HTTP && type != SW_EXIT_BLOCK)
        return -1;

    e = &exits[id];
    exit_free (e);
    e->type = type;
    if (type == SW_EXIT_BLOCK)
        return 0;

    if (!addr || !addr[0] || port <= 0 || port > 65535)
        return -1;
    strncpy (e->srv.addr, addr, sizeof (e->srv.addr) - 1);
    e->srv.port = port;
    e->late = late;

    /* Логин без пароля (или наоборот) не бывает — тогда без авторизации. */
    if (user && user[0] && pass) {
        e->srv.user = strdup (user);
        e->srv.pass = strdup (pass);
        if (!e->srv.user || !e->srv.pass) {
            exit_free (e);
            return -1;
        }
    }

    return 0;
}

void
sw_exits_set_single (int id)
{
    single = id;
}

void
sw_exits_set_direct_wanted (int on)
{
    direct_wanted = on;
}

int
sw_exits_direct_wanted (void)
{
    return direct_wanted;
}

void
sw_exits_set_direct (int port, const char *user, const char *pass)
{
    SwExit *e = &exits[SW_EXIT_DIRECT_ID];

    exit_free (e);
    e->type = SW_EXIT_SOCKS5;
    strcpy (e->srv.addr, "127.0.0.1");
    e->srv.port = port;
    e->srv.user = strdup (user);
    e->srv.pass = strdup (pass);
    if (!e->srv.user || !e->srv.pass)
        exit_free (e); /* без адреса — «напрямую» в блок, но не падение */
}

void
sw_exits_set_watch (int on)
{
    watch = on;
}

/* «a.b.c.d/n», «x::/n» или адрес без маски. */
static int
parse_net (const char *p, SwSite *s)
{
    char buf[64];
    char *slash;
    int max;

    if (strlen (p) >= sizeof (buf))
        return -1;
    strcpy (buf, p);
    slash = strchr (buf, '/');
    if (slash)
        *slash = '\0';

    if (inet_pton (AF_INET, buf, s->net) == 1) {
        s->family = AF_INET;
        max = 32;
    } else if (inet_pton (AF_INET6, buf, s->net) == 1) {
        s->family = AF_INET6;
        max = 128;
    } else {
        return -1;
    }

    s->bits = max;
    if (slash) {
        char *end;
        long b = strtol (slash + 1, &end, 10);
        if (!slash[1] || *end || b < 0 || b > max)
            return -1;
        s->bits = b;
    }
    return 0;
}

int
sw_sites_add (const char *pattern, int exit_id)
{
    SwSite *s;
    size_t i, len;

    if (!pattern || !pattern[0] || n_sites >= SW_MAX_SITES)
        return -1;
    if (exit_id != -1 && (exit_id < 0 || exit_id >= SW_MAX_EXITS))
        return -1;

    s = &sites[n_sites];
    memset (s, 0, sizeof (*s));
    s->exit_id = exit_id;

    if (parse_net (pattern, s) == 0) {
        n_sites++;
        return 0;
    }

    len = strlen (pattern);
    s->domain = malloc (len + 1);
    if (!s->domain)
        return -1;
    for (i = 0; i < len; i++)
        s->domain[i] = tolower ((unsigned char)pattern[i]);
    s->domain[len] = '\0';
    s->dlen = len;
    n_sites++;
    return 0;
}

/* host — сам домен или его поддомен (граница — точка). */
static int
domain_match (const SwSite *s, const char *host, size_t hlen)
{
    const char *tail;

    if (hlen < s->dlen)
        return 0;
    tail = host + hlen - s->dlen;
    if (strncasecmp (tail, s->domain, s->dlen) != 0)
        return 0;
    return hlen == s->dlen || tail[-1] == '.';
}

static int
net_match (const SwSite *s, const struct sockaddr *sa)
{
    const uint8_t *ip;
    int full, rest;

    if (sa->sa_family != s->family)
        return 0;
    if (sa->sa_family == AF_INET)
        ip = (const uint8_t *)&((const struct sockaddr_in *)sa)->sin_addr;
    else
        ip = (const uint8_t *)&((const struct sockaddr_in6 *)sa)->sin6_addr;

    full = s->bits / 8;
    rest = s->bits % 8;
    if (memcmp (ip, s->net, full) != 0)
        return 0;
    if (rest) {
        uint8_t mask = (uint8_t)(0xff << (8 - rest));
        if ((ip[full] & mask) != (s->net[full] & mask))
            return 0;
    }
    return 1;
}

/* Выход по правилу сайта или -2 (правила нет). Домен — только по имени,
 * IP — только для соединений без имени (подменный адрес DNS — не настоящий). */
static int
site_route (const struct sockaddr *dst, const char *host)
{
    size_t hlen = host ? strlen (host) : 0;
    const SwSite *best = NULL;
    int i;

    /* Как на ПК: из подходящих — самый длинный домен (самая узкая подсеть),
     * а не первый по списку: «mail.example.org» главнее «example.org». */
    for (i = 0; i < n_sites; i++) {
        const SwSite *s = &sites[i];

        if (s->domain) {
            if (host && domain_match (s, host, hlen) &&
                (!best || s->dlen > best->dlen))
                best = s;
        } else if (!host && net_match (s, dst) &&
                   (!best || s->bits > best->bits)) {
            best = s;
        }
    }
    return best ? best->exit_id : -2;
}

static ssize_t
full_io (int fd, void *buf, size_t len, int wr)
{
    size_t done = 0;

    while (done < len) {
        ssize_t s = wr ? write (fd, (char *)buf + done, len - done)
                       : read (fd, (char *)buf + done, len - done);
        if (s > 0) {
            done += s;
            continue;
        }
        if (s < 0 && errno == EINTR)
            continue;
        return -1;
    }
    return done;
}

static void *
route_thread (void *data)
{
    for (;;) {
        SwRouteReq *req;

        if (full_io (route_fds[1], &req, sizeof (req), 0) < 0)
            break;
        req->id = route_func ? route_func (req->proto, req->src, req->dst,
                                           req->host, req->site)
                             : -1;
        if (full_io (route_fds[1], &req, sizeof (req), 1) < 0)
            break;
    }
    return NULL;
}

static void
route_init (void)
{
    pthread_attr_t attr;
    pthread_t thread;
    int fds[2];

    if (socketpair (AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, fds) < 0)
        return;
    if (fcntl (fds[0], F_SETFL, fcntl (fds[0], F_GETFL) | O_NONBLOCK) < 0)
        goto close;

    route_fds[0] = fds[0];
    route_fds[1] = fds[1];

    pthread_attr_init (&attr);
    pthread_attr_setdetachstate (&attr, PTHREAD_CREATE_DETACHED);
    if (pthread_create (&thread, &attr, route_thread, NULL) != 0) {
        pthread_attr_destroy (&attr);
        route_fds[0] = route_fds[1] = -1;
        goto close;
    }
    pthread_attr_destroy (&attr);
    return;

close:
    close (fds[0]);
    close (fds[1]);
}

void
sw_exits_set_route_func (SwRouteFunc func)
{
    route_func = func;
    /* Поток живёт всё время процесса службы VPN; без запросов спит в read. */
    pthread_once (&route_once, route_init);
}

void
sw_exits_set_ready_func (SwReadyFunc func)
{
    ready_func = func;
}

void
sw_exits_ready (int ok)
{
    if (ready_func)
        ready_func (ok);
}

/* Из задачи сессии: спросить поток и ждать ответа, не блокируя туннель. */
static int
route_ask (int proto, const struct sockaddr *src, const struct sockaddr *dst,
           const char *host, int site)
{
    HevTask *task = hev_task_self ();
    SwRouteReq req = { proto, src, dst, host, site, -1 };
    SwRouteReq *ptr = &req;
    size_t done;
    int fd = route_fds[0];

    if (fd < 0)
        return site >= -1 ? site : -1;

    if (!route_mutex_ready) {
        hev_task_mutex_init (&route_mutex);
        route_mutex_ready = 1;
    }

    /* По одному запросу: ответ на сокете — ровно этой задаче. */
    hev_task_mutex_lock (&route_mutex);
    /* Только POLLIN: сокет пуст и пишется сразу (запрос — 8 байт, по одному),
     * а POLLOUT будил бы задачу зря на каждом вопросе. */
    if (hev_task_add_fd (task, fd, POLLIN) < 0) {
        hev_task_mutex_unlock (&route_mutex);
        return -1;
    }

    /*
     * Ответа ждём без срока: поток отвечает всегда (Java-код короткий), а
     * бросить ожидание нельзя — поток запишет в req на стеке этой задачи.
     */
    for (done = 0; done < sizeof (ptr);) {
        ssize_t s = write (fd, (char *)&ptr + done, sizeof (ptr) - done);
        if (s > 0)
            done += s;
        else if (s < 0 && errno == EAGAIN)
            hev_task_sleep (1); /* не бывает: сокет пуст; без POLLOUT — короткий сон */
        else if (!(s < 0 && errno == EINTR))
            goto broken;
    }
    for (done = 0; done < sizeof (ptr);) {
        ssize_t s = read (fd, (char *)&ptr + done, sizeof (ptr) - done);
        if (s > 0)
            done += s;
        else if (s < 0 && errno == EAGAIN)
            hev_task_yield (HEV_TASK_WAITIO);
        else if (!(s < 0 && errno == EINTR))
            goto broken;
    }

    hev_task_del_fd (task, fd);
    hev_task_mutex_unlock (&route_mutex);
    return req.id;

broken:
    /* Сокет сломан — потока больше нет, дальше всё в блок. */
    LOG_E ("sw route channel broken");
    hev_task_del_fd (task, fd);
    route_fds[0] = -1;
    hev_task_mutex_unlock (&route_mutex);
    return -1;
}

void
sw_exits_set_eco (int on)
{
    pthread_mutex_lock (&auto_lock);
    eco = on;
    if (on) {
        /* Прежний счёт ни к чему: при экономии он не ведётся. */
        memset ((void *)fails, 0, sizeof (fails));
        memset (lastfail, 0, sizeof (lastfail));
    }
    pthread_mutex_unlock (&auto_lock);
}

unsigned
sw_exits_key (const struct sockaddr *dst, const char *host)
{
    const unsigned char *p;
    unsigned h = 2166136261u;
    size_t n;

    if (eco)
        return 0;
    if (host && host[0]) {
        p = (const unsigned char *)host;
        n = strlen (host);
    } else if (dst && dst->sa_family == AF_INET6) {
        p = (const unsigned char *)&((const struct sockaddr_in6 *)dst)->sin6_addr;
        n = 16;
    } else if (dst && dst->sa_family == AF_INET) {
        p = (const unsigned char *)&((const struct sockaddr_in *)dst)->sin_addr;
        n = 4;
    } else {
        return 0;
    }
    while (n--)
        h = (h ^ *p++) * 16777619u;
    return h ? h : 1;
}

static int
is_excused (int id, unsigned key)
{
    time_t now;
    int j;

    if (!key)
        return 0;
    now = mono_sec ();
    for (j = 0; j < SW_EXCUSED; j++)
        if (excused[id][j] == key) {
            if (now - excused_at[id][j] < SW_EXCUSE_SEC)
                return 1;
            excused[id][j] = 0;
        }
    return 0;
}

static void
suspect_send (int idx, int id)
{
    int msg[2] = { idx, id };

    /* Неблокирующая запись из задачи туннеля; канал полон — пропустить
     * (подозрение снимется, следующая неудача пошлёт снова). */
    if (event_fds[0] < 0 || write (event_fds[0], msg, sizeof (msg)) != sizeof (msg))
        autos[idx].suspect = 0;
}

void
sw_exits_report (const SwExit *exit, int ok, unsigned key)
{
    int id = exit - exits;
    int i;

    if (eco || id < 0 || id >= SW_MAX_EXITS)
        return;
    pthread_mutex_lock (&auto_lock);
    if (eco)
        goto out;
    if (ok) {
        fails[id] = 0;
        for (i = 0; i < SW_MAX_AUTO; i++)
            if (autos[i].n > 0 && autos[i].cands[autos[i].cur] == id)
                autos[i].down = 0;
        goto out;
    }
    /* Сайт, про который уже знаем, что сервер ни при чём, — не в счёт. */
    if (is_excused (id, key))
        goto out;
    if (fails[id] < 1000000) {
        lastfail[id][fails[id] % SW_AUTO_FAILS] = key;
        fails[id]++;
    }

    /* «Авто»: текущий сервер не ответил трижды подряд —
     * подозрение; переход — только если контрольная проверка не прошла.
     * Уход выключен — сервер не меняется сам. */
    if (fails[id] >= SW_AUTO_FAILS) {
        for (i = 0; i < SW_MAX_AUTO; i++) {
            SwAuto *a = &autos[i];
            if (a->n > 1 && a->failover && !a->suspect &&
                a->cands[a->cur] == id && suspect_func) {
                a->suspect = 1;
                suspect_send (i, id);
            }
        }
    }
out:
    pthread_mutex_unlock (&auto_lock);
}

static void *
event_thread (void *data)
{
    int msg[2];

    /* Без подозрений спит в read — процессор не тратит. */
    while (full_io (event_fds[1], msg, sizeof (msg), 0) == sizeof (msg))
        if (suspect_func)
            suspect_func (msg[0], msg[1]);
    return NULL;
}

static void
event_init (void)
{
    pthread_attr_t attr;
    pthread_t thread;
    int fds[2];

    if (socketpair (AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0, fds) < 0)
        return;
    if (fcntl (fds[0], F_SETFL, fcntl (fds[0], F_GETFL) | O_NONBLOCK) < 0)
        goto close;
    event_fds[0] = fds[0];
    event_fds[1] = fds[1];
    pthread_attr_init (&attr);
    pthread_attr_setdetachstate (&attr, PTHREAD_CREATE_DETACHED);
    if (pthread_create (&thread, &attr, event_thread, NULL) != 0) {
        pthread_attr_destroy (&attr);
        event_fds[0] = event_fds[1] = -1;
        goto close;
    }
    pthread_attr_destroy (&attr);
    return;

close:
    close (fds[0]);
    close (fds[1]);
}

void
sw_exits_set_suspect_func (SwSuspectFunc func)
{
    suspect_func = func;
    pthread_once (&event_once, event_init);
}

void
sw_exits_fails (int *out, int n)
{
    int i;

    pthread_mutex_lock (&auto_lock);
    for (i = 0; i < n && i < SW_MAX_EXITS; i++)
        out[i] = fails[i];
    pthread_mutex_unlock (&auto_lock);
}

const SwExit *
sw_exits_route (int proto, const struct sockaddr *src,
                const struct sockaddr *dst, const char *host)
{
    int site, id;
    SwExit *e;

    /* Служебный адрес DNS туннеля: кроме UDP 53 (его отвечает сам туннель) —
     * сразу отказ. Иначе «Частный DNS» Android (TCP 853) ждёт по 10 с. */
    if (dst->sa_family == AF_INET &&
        ((const struct sockaddr_in *)dst)->sin_addr.s_addr ==
            (in_addr_t)hev_config_get_mapdns_address ())
        return NULL;

    site = n_sites ? site_route (dst, host) : -2;

    if (watch)
        id = route_ask (proto, src, dst, host, site);
    else if (site != -2)
        id = site;
    else if (single >= 0)
        id = single;
    else if (single == SW_SINGLE_BLOCK)
        return NULL;
    else
        id = route_ask (proto, src, dst, host, site);

    if (id < 0 || id >= SW_MAX_EXITS)
        return NULL;

    e = &exits[id];
    /* «Авто» — в текущего кандидата группы. */
    if (e->type == SW_EXIT_AUTO) {
        SwAuto *a = &autos[e->auto_idx];
        int cur = -1;
        pthread_mutex_lock (&auto_lock);
        if (a->n > 0)
            cur = a->cands[a->cur];
        pthread_mutex_unlock (&auto_lock);
        if (cur < 0)
            return NULL;
        e = &exits[cur];
    }
    if (e->type == SW_EXIT_BLOCK || !e->srv.addr[0])
        return NULL;

    return e;
}
