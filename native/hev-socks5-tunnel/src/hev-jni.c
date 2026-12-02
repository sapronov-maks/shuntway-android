/*
 ============================================================================
 Name        : hev-jni.c
 Author      : hev <r@hev.cc>
 Copyright   : Copyright (c) 2019 - 2023 hev
 Description : Jave Native Interface
               shuntway: класс io.github.sapronov_maks.shuntway.Native; таблица выходов и вопрос
               «куда?» для каждой новой сессии (Native.route).
 ============================================================================
 */

#ifdef ANDROID

#include <jni.h>
#include <pthread.h>
#include <stdatomic.h>

#include <stdio.h>
#include <stdlib.h>
#include <signal.h>
#include <string.h>
#include <time.h>
#include <netinet/in.h>

#include "hev-main.h"
#include "sw-exits.h"

#include "hev-jni.h"

/* clang-format off */
#ifndef PKGNAME
#define PKGNAME io/github/sapronov_maks/shuntway
#endif
#ifndef CLSNAME
#define CLSNAME Native
#endif
/* clang-format on */

#define STR(s) STR_ARG (s)
#define STR_ARG(c) #c
#define N_ELEMENTS(arr) (sizeof (arr) / sizeof ((arr)[0]))

typedef struct _ThreadData ThreadData;

struct _ThreadData
{
    char *config;
    int fd;
};

static atomic_int is_running;
static int thread_joinable;
static JavaVM *java_vm;
static pthread_t work_thread;
static pthread_mutex_t mutex;
static pthread_key_t current_jni_env;
static jclass native_class;
static jmethodID route_method;
static jmethodID suspect_method;

static jboolean native_start (JNIEnv *env, jclass klass, jstring config,
                              jint fd);
static jboolean native_stop (JNIEnv *env, jclass klass);
static jboolean native_is_running (JNIEnv *env, jclass klass);
static jlongArray native_get_stats (JNIEnv *env, jclass klass);
static void native_clear_exits (JNIEnv *env, jclass klass);
static jboolean native_set_exit (JNIEnv *env, jclass klass, jint id, jint type,
                                 jstring addr, jint port, jstring user,
                                 jstring pass);
static void native_set_single (JNIEnv *env, jclass klass, jint id);
static void native_set_direct (JNIEnv *env, jclass klass, jboolean on);
static jboolean native_add_site (JNIEnv *env, jclass klass, jstring pattern,
                                 jint id);
static void native_set_watch (JNIEnv *env, jclass klass, jboolean on);
static jintArray native_fails (JNIEnv *env, jclass klass);
static jboolean native_set_auto (JNIEnv *env, jclass klass, jint id, jint idx,
                                 jintArray ids);
static jint native_auto_current (JNIEnv *env, jclass klass, jint idx);
static jboolean native_reorder_auto (JNIEnv *env, jclass klass, jint idx,
                                     jintArray ids);
static jboolean native_auto_down (JNIEnv *env, jclass klass, jint idx);
static void native_auto_failover (JNIEnv *env, jclass klass, jint idx,
                                  jboolean on);
static void native_set_eco (JNIEnv *env, jclass klass, jboolean on);
static void native_auto_verdict (JNIEnv *env, jclass klass, jint idx, jint id,
                                 jboolean dead);
static void ready_cb (int ok);

static JNINativeMethod native_methods[] = {
    { "start", "(Ljava/lang/String;I)Z", (void *)native_start },
    { "stop", "()Z", (void *)native_stop },
    { "isRunning", "()Z", (void *)native_is_running },
    { "stats", "()[J", (void *)native_get_stats },
    { "clearExits", "()V", (void *)native_clear_exits },
    { "setExit",
      "(IILjava/lang/String;ILjava/lang/String;Ljava/lang/String;)Z",
      (void *)native_set_exit },
    { "setSingle", "(I)V", (void *)native_set_single },
    { "setDirect", "(Z)V", (void *)native_set_direct },
    { "addSite", "(Ljava/lang/String;I)Z", (void *)native_add_site },
    { "setWatch", "(Z)V", (void *)native_set_watch },
    { "fails", "()[I", (void *)native_fails },
    { "setAuto", "(II[I)Z", (void *)native_set_auto },
    { "autoCurrent", "(I)I", (void *)native_auto_current },
    { "reorderAuto", "(I[I)Z", (void *)native_reorder_auto },
    { "autoDown", "(I)Z", (void *)native_auto_down },
    { "autoFailover", "(IZ)V", (void *)native_auto_failover },
    { "autoVerdict", "(IIZ)V", (void *)native_auto_verdict },
    { "setEco", "(Z)V", (void *)native_set_eco },
};

static void
detach_current_thread (void *env)
{
    (*java_vm)->DetachCurrentThread (java_vm);
}

static JNIEnv *
thread_env (void)
{
    JNIEnv *env = NULL;
    jint res;

    res = (*java_vm)->GetEnv (java_vm, (void **)&env, JNI_VERSION_1_6);
    if (res == JNI_OK)
        return env;

    if ((*java_vm)->AttachCurrentThread (java_vm, &env, NULL) != JNI_OK)
        return NULL;
    /* Отцепить поток от Java при его завершении. */
    pthread_setspecific (current_jni_env, env);
    return env;
}

static jbyteArray
ip_bytes (JNIEnv *env, const struct sockaddr *sa, int *port)
{
    const void *ip;
    jbyteArray arr;
    int len;

    if (sa->sa_family == AF_INET6) {
        const struct sockaddr_in6 *s6 = (const struct sockaddr_in6 *)sa;
        ip = &s6->sin6_addr;
        len = 16;
        *port = ntohs (s6->sin6_port);
    } else {
        const struct sockaddr_in *s4 = (const struct sockaddr_in *)sa;
        ip = &s4->sin_addr;
        len = 4;
        *port = ntohs (s4->sin_port);
    }

    arr = (*env)->NewByteArray (env, len);
    if (arr)
        (*env)->SetByteArrayRegion (env, arr, 0, len, ip);
    return arr;
}

/* Вызывается из потока туннеля на каждую новую сессию (если выходов > 1). */
static int
route_cb (int proto, const struct sockaddr *src, const struct sockaddr *dst,
          const char *host, int site)
{
    jstring jhost = NULL;
    jbyteArray jsrc, jdst;
    int sport, dport;
    JNIEnv *env;
    jint id;

    env = thread_env ();
    if (!env)
        return -1;

    jsrc = ip_bytes (env, src, &sport);
    jdst = ip_bytes (env, dst, &dport);
    if (host)
        jhost = (*env)->NewStringUTF (env, host);
    if (!jsrc || !jdst || (host && !jhost)) {
        if ((*env)->ExceptionCheck (env))
            (*env)->ExceptionClear (env);
        id = site >= -1 ? site : -1;
        goto out;
    }

    id = (*env)->CallStaticIntMethod (env, native_class, route_method,
                                      (jint)proto, jsrc, (jint)sport, jdst,
                                      (jint)dport, jhost, (jint)site);
    if ((*env)->ExceptionCheck (env)) {
        (*env)->ExceptionClear (env);
        id = -1;
    }

out:
    if (jhost)
        (*env)->DeleteLocalRef (env, jhost);
    if (jsrc)
        (*env)->DeleteLocalRef (env, jsrc);
    if (jdst)
        (*env)->DeleteLocalRef (env, jdst);
    return id;
}

/* Из потока «sw-event»: у «Авто» подозрение на сервер. */
static void
suspect_cb (int idx, int id)
{
    JNIEnv *env = thread_env ();

    if (!env)
        return;
    (*env)->CallStaticVoidMethod (env, native_class, suspect_method, (jint)idx,
                                  (jint)id);
    if ((*env)->ExceptionCheck (env))
        (*env)->ExceptionClear (env);
}

jint
JNI_OnLoad (JavaVM *vm, void *reserved)
{
    JNIEnv *env = NULL;
    jclass klass;
    jint res;

    java_vm = vm;
    res = (*vm)->GetEnv (vm, (void **)&env, JNI_VERSION_1_6);
    if (res != JNI_OK)
        return JNI_ERR;

    klass = (*env)->FindClass (env, STR (PKGNAME) "/" STR (CLSNAME));
    if (!klass)
        return JNI_ERR;
    res = (*env)->RegisterNatives (env, klass, native_methods,
                                   N_ELEMENTS (native_methods));
    if (res < 0) {
        (*env)->DeleteLocalRef (env, klass);
        return JNI_ERR;
    }

    route_method =
        (*env)->GetStaticMethodID (env, klass, "route", "(I[BI[BILjava/lang/String;I)I");
    suspect_method = (*env)->GetStaticMethodID (env, klass, "suspect", "(II)V");
    native_class = (*env)->NewGlobalRef (env, klass);
    (*env)->DeleteLocalRef (env, klass);
    if (!route_method || !suspect_method || !native_class)
        return JNI_ERR;

    pthread_key_create (&current_jni_env, detach_current_thread);
    pthread_mutex_init (&mutex, NULL);
    sw_exits_set_route_func (route_cb);
    sw_exits_set_ready_func (ready_cb);
    sw_exits_set_suspect_func (suspect_cb);

    return JNI_VERSION_1_6;
}

/* shuntway: start ждёт, пока туннель поднимется (или не поднимется), — иначе
 * служба считала бы включённым туннель, поток которого уже завершился. */
static pthread_mutex_t ready_mutex = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t ready_cond = PTHREAD_COND_INITIALIZER;
static int ready_state; /* 0 — ждём, 1 — работает, -1 — не поднялся */

static void
ready_cb (int ok)
{
    pthread_mutex_lock (&ready_mutex);
    if (ready_state == 0)
        ready_state = ok ? 1 : -1;
    pthread_cond_broadcast (&ready_cond);
    pthread_mutex_unlock (&ready_mutex);
}

static int
ready_wait (int seconds)
{
    struct timespec ts;
    int state;

    clock_gettime (CLOCK_REALTIME, &ts);
    ts.tv_sec += seconds;
    pthread_mutex_lock (&ready_mutex);
    while (ready_state == 0)
        if (pthread_cond_timedwait (&ready_cond, &ready_mutex, &ts) != 0)
            break;
    state = ready_state;
    pthread_mutex_unlock (&ready_mutex);
    return state;
}

static void *
thread_handler (void *data)
{
    ThreadData *tdata = data;

    hev_socks5_tunnel_main_from_str ((const unsigned char *)tdata->config,
                                     strlen (tdata->config), tdata->fd);
    /* Завершился, не дойдя до работы, — start узнает об этом. */
    ready_cb (0);

    atomic_store_explicit (&is_running, 0, memory_order_release);

    free (tdata->config);
    free (tdata);

    return NULL;
}

static jboolean
native_start (JNIEnv *env, jclass klass, jstring config, jint fd)
{
    const char *bytes;
    ThreadData *tdata;
    int res;
    jboolean result = JNI_FALSE;

    pthread_mutex_lock (&mutex);

    if (atomic_load_explicit (&is_running, memory_order_acquire))
        goto exit;

    if (thread_joinable) {
        pthread_join (work_thread, NULL);
        thread_joinable = 0;
    }

    tdata = malloc (sizeof (ThreadData));
    if (!tdata)
        goto exit;
    tdata->fd = fd;

    bytes = (*env)->GetStringUTFChars (env, config, NULL);
    if (!bytes) {
        free (tdata);
        goto exit;
    }
    tdata->config = strdup (bytes);
    (*env)->ReleaseStringUTFChars (env, config, bytes);
    if (!tdata->config) {
        free (tdata);
        goto exit;
    }

    pthread_mutex_lock (&ready_mutex);
    ready_state = 0;
    pthread_mutex_unlock (&ready_mutex);

    atomic_store_explicit (&is_running, 1, memory_order_release);
    res = pthread_create (&work_thread, NULL, thread_handler, tdata);
    if (res != 0) {
        atomic_store_explicit (&is_running, 0, memory_order_release);
        free (tdata->config);
        free (tdata);
        goto exit;
    }

    thread_joinable = 1;
    /* Не дождались за 10 с — считаем работающим (поток жив, остановит stop). */
    if (ready_wait (10) < 0) {
        pthread_join (work_thread, NULL);
        thread_joinable = 0;
        atomic_store_explicit (&is_running, 0, memory_order_release);
        goto exit;
    }
    result = JNI_TRUE;
exit:
    pthread_mutex_unlock (&mutex);
    return result;
}

static jboolean
native_stop (JNIEnv *env, jclass klass)
{
    int res = 0;

    pthread_mutex_lock (&mutex);

    if (!thread_joinable)
        goto exit;

    if (atomic_load_explicit (&is_running, memory_order_acquire))
        hev_socks5_tunnel_quit ();
    res = pthread_join (work_thread, NULL);

    thread_joinable = 0;
    atomic_store_explicit (&is_running, 0, memory_order_release);
exit:
    pthread_mutex_unlock (&mutex);
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}

static jboolean
native_is_running (JNIEnv *env, jclass klass)
{
    return atomic_load_explicit (&is_running, memory_order_acquire) ? JNI_TRUE :
                                                                      JNI_FALSE;
}

static jlongArray
native_get_stats (JNIEnv *env, jclass klass)
{
    size_t tx_packets, rx_packets, tx_bytes, rx_bytes;
    jlongArray res;
    jlong array[4];

    hev_socks5_tunnel_stats (&tx_packets, &tx_bytes, &rx_packets, &rx_bytes);
    array[0] = tx_packets;
    array[1] = tx_bytes;
    array[2] = rx_packets;
    array[3] = rx_bytes;

    res = (*env)->NewLongArray (env, 4);
    if (res)
        (*env)->SetLongArrayRegion (env, res, 0, 4, array);

    return res;
}

/* Таблицу выходов меняем только при остановленном туннеле (Kotlin так и делает). */
static int
tunnel_stopped (void)
{
    return !atomic_load_explicit (&is_running, memory_order_acquire);
}

static void
native_clear_exits (JNIEnv *env, jclass klass)
{
    pthread_mutex_lock (&mutex);
    if (tunnel_stopped ())
        sw_exits_clear ();
    pthread_mutex_unlock (&mutex);
}

static char *
dup_jstring (JNIEnv *env, jstring s)
{
    const char *bytes;
    char *res;

    if (!s)
        return NULL;
    bytes = (*env)->GetStringUTFChars (env, s, NULL);
    if (!bytes)
        return NULL;
    res = strdup (bytes);
    (*env)->ReleaseStringUTFChars (env, s, bytes);
    return res;
}

static jboolean
native_set_exit (JNIEnv *env, jclass klass, jint id, jint type, jstring addr,
                 jint port, jstring user, jstring pass)
{
    char *a = dup_jstring (env, addr);
    char *u = dup_jstring (env, user);
    char *p = dup_jstring (env, pass);
    int res = -1;

    pthread_mutex_lock (&mutex);
    if (tunnel_stopped ())
        res = sw_exits_set (id, type, a, port, u, p);
    pthread_mutex_unlock (&mutex);

    free (a);
    if (u) {
        memset (u, 0, strlen (u));
        free (u);
    }
    if (p) {
        memset (p, 0, strlen (p));
        free (p);
    }
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}

static void
native_set_single (JNIEnv *env, jclass klass, jint id)
{
    pthread_mutex_lock (&mutex);
    if (tunnel_stopped ())
        sw_exits_set_single (id);
    pthread_mutex_unlock (&mutex);
}

static void
native_set_direct (JNIEnv *env, jclass klass, jboolean on)
{
    pthread_mutex_lock (&mutex);
    if (tunnel_stopped ())
        sw_exits_set_direct_wanted (on == JNI_TRUE);
    pthread_mutex_unlock (&mutex);
}

static jboolean
native_add_site (JNIEnv *env, jclass klass, jstring pattern, jint id)
{
    char *p = dup_jstring (env, pattern);
    int res = -1;

    pthread_mutex_lock (&mutex);
    if (p && tunnel_stopped ())
        res = sw_sites_add (p, id);
    pthread_mutex_unlock (&mutex);

    free (p);
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}

/* Можно и при работающем туннеле: флаг читается при открытии сессии. */
static void
native_set_watch (JNIEnv *env, jclass klass, jboolean on)
{
    sw_exits_set_watch (on == JNI_TRUE);
}

static jintArray
native_fails (JNIEnv *env, jclass klass)
{
    jint buf[SW_MAX_EXITS];
    int tmp[SW_MAX_EXITS];
    jintArray res;
    int i;

    sw_exits_fails (tmp, SW_MAX_EXITS);
    for (i = 0; i < SW_MAX_EXITS; i++)
        buf[i] = tmp[i];
    res = (*env)->NewIntArray (env, SW_MAX_EXITS);
    if (res)
        (*env)->SetIntArrayRegion (env, res, 0, SW_MAX_EXITS, buf);
    return res;
}

/* shuntway: «Авто» — строка id таблицы, группа idx, кандидаты ids (лучший первым). */
static jboolean
native_set_auto (JNIEnv *env, jclass klass, jint id, jint idx, jintArray ids)
{
    int buf[SW_AUTO_CANDS];
    jint tmp[SW_AUTO_CANDS];
    jsize n;
    int i, res = -1;

    n = (*env)->GetArrayLength (env, ids);
    if (n < 1 || n > SW_AUTO_CANDS)
        return JNI_FALSE;
    (*env)->GetIntArrayRegion (env, ids, 0, n, tmp);
    for (i = 0; i < n; i++)
        buf[i] = tmp[i];

    pthread_mutex_lock (&mutex);
    if (tunnel_stopped ())
        res = sw_exits_set_auto (id, idx, buf, n);
    pthread_mutex_unlock (&mutex);
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}

/* shuntway: новый порядок кандидатов «Авто» — и при работающем туннеле. */
static jboolean
native_reorder_auto (JNIEnv *env, jclass klass, jint idx, jintArray ids)
{
    int buf[SW_AUTO_CANDS];
    jint tmp[SW_AUTO_CANDS];
    jsize n;
    int i, res;

    n = (*env)->GetArrayLength (env, ids);
    if (n < 1 || n > SW_AUTO_CANDS)
        return JNI_FALSE;
    (*env)->GetIntArrayRegion (env, ids, 0, n, tmp);
    for (i = 0; i < n; i++)
        buf[i] = tmp[i];

    pthread_mutex_lock (&mutex);
    res = sw_exits_reorder_auto (idx, buf, n);
    pthread_mutex_unlock (&mutex);
    return res == 0 ? JNI_TRUE : JNI_FALSE;
}

/* shuntway: в группе «Авто» не отвечает ни один сервер. */
static jboolean
native_auto_down (JNIEnv *env, jclass klass, jint idx)
{
    return sw_exits_auto_down (idx) ? JNI_TRUE : JNI_FALSE;
}

/* shuntway: текущий кандидат «Авто» (может смениться при сбоях) или -1. */
static jint
native_auto_current (JNIEnv *env, jclass klass, jint idx)
{
    return sw_exits_auto_current (idx);
}

/* shuntway: переход «Авто» при сбое (с контрольной проверкой) — вкл/выкл. */
static void
native_auto_failover (JNIEnv *env, jclass klass, jint idx, jboolean on)
{
    sw_exits_auto_failover (idx, on == JNI_TRUE);
}

/* shuntway: экономия батареи — неудачи не считаются. */
static void
native_set_eco (JNIEnv *env, jclass klass, jboolean on)
{
    sw_exits_set_eco (on == JNI_TRUE);
}

/* shuntway: итог контрольной проверки сервера «Авто». */
static void
native_auto_verdict (JNIEnv *env, jclass klass, jint idx, jint id,
                     jboolean dead)
{
    sw_exits_auto_verdict (idx, id, dead == JNI_TRUE);
}

#endif /* ANDROID */
