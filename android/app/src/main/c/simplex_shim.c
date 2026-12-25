/*
 * The JNI between SimplexNative.kt and the SimpleX core (libsimplex.so). Pigeon's own, so that it needs none of the
 * class names their app is bound to. Text crosses as UTF-8 byte arrays: JNI's own strings are not UTF-8 and break emoji.
 * Built by scripts/fetch-simplex.sh. Nothing here logs.
 */
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define EXPORT __attribute__((visibility("default")))
#define NAME(method) Java_dev_polymatheiia_pigeon_SimplexNative_##method

typedef void *chat_ctrl;

extern void hs_init_with_rtsopts(int *argc, char **argv[]);
extern char *chat_migrate_init(const char *path, const char *key, const char *confirm, chat_ctrl *ctrl);
extern char *chat_close_store(chat_ctrl ctrl);
extern char *chat_send_cmd_retry(chat_ctrl ctrl, const char *cmd, const int retry);
extern char *chat_recv_msg_wait(chat_ctrl ctrl, const int wait);
extern char *chat_encrypt_file(chat_ctrl ctrl, const char *from, const char *to);
extern char *chat_decrypt_file(const char *from, const char *key, const char *nonce, const char *to);

/* A C string of the array; NULL, with an exception pending, when there is no memory. */
static char *chars(JNIEnv *env, jbyteArray bytes) {
    jsize n = (*env)->GetArrayLength(env, bytes);
    char *s = malloc((size_t) n + 1);
    if (s == NULL) {
        (*env)->ThrowNew(env, (*env)->FindClass(env, "java/lang/OutOfMemoryError"), "simplex");
        return NULL;
    }
    (*env)->GetByteArrayRegion(env, bytes, 0, n, (jbyte *) s);
    s[n] = 0;
    return s;
}

/* Wipes before freeing: some of these are keys. */
static void drop(char *s) {
    if (s == NULL) return;
    volatile char *p = s;
    while (*p) *p++ = 0;
    free(s);
}

/* The core's answer as bytes; the core's copy is freed. An empty array for no answer. */
static jbyteArray answer(JNIEnv *env, char *s) {
    jsize n = s == NULL ? 0 : (jsize) strlen(s);
    jbyteArray out = (*env)->NewByteArray(env, n);
    if (out != NULL && n > 0) (*env)->SetByteArrayRegion(env, out, 0, n, (const jbyte *) s);
    free(s);
    return out;
}

/* Once in a process, before anything else. The runtime options are the ones their Android app starts with. */
EXPORT void JNICALL NAME(initHS)(JNIEnv *env, jobject self) {
    static char *options[] = {"pigeon", "+RTS", "-A64m", "-H64m", "-xn", NULL};
    char **argv = options;
    int argc = 5;
    hs_init_with_rtsopts(&argc, &argv);
}

/* Opens (or makes) the databases at path; ctrl[0] gets the controller when the answer says "ok". */
EXPORT jbyteArray JNICALL NAME(chatMigrateInit)(JNIEnv *env, jobject self, jbyteArray path, jbyteArray key,
                                                jbyteArray confirm, jlongArray ctrl) {
    char *p = chars(env, path), *k = NULL, *c = NULL;
    jbyteArray out = NULL;
    if (p != NULL && (k = chars(env, key)) != NULL && (c = chars(env, confirm)) != NULL) {
        chat_ctrl opened = NULL;
        char *said = chat_migrate_init(p, k, c, &opened);
        jlong handle = (jlong) (intptr_t) opened;
        (*env)->SetLongArrayRegion(env, ctrl, 0, 1, &handle);
        out = answer(env, said);
    }
    drop(p), drop(k), drop(c);
    return out;
}

EXPORT jbyteArray JNICALL NAME(chatCloseStore)(JNIEnv *env, jobject self, jlong ctrl) {
    return answer(env, chat_close_store((chat_ctrl) (intptr_t) ctrl));
}

EXPORT jbyteArray JNICALL NAME(chatSendCmd)(JNIEnv *env, jobject self, jlong ctrl, jbyteArray cmd) {
    char *c = chars(env, cmd);
    if (c == NULL) return NULL;
    jbyteArray out = answer(env, chat_send_cmd_retry((chat_ctrl) (intptr_t) ctrl, c, 0));
    drop(c); /* /_db encryption carries keys */
    return out;
}

/* Waits up to waitUS microseconds for the next event; an empty array when none came. */
EXPORT jbyteArray JNICALL NAME(chatRecvMsgWait)(JNIEnv *env, jobject self, jlong ctrl, jint waitUS) {
    return answer(env, chat_recv_msg_wait((chat_ctrl) (intptr_t) ctrl, waitUS));
}

EXPORT jbyteArray JNICALL NAME(chatEncryptFile)(JNIEnv *env, jobject self, jlong ctrl, jbyteArray from, jbyteArray to) {
    char *f = chars(env, from), *t = NULL;
    jbyteArray out = NULL;
    if (f != NULL && (t = chars(env, to)) != NULL) out = answer(env, chat_encrypt_file((chat_ctrl) (intptr_t) ctrl, f, t));
    drop(f), drop(t);
    return out;
}

/* An empty answer means the file was written. */
EXPORT jbyteArray JNICALL NAME(chatDecryptFile)(JNIEnv *env, jobject self, jbyteArray from, jbyteArray key,
                                                jbyteArray nonce, jbyteArray to) {
    char *f = chars(env, from), *k = NULL, *n = NULL, *t = NULL;
    jbyteArray out = NULL;
    if (f != NULL && (k = chars(env, key)) != NULL && (n = chars(env, nonce)) != NULL && (t = chars(env, to)) != NULL)
        out = answer(env, chat_decrypt_file(f, k, n, t));
    drop(f), drop(k), drop(n), drop(t);
    return out;
}
