/*
 ============================================================================
 Name        : hev-socks5-session.h
 Author      : hev <r@hev.cc>
 Copyright   : Copyright (c) 2017 - 2023 hev
 Description : Socks5 Session
 ============================================================================
 */

#ifndef __HEV_SOCKS5_SESSION_H__
#define __HEV_SOCKS5_SESSION_H__

#include <sys/socket.h>

#include <hev-task.h>

#include "hev-list.h"

#define HEV_SOCKS5_SESSION(p) ((HevSocks5Session *)p)
#define HEV_SOCKS5_SESSION_IFACE(p) ((HevSocks5SessionIface *)p)
#define HEV_SOCKS5_SESSION_TYPE (hev_socks5_session_iface ())

typedef void HevSocks5Session;
typedef struct _HevSocks5SessionData HevSocks5SessionData;
typedef struct _HevSocks5SessionIface HevSocks5SessionIface;

struct _HevSocks5SessionData
{
    HevListNode node;
    HevTask *task;
    HevSocks5Session *self;

    /* shuntway: кто открыл (адрес приложения) и куда — для выбора выхода. */
    struct sockaddr_storage sw_src;
    struct sockaddr_storage sw_dst;
    int sw_proto;
    /* Имя сайта (из подменного DNS) или пусто — соединение по IP. */
    char sw_host[256];
    /* Выход через Xray, ждущий первого ответа сервера (см. session_run), и
     * отправило ли приложение что-нибудь. */
    const struct _XaExit *sw_late;
    int sw_up;
    /* Приложение закрыло свою сторону до ответа — итог неясен, без отчёта. */
    int sw_up_eof;
    /* UDP в блок: пакеты потока отбрасываются, сессия живёт до тишины. */
    int sw_drop;
    /* Выход сессии (строка таблицы; у «Авто» — сервер-кандидат): по нему
     * служба закрывает соединения мёртвого сервера (sw_tunnel_drop). */
    const struct _XaExit *sw_exit;
    /* Ключ сайта для счёта неудач и «через Xray молчит дольше 10 с»: неудача
     * уже засчитана, соединение ждёт до потолка. */
    unsigned sw_key;
    int sw_slow;
};

struct _HevSocks5SessionIface
{
    void (*splicer) (HevSocks5Session *self);
    HevTask *(*get_task) (HevSocks5Session *self);
    void (*set_task) (HevSocks5Session *self, HevTask *task);
    HevListNode *(*get_node) (HevSocks5Session *self);
};

void *hev_socks5_session_iface (void);

void hev_socks5_session_run (HevSocks5Session *self);
void hev_socks5_session_terminate (HevSocks5Session *self);
int hev_socks5_session_idle_wait (HevSocks5Session *self, int released);

/* shuntway: срок ожидания первого ответа через Xray вышел — засчитать неудачу
 * (для «Авто») и ждать дальше до потолка; 0 — не тот случай, сессия кончается. */
int sw_session_late_slow (HevSocks5Session *self);

void hev_socks5_session_set_task (HevSocks5Session *self, HevTask *task);
HevListNode *hev_socks5_session_get_node (HevSocks5Session *self);

int hev_socks5_session_bind (HevSocks5 *self, int fd,
                             const struct sockaddr *dest);

/* shuntway: запомнить адреса сессии (из lwIP) для выбора выхода. */
void sw_session_set_addrs (HevSocks5SessionData *data, int proto,
                           const void *src_ip, unsigned short src_port,
                           const void *dst_ip, unsigned short dst_port);

#endif /* __HEV_SOCKS5_SESSION_H__ */
