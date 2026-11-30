/*
 ============================================================================
 Name        : sw-exits.h
 Description : shuntway: таблица выходов, правила сайтов и выбор выхода
               для сессии. Выход — SOCKS5 (в т.ч. локальный вход Xray для
               VLESS и т.п.), HTTP (CONNECT, только TCP), «напрямую»
               (встроенный сервер, sw-direct.c) или блок.
 ============================================================================
 */

#ifndef __SW_EXITS_H__
#define __SW_EXITS_H__

#include <sys/socket.h>

#include "hev-config.h"

#define SW_MAX_EXITS 64
/* Последняя строка таблицы — «напрямую» (адрес задаёт sw-direct.c). */
#define SW_EXIT_DIRECT_ID (SW_MAX_EXITS - 1)
#define SW_MAX_SITES 4096

typedef enum
{
    SW_EXIT_BLOCK = 0,
    SW_EXIT_SOCKS5 = 1,
    SW_EXIT_HTTP = 2,
    /* SOCKS5 только для TCP: UDP через него не пускается (блок), если
     * провайдер режет UDP к прокси — приложения сразу уходят на TCP. */
    SW_EXIT_SOCKS5_TCP = 3,
} SwExitType;

typedef struct _XaExit SwExit;

struct _XaExit
{
    SwExitType type;
    /* Адрес, порт, логин, пароль выхода; остальные поля — как в общем конфиге. */
    HevConfigServer srv;
};

/*
 * Вопрос в Java: proto — IPPROTO_TCP / IPPROTO_UDP; src — адрес приложения,
 * dst — куда оно подключается (как в таблице соединений Android); host — имя
 * сайта или NULL; site — выход по правилу сайта (-2 — правила нет).
 * Возвращает номер выхода или -1 (блок).
 */
typedef int (*SwRouteFunc) (int proto, const struct sockaddr *src,
                            const struct sockaddr *dst, const char *host,
                            int site);

/*
 * Таблица меняется только при остановленном туннеле (так делает служба VPN),
 * поэтому без блокировок.
 */
void sw_exits_clear (void);
int sw_exits_set (int id, int type, const char *addr, int port,
                  const char *user, const char *pass);

/* Все приложения в VPN идут в один выход — спрашивать Android не нужно. */
void sw_exits_set_single (int id);

/* Нужен ли выход «напрямую» (поднимать встроенный сервер). */
void sw_exits_set_direct_wanted (int on);
int sw_exits_direct_wanted (void);
void sw_exits_set_direct (int port, const char *user, const char *pass);

/* Правило сайта: домен (с поддоменами) или IP / подсеть «a.b.c.d/n», «x::/n». */
int sw_sites_add (const char *pattern, int exit_id);

/* Экран «Соединения» открыт: каждую сессию показать Java (через route). */
void sw_exits_set_watch (int on);

void sw_exits_set_route_func (SwRouteFunc func);

/* Итог подключения к выходу: ok=1 — ответил, 0 — нет. Подряд идущие неудачи
 * (сбрасываются успехом) окно показывает как «прокси не отвечает». */
void sw_exits_report (const SwExit *exit, int ok);
void sw_exits_fails (int *out, int n);

/* Выход для новой сессии или NULL (блок). host — имя сайта или NULL. */
const SwExit *sw_exits_route (int proto, const struct sockaddr *src,
                              const struct sockaddr *dst, const char *host);

#endif /* __SW_EXITS_H__ */
