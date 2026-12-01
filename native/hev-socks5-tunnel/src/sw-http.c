/*
 ============================================================================
 Name        : sw-http.c
 Description : shuntway: подключение через HTTP-прокси (CONNECT).
 ============================================================================
 */

#include <ctype.h>
#include <errno.h>
#include <stdio.h>
#include <string.h>
#include <arpa/inet.h>
#include <sys/socket.h>

#include <hev-task.h>
#include <hev-task-io.h>
#include <hev-task-io-socket.h>
#include <hev-socks5-misc.h>

#include "hev-logger.h"

#include "sw-http.h"

/* Ответ прокси на CONNECT короткий; больше — что-то не то. */
#define SW_HTTP_HDR_MAX 4096

static const char b64[] =
    "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";

static int
base64 (const unsigned char *in, size_t len, char *out, size_t cap)
{
    size_t i, o = 0;

    if ((len + 2) / 3 * 4 + 1 > cap)
        return -1;

    for (i = 0; i + 2 < len; i += 3) {
        out[o++] = b64[in[i] >> 2];
        out[o++] = b64[((in[i] & 3) << 4) | (in[i + 1] >> 4)];
        out[o++] = b64[((in[i + 1] & 15) << 2) | (in[i + 2] >> 6)];
        out[o++] = b64[in[i + 2] & 63];
    }
    if (i < len) {
        out[o++] = b64[in[i] >> 2];
        if (i + 1 < len) {
            out[o++] = b64[((in[i] & 3) << 4) | (in[i + 1] >> 4)];
            out[o++] = b64[(in[i + 1] & 15) << 2];
        } else {
            out[o++] = b64[(in[i] & 3) << 4];
            out[o++] = '=';
        }
        out[o++] = '=';
    }
    out[o] = '\0';
    return 0;
}

/* «хост:порт» для CONNECT; IPv6 — в квадратных скобках. */
static int
target (const HevSocks5Addr *addr, char *out, size_t cap)
{
    char ip[INET6_ADDRSTRLEN];
    unsigned int port;
    int n;

    switch (addr->atype) {
    case HEV_SOCKS5_ADDR_TYPE_IPV4:
        inet_ntop (AF_INET, addr->ipv4.addr, ip, sizeof (ip));
        n = snprintf (out, cap, "%s:%u", ip, ntohs (addr->ipv4.port));
        break;
    case HEV_SOCKS5_ADDR_TYPE_IPV6:
        inet_ntop (AF_INET6, addr->ipv6.addr, ip, sizeof (ip));
        n = snprintf (out, cap, "[%s]:%u", ip, ntohs (addr->ipv6.port));
        break;
    case HEV_SOCKS5_ADDR_TYPE_NAME: {
        const uint8_t *p = addr->domain.addr + addr->domain.len;
        int i;
        /* Имя попадает в строку запроса: только буквы, цифры, «.-_» — перевод
         * строки в имени (запрос DNS от любого приложения) не допишет заголовок. */
        for (i = 0; i < addr->domain.len; i++) {
            uint8_t c = addr->domain.addr[i];
            if (!(isalnum (c) || c == '.' || c == '-' || c == '_'))
                return -1;
        }
        port = (p[0] << 8) | p[1];
        n = snprintf (out, cap, "%.*s:%u", addr->domain.len,
                      (const char *)addr->domain.addr, port);
        break;
    }
    default:
        return -1;
    }

    return (n > 0 && (size_t)n < cap) ? 0 : -1;
}

/*
 * Читает заголовок ответа целиком, но не дальше: данные сайта, пришедшие тем
 * же пакетом, остаются в сокете (смотрим через MSG_PEEK, забираем ровно
 * заголовок).
 */
static int
read_header (HevSocks5 *s5, char *buf, size_t cap)
{
    int fd = s5->fd;

    for (;;) {
        ssize_t n = recv (fd, buf, cap - 1, MSG_PEEK | MSG_DONTWAIT);
        if (n > 0) {
            char *end;

            buf[n] = '\0';
            end = memmem (buf, n, "\r\n\r\n", 4);
            if (end) {
                size_t hlen = end - buf + 4;
                ssize_t r = hev_task_io_socket_recv (
                    fd, buf, hlen, MSG_WAITALL, hev_socks5_task_io_yielder,
                    s5);
                if (r != (ssize_t)hlen)
                    return -1;
                buf[hlen] = '\0';
                return 0;
            }
            if ((size_t)n >= cap - 1)
                return -1;
        } else if (n == 0) {
            return -1;
        } else if (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR) {
            return -1;
        }

        /* Ждём новых данных (или выходит время — тогда < 0). */
        if (hev_socks5_task_io_yielder (HEV_TASK_WAITIO, s5) < 0)
            return -1;
    }
}

int
sw_http_connect (HevSocks5 *s5, const HevSocks5Addr *addr, const char *user,
                 const char *pass)
{
    char host[300];
    char req[1024];
    char hdr[SW_HTTP_HDR_MAX];
    int n, code;
    ssize_t s;

    if (target (addr, host, sizeof (host)) < 0)
        return -1;

    if (user && pass) {
        char cred[512];
        char enc[700];

        n = snprintf (cred, sizeof (cred), "%s:%s", user, pass);
        if (n <= 0 || (size_t)n >= sizeof (cred))
            return -1;
        if (base64 ((const unsigned char *)cred, n, enc, sizeof (enc)) < 0)
            return -1;
        n = snprintf (req, sizeof (req),
                      "CONNECT %s HTTP/1.1\r\nHost: %s\r\n"
                      "Proxy-Authorization: Basic %s\r\n\r\n",
                      host, host, enc);
        memset (cred, 0, sizeof (cred));
    } else {
        n = snprintf (req, sizeof (req), "CONNECT %s HTTP/1.1\r\nHost: %s\r\n\r\n",
                      host, host);
    }
    if (n <= 0 || (size_t)n >= sizeof (req))
        return -1;

    s = hev_task_io_socket_send (s5->fd, req, n, MSG_NOSIGNAL,
                                 hev_socks5_task_io_yielder, s5);
    memset (req, 0, sizeof (req));
    if (s != n)
        return -1;

    if (read_header (s5, hdr, sizeof (hdr)) < 0) {
        LOG_I ("%p http connect: no response", s5);
        return -1;
    }

    if (sscanf (hdr, "HTTP/%*d.%*d %d", &code) != 1 || code < 200 ||
        code > 299) {
        LOG_I ("%p http connect: refused", s5);
        return -1;
    }

    return 0;
}
