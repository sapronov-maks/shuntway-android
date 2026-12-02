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
/* «Авто»: до 8 групп, в каждой до 16 серверов-кандидатов (лучшие по последней проверке). */
#define SW_MAX_AUTO 8
#define SW_AUTO_CANDS 16
/* Сколько неудачных подключений подряд — и «Авто» переходит на следующий сервер. */
#define SW_AUTO_FAILS 3

typedef enum
{
    SW_EXIT_BLOCK = 0,
    SW_EXIT_SOCKS5 = 1,
    SW_EXIT_HTTP = 2,
    /* SOCKS5 только для TCP: UDP через него не пускается (блок), если
     * провайдер режет UDP к прокси — приложения сразу уходят на TCP. */
    SW_EXIT_SOCKS5_TCP = 3,
    /* «Авто — лучший из группы»: строка таблицы — указатель на группу кандидатов
     * (sw_exits_set_auto); соединение идёт в текущего кандидата, а при
     * SW_AUTO_FAILS неудачах подряд текущим становится следующий — без проверок
     * в фоне и лишнего трафика. */
    SW_EXIT_AUTO = 4,
} SwExitType;

/* Флаг к типу в sw_exits_set: выход — локальный вход Xray. Он отвечает на
 * рукопожатие сразу, поэтому «отвечает ли» — по первым байтам сервера. */
#define SW_EXIT_LATE 0x100

typedef struct _XaExit SwExit;

struct _XaExit
{
    SwExitType type;
    /* Для SW_EXIT_AUTO — номер группы «Авто». */
    int auto_idx;
    /* Вход Xray (SW_EXIT_LATE). */
    int late;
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

/* «Авто»: строка id таблицы — группа idx с кандидатами ids[0..n) (номера строк
 * таблицы, по порядку: лучший первым). */
int sw_exits_set_auto (int id, int idx, const int *ids, int n);

/* «Авто» на ходу: новый порядок того же набора кандидатов (лучший первым),
 * текущим становится первый. Другой набор — -1 (нужен новый туннель). */
int sw_exits_reorder_auto (int idx, const int *ids, int n);

/* 1 — в группе «Авто» не ответил ни один сервер (перебраны все подряд). */
int sw_exits_auto_down (int idx);

/* Текущий кандидат группы «Авто» (номер строки таблицы) или -1. */
int sw_exits_auto_current (int idx);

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

/* Запуск туннеля: ok=1 — работает, 0 — не поднялся (зовёт поток туннеля). */
typedef void (*SwReadyFunc) (int ok);
void sw_exits_set_ready_func (SwReadyFunc func);
void sw_exits_ready (int ok);

/* Итог подключения к выходу: ok=1 — ответил, 0 — нет. Подряд идущие неудачи
 * (сбрасываются успехом) окно показывает как «прокси не отвечает». */
/* Итог соединения через выход; key — сайт ([sw_exits_key], 0 — не знаем). */
void sw_exits_report (const SwExit *exit, int ok, unsigned key);
/* Ключ сайта для [sw_exits_report]: имя (если знаем) или адрес, без порта. */
unsigned sw_exits_key (const struct sockaddr *dst, const char *host);

/*
 * «Авто»: три неудачи подряд у текущего сервера — не переход
 * сразу, а подозрение. Поток «sw-event» зовёт func (группа, строка выхода);
 * служба делает контрольную проверку сервера и отвечает [sw_exits_auto_verdict].
 */
typedef void (*SwSuspectFunc) (int idx, int id);
/* Экономия батареи: неудачи не считаются вовсе (и метки сайтов), только пересылка. */
void sw_exits_set_eco (int on);
void sw_exits_set_suspect_func (SwSuspectFunc func);
/* Уход с упавшего сервера (с контрольной проверкой) — вкл/выкл. */
void sw_exits_auto_failover (int idx, int on);
/* Итог контрольной проверки: dead — сервер мёртв (дальше по списку), иначе
 * виноваты сайты: их неудачи на этом сервере не считаются 30 минут. */
void sw_exits_auto_verdict (int idx, int id, int dead);
void sw_exits_fails (int *out, int n);

/* setSingle: все соединения без правила сайта — в блок (все выбранные
 * приложения в «Блок»): Java о каждом не спрашиваем. */
#define SW_SINGLE_BLOCK (-3)

/* Номер строки таблицы выходов (0..SW_MAX_EXITS-1) или -1. */
int sw_exits_index (const SwExit *exit);
/* Закрыть соединения: id ≥ 0 — через этот выход (у «Авто» — сервер), -1 — все
 * (смена сети). Из любого потока (hev-socks5-tunnel.c). */
void sw_tunnel_drop (int id);
/* Потолок ожидания первого ответа через Xray (после 10 с — неудача, но ждём). */
#define SW_LATE_CEIL_MS 60000

/* Выход для новой сессии или NULL (блок). host — имя сайта или NULL. */
const SwExit *sw_exits_route (int proto, const struct sockaddr *src,
                              const struct sockaddr *dst, const char *host);

#endif /* __SW_EXITS_H__ */
