// pasink — lightweight dlopen-based PulseAudio 13.0 client for sink recovery and source-output checks.

#include <jni.h>
#include <dlfcn.h>
#include <stdio.h>
#include <stdint.h>
#include <string.h>
#include <android/log.h>

#define TAG "pasink"
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)

typedef void pa_threaded_mainloop;
typedef void pa_mainloop_api;
typedef void pa_context;
typedef void pa_operation;

enum { PA_CONTEXT_READY = 4, PA_CONTEXT_FAILED = 5, PA_CONTEXT_TERMINATED = 6 };
enum { PA_OPERATION_RUNNING = 0 };
#define PA_INVALID_INDEX ((uint32_t) -1)

typedef void (*pa_context_notify_cb_t)(pa_context *c, void *userdata);
typedef void (*pa_context_success_cb_t)(pa_context *c, int success, void *userdata);
typedef void (*pa_context_index_cb_t)(pa_context *c, uint32_t idx, void *userdata);
typedef void (*pa_list_info_cb_t)(pa_context *c, const void *i, int eol, void *userdata);

typedef struct {
    pa_threaded_mainloop *(*mainloop_new)(void);
    int   (*mainloop_start)(pa_threaded_mainloop *m);
    void  (*mainloop_stop)(pa_threaded_mainloop *m);
    void  (*mainloop_free)(pa_threaded_mainloop *m);
    void  (*mainloop_lock)(pa_threaded_mainloop *m);
    void  (*mainloop_unlock)(pa_threaded_mainloop *m);
    void  (*mainloop_wait)(pa_threaded_mainloop *m);
    void  (*mainloop_signal)(pa_threaded_mainloop *m, int wait_for_accept);
    pa_mainloop_api *(*mainloop_get_api)(pa_threaded_mainloop *m);
    pa_context *(*context_new)(pa_mainloop_api *mainloop, const char *name);
    int   (*context_connect)(pa_context *c, const char *server, int flags, const void *api);
    void  (*context_disconnect)(pa_context *c);
    void  (*context_unref)(pa_context *c);
    void  (*context_set_state_callback)(pa_context *c, pa_context_notify_cb_t cb, void *userdata);
    int   (*context_get_state)(pa_context *c);
    pa_operation *(*context_suspend_sink_by_name)(pa_context *c, const char *name, int suspend,
                                                  pa_context_success_cb_t cb, void *userdata);
    pa_operation *(*context_load_module)(pa_context *c, const char *name, const char *argument,
                                         pa_context_index_cb_t cb, void *userdata);
    pa_operation *(*context_unload_module)(pa_context *c, uint32_t idx,
                                           pa_context_success_cb_t cb, void *userdata);
    pa_operation *(*context_move_sink_input_by_name)(pa_context *c, uint32_t idx, const char *sink_name,
                                                     pa_context_success_cb_t cb, void *userdata);
    pa_operation *(*context_set_default_sink)(pa_context *c, const char *name,
                                              pa_context_success_cb_t cb, void *userdata);
    pa_operation *(*context_get_sink_input_info_list)(pa_context *c, pa_list_info_cb_t cb,
                                                      void *userdata);
    pa_operation *(*context_get_source_output_info_list)(pa_context *c, pa_list_info_cb_t cb,
                                                         void *userdata);
    int   (*operation_get_state)(pa_operation *o);
    void  (*operation_unref)(pa_operation *o);
} pa_api;

#define MAX_INPUTS 32
typedef struct {
    pa_api api;
    pa_threaded_mainloop *m;
    pa_context *ctx;
    int op_success;
    uint32_t op_idx;
    uint32_t inputs[MAX_INPUTS];
    int n_inputs;
    int n_source_outputs;
} pa_client;

static void client_state_cb(pa_context *c, void *userdata) {
    (void) c;
    pa_client *cl = (pa_client *) userdata;
    cl->api.mainloop_signal(cl->m, 0);
}

static void client_success_cb(pa_context *c, int success, void *userdata) {
    (void) c;
    pa_client *cl = (pa_client *) userdata;
    cl->op_success = success;
    cl->api.mainloop_signal(cl->m, 0);
}

static void client_index_cb(pa_context *c, uint32_t idx, void *userdata) {
    (void) c;
    pa_client *cl = (pa_client *) userdata;
    cl->op_idx = idx;
    cl->api.mainloop_signal(cl->m, 0);
}

static void client_sink_input_cb(pa_context *c, const void *i, int eol, void *userdata) {
    (void) c;
    pa_client *cl = (pa_client *) userdata;
    if (eol) {
        cl->api.mainloop_signal(cl->m, 0);
        return;
    }
    if (i && cl->n_inputs < MAX_INPUTS)
        cl->inputs[cl->n_inputs++] = *(const uint32_t *) i;
}

static void client_source_output_cb(pa_context *c, const void *i, int eol, void *userdata) {
    (void) c;
    (void) i;
    pa_client *cl = (pa_client *) userdata;
    if (eol) {
        cl->api.mainloop_signal(cl->m, 0);
        return;
    }
    if (i) cl->n_source_outputs++;
}

static void *open_lib(const char *dir, const char *name) {
    char path[1024];
    snprintf(path, sizeof(path), "%s/%s", dir, name);
    void *h = dlopen(path, RTLD_NOW | RTLD_GLOBAL);
    if (!h) LOGW("dlopen %s failed: %s", path, dlerror());
    return h;
}

#define SYM(api_ptr, lib, field, symname) \
    do { *(void **)(&(api_ptr)->field) = dlsym((lib), (symname)); \
         if (!(api_ptr)->field) { LOGW("missing symbol %s", symname); dlclose(lib); return -3; } } while (0)

static int load_pa_api(const char *dir, pa_api *api) {
    memset(api, 0, sizeof(*api));
    open_lib(dir, "libsndfile.so");
    open_lib(dir, "libpulsecommon-13.0.so");
    void *libpulse = open_lib(dir, "libpulse.so");
    if (!libpulse) return -2;

    SYM(api, libpulse, mainloop_new, "pa_threaded_mainloop_new");
    SYM(api, libpulse, mainloop_start, "pa_threaded_mainloop_start");
    SYM(api, libpulse, mainloop_stop, "pa_threaded_mainloop_stop");
    SYM(api, libpulse, mainloop_free, "pa_threaded_mainloop_free");
    SYM(api, libpulse, mainloop_lock, "pa_threaded_mainloop_lock");
    SYM(api, libpulse, mainloop_unlock, "pa_threaded_mainloop_unlock");
    SYM(api, libpulse, mainloop_wait, "pa_threaded_mainloop_wait");
    SYM(api, libpulse, mainloop_signal, "pa_threaded_mainloop_signal");
    SYM(api, libpulse, mainloop_get_api, "pa_threaded_mainloop_get_api");
    SYM(api, libpulse, context_new, "pa_context_new");
    SYM(api, libpulse, context_connect, "pa_context_connect");
    SYM(api, libpulse, context_disconnect, "pa_context_disconnect");
    SYM(api, libpulse, context_unref, "pa_context_unref");
    SYM(api, libpulse, context_set_state_callback, "pa_context_set_state_callback");
    SYM(api, libpulse, context_get_state, "pa_context_get_state");
    SYM(api, libpulse, context_suspend_sink_by_name, "pa_context_suspend_sink_by_name");
    SYM(api, libpulse, context_load_module, "pa_context_load_module");
    SYM(api, libpulse, context_unload_module, "pa_context_unload_module");
    SYM(api, libpulse, context_move_sink_input_by_name, "pa_context_move_sink_input_by_name");
    SYM(api, libpulse, context_set_default_sink, "pa_context_set_default_sink");
    SYM(api, libpulse, context_get_sink_input_info_list, "pa_context_get_sink_input_info_list");
    SYM(api, libpulse, context_get_source_output_info_list, "pa_context_get_source_output_info_list");
    SYM(api, libpulse, operation_get_state, "pa_operation_get_state");
    SYM(api, libpulse, operation_unref, "pa_operation_unref");
    return 0;
}

static void pa_client_close(pa_client *cl) {
    if (cl->ctx) {
        cl->api.context_disconnect(cl->ctx);
        cl->api.context_unref(cl->ctx);
        cl->ctx = NULL;
    }
    if (cl->m) {
        cl->api.mainloop_unlock(cl->m);
        cl->api.mainloop_stop(cl->m);
        cl->api.mainloop_free(cl->m);
        cl->m = NULL;
    }
}

static int pa_client_open(pa_client *cl, const char *dir, const char *server) {
    memset(cl, 0, sizeof(*cl));
    int rc = load_pa_api(dir, &cl->api);
    if (rc != 0) return rc;

    cl->m = cl->api.mainloop_new();
    if (!cl->m) return -4;

    if (cl->api.mainloop_start(cl->m) < 0) {
        cl->api.mainloop_free(cl->m);
        cl->m = NULL;
        return -5;
    }
    cl->api.mainloop_lock(cl->m);

    cl->ctx = cl->api.context_new(cl->api.mainloop_get_api(cl->m), "orion-pasink");
    if (!cl->ctx) {
        pa_client_close(cl);
        return -6;
    }

    cl->api.context_set_state_callback(cl->ctx, client_state_cb, cl);
    if (cl->api.context_connect(cl->ctx, server, 0, NULL) < 0) {
        pa_client_close(cl);
        return -7;
    }

    for (;;) {
        int st = cl->api.context_get_state(cl->ctx);
        if (st == PA_CONTEXT_READY) break;
        if (st == PA_CONTEXT_FAILED || st == PA_CONTEXT_TERMINATED) {
            pa_client_close(cl);
            return -8;
        }
        cl->api.mainloop_wait(cl->m);
    }
    return 0;
}

static int wait_op(pa_client *cl, pa_operation *op) {
    if (!op) return -1;
    while (cl->api.operation_get_state(op) == PA_OPERATION_RUNNING)
        cl->api.mainloop_wait(cl->m);
    cl->api.operation_unref(op);
    return 0;
}

JNIEXPORT jint JNICALL
Java_com_orion_emu_xenvironment_components_PulseAudioComponent_nativeSuspendSink(
        JNIEnv *env, jclass clazz, jstring jdir, jstring jserver, jstring jsink, jboolean suspend) {
    (void) clazz;
    const char *dir    = (*env)->GetStringUTFChars(env, jdir, NULL);
    const char *server = (*env)->GetStringUTFChars(env, jserver, NULL);
    const char *sink   = (*env)->GetStringUTFChars(env, jsink, NULL);
    pa_client cl;
    jint rc = pa_client_open(&cl, dir, server);
    if (rc == 0) {
        if (wait_op(&cl, cl.api.context_suspend_sink_by_name(cl.ctx, sink, suspend ? 1 : 0, client_success_cb, &cl)) < 0)
            rc = -9;
        else
            rc = cl.op_success ? 0 : -10;
        pa_client_close(&cl);
    }
    if (rc == 0) LOGI("suspend-sink %s %d ok", sink, (int) suspend);
    else         LOGW("suspend-sink %s %d failed rc=%d", sink, (int) suspend, (int) rc);
    (*env)->ReleaseStringUTFChars(env, jdir, dir);
    (*env)->ReleaseStringUTFChars(env, jserver, server);
    (*env)->ReleaseStringUTFChars(env, jsink, sink);
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_orion_emu_xenvironment_components_PulseAudioComponent_nativeRecreateSink(
        JNIEnv *env, jclass clazz, jstring jdir, jstring jserver, jstring jnewsink, jstring jextra, jint junload) {
    (void) clazz;
    const char *dir     = (*env)->GetStringUTFChars(env, jdir, NULL);
    const char *server  = (*env)->GetStringUTFChars(env, jserver, NULL);
    const char *newsink = (*env)->GetStringUTFChars(env, jnewsink, NULL);
    const char *extra   = jextra ? (*env)->GetStringUTFChars(env, jextra, NULL) : NULL;
    int unload          = (int) junload;

    pa_client cl;
    jint rc = pa_client_open(&cl, dir, server);
    if (rc == 0) {
        char arg[256];
        if (extra && extra[0])
            snprintf(arg, sizeof(arg), "sink_name=%s %s", newsink, extra);
        else
            snprintf(arg, sizeof(arg), "sink_name=%s", newsink);

        cl.op_idx = PA_INVALID_INDEX;
        if (wait_op(&cl, cl.api.context_load_module(cl.ctx, "module-aaudio-sink", arg, client_index_cb, &cl)) < 0) {
            rc = -11;
        } else if (cl.op_idx == PA_INVALID_INDEX) {
            rc = -12;
        } else if (wait_op(&cl, cl.api.context_get_sink_input_info_list(cl.ctx, client_sink_input_cb, &cl)) < 0) {
            rc = -13;
        } else {
            for (int k = 0; k < cl.n_inputs; k++)
                wait_op(&cl, cl.api.context_move_sink_input_by_name(cl.ctx, cl.inputs[k], newsink, client_success_cb, &cl));
            wait_op(&cl, cl.api.context_set_default_sink(cl.ctx, newsink, client_success_cb, &cl));
            if (unload >= 0)
                wait_op(&cl, cl.api.context_unload_module(cl.ctx, (uint32_t) unload, client_success_cb, &cl));
            rc = (jint) cl.op_idx;
        }
        pa_client_close(&cl);
    }

    if (rc >= 0) LOGI("recreate-sink %s ok (module %d, moved %d inputs, unloaded %d)", newsink, (int) rc, cl.n_inputs, unload);
    else         LOGW("recreate-sink %s failed rc=%d", newsink, (int) rc);
    (*env)->ReleaseStringUTFChars(env, jdir, dir);
    (*env)->ReleaseStringUTFChars(env, jserver, server);
    (*env)->ReleaseStringUTFChars(env, jnewsink, newsink);
    if (extra) (*env)->ReleaseStringUTFChars(env, jextra, extra);
    return rc;
}

JNIEXPORT jint JNICALL
Java_com_orion_emu_xenvironment_components_PulseAudioComponent_nativeHasSourceOutputs(
        JNIEnv *env, jclass clazz, jstring jdir, jstring jserver) {
    (void) clazz;
    const char *dir    = (*env)->GetStringUTFChars(env, jdir, NULL);
    const char *server = (*env)->GetStringUTFChars(env, jserver, NULL);
    pa_client cl;
    jint rc = pa_client_open(&cl, dir, server);
    if (rc == 0) {
        if (wait_op(&cl, cl.api.context_get_source_output_info_list(cl.ctx, client_source_output_cb, &cl)) < 0)
            rc = -9;
        else
            rc = cl.n_source_outputs > 0 ? 1 : 0;
        pa_client_close(&cl);
    }
    (*env)->ReleaseStringUTFChars(env, jdir, dir);
    (*env)->ReleaseStringUTFChars(env, jserver, server);
    return rc;
}
