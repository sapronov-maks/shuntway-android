# native — пересылка на C

`hev-socks5-tunnel/` — копия [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) (MIT) с
доработками Shuntway. Взято 29.11.2026:

| Что | Коммит |
|---|---|
| hev-socks5-tunnel | `5d7cbaaec87b63e55e2d8d85d029c26fa6776c35` |
| src/core (hev-socks5-core) | `d922f2a2f988d88463e6fd7203f73e8c506f9b01` |
| third-part/hev-task-system | `ded55c412b3951bc7decb5cb3b9135701e762998` (5.12.0) |
| third-part/lwip | `8115cd6150ab32500db3d4d8bd8ad7ec6648534c` (2.2.1.12) |
| third-part/yaml | `0c82efd10dc67b9e7f159d2c7f5d1dc3c1b5bc11` (0.2.5.4) |

Убрано: `android/` (пример на Java), `docker/`, wintun (Windows), `.git*`.

## Доработки (всё помечено «shuntway» в комментариях)

- `src/sw-exits.c/.h` — таблица выходов (SOCKS5 / SOCKS5 без UDP — `SW_EXIT_SOCKS5_TCP` / HTTP / блок /
  «Авто» — `SW_EXIT_AUTO`; строка 63 — «напрямую»). «Авто»: строка-указатель на группу до 16 кандидатов
  (`sw_exits_set_auto`); соединение — в текущего, при `SW_AUTO_FAILS` (3) неудачах подряд текущим становится
  следующий (`sw_exits_report`); текущий — `sw_exits_auto_current`. Правила сайтов
  (домен с поддоменами, IP/подсеть), выбор выхода: правило сайта → один выход на всех (`setSingle`) → вопрос
  «чьё соединение» в Java. Вопрос — в отдельном потоке `sw-route` (Java нельзя звать со стеков задач hev).
  Счётчик неудач подряд по выходу (экран «прокси не отвечает»). Флаг наблюдения (экран «Соединения»).
  Соединения на служебный адрес DNS туннеля (кроме UDP 53) — сразу отказ («Частный DNS» не ждёт 10 с).
- `src/sw-direct.c/.h` — выход «напрямую» внутри туннеля (нужен при правилах сайтов): встроенный SOCKS5-сервер
  hev на `[::ffff:127.0.0.1]:случайный` со случайными логином/паролем; имена — только IPv4.
  Сокет — IPv6 с IPv4: сервер hev рассчитан на IPv6 (иначе не привязывает UDP).
- `src/sw-http.c/.h` — HTTP CONNECT с Basic-авторизацией (в hev был только SOCKS5).
- `src/hev-socks5-session.c` — `hev_socks5_session_run`: выход по сессии вместо одного сервера из конфига;
  HTTP — CONNECT вместо рукопожатия SOCKS5; UDP через HTTP и через SOCKS5 без UDP — блок; итог подключения — в
  счётчик неудач (по нему и «Авто»).
- `src/hev-socks5-session.h`, `-tcp.c`, `-udp.c` — сессия помнит адрес приложения, цель и имя сайта (mapdns).
- `src/hev-socks5-tunnel.c` — запуск/остановка «напрямую» вместе с туннелем.
- `src/hev-jni.c` — класс `io.github.sapronov_maks.shuntway.Native`: таблица выходов и правил (`setExit`,
  `setAuto`, `autoCurrent`, `addSite`, `setSingle`, `setDirect`, `fails`), вызов `Native.route`, конфиг строкой.
- Версия для сборки — `REV_ID` в `app/build.gradle.kts` (иначе build.mk спрашивает git).

Обновить hev: взять новую версию в отдельную папку, перенести доработки по этому списку, сверить.

## Xray (VLESS и т.п.)

Не в git (60 МБ): `app/libs/libv2ray.aar` — [2dust/AndroidLibXrayLite](https://github.com/2dust/AndroidLibXrayLite)
v26.11.26 (Xray-core 26.11.9). Скачать:
`gh release download v26.11.26 -R 2dust/AndroidLibXrayLite -p libv2ray.aar -p libv2ray-sources.jar -D app/libs`.
Запуск без своего перехвата (`startLoop(config, 0)`), входы SOCKS5 на 127.0.0.1 с логином — `app/.../Core.kt`.

## Грабли (29.11)

- Правки C через Python-heredoc: `'\\0'` иногда превращался в настоящий нулевой байт — компилятор предупреждает
  «null character preserved». Проверка: поиск байта 0 в `src/*.c`.
- `SO_PEERCRED` у TCP не работает (только Unix-сокеты) — поэтому «напрямую» защищён логином/паролем.
