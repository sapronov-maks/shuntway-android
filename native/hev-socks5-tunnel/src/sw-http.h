/*
 ============================================================================
 Name        : sw-http.h
 Description : shuntway: подключение через HTTP-прокси (CONNECT).
 ============================================================================
 */

#ifndef __SW_HTTP_H__
#define __SW_HTTP_H__

#include <hev-socks5.h>
#include <hev-socks5-proto.h>

/*
 * На уже открытом соединении с прокси (HEV_SOCKS5 (s5)->fd) просит туннель
 * к addr; user/pass — Basic-авторизация (NULL — без неё).
 * 0 — прокси ответил 2xx, дальше по соединению идут данные как есть.
 */
int sw_http_connect (HevSocks5 *s5, const HevSocks5Addr *addr,
                     const char *user, const char *pass);

#endif /* __SW_HTTP_H__ */
