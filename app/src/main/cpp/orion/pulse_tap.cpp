// In-game recording, sound: reads what the game plays from PulseAudio's monitor of the output, as raw 48 kHz 16-bit stereo.
// Bannerlator's PulseAudio 13.0 pack ships libpulse.so + libpulsecommon-13.0.so (without libpulse-simple.so or pacat),
// so the app loads libpulse.so at run time and streams from the active sink monitor via pa_threaded_mainloop + pa_stream.
#include <jni.h>
#include <android/log.h>
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <errno.h>
#include <poll.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>
#include <algorithm>
#include <atomic>
#include <condition_variable>
#include <mutex>
#include <string>
#include <vector>

#define TAG "PulseTap"

namespace {
struct SampleSpec { int format; uint32_t rate; uint8_t channels; };                 // pa_sample_spec
struct BufferAttr { uint32_t maxlength, tlength, prebuf, minreq, fragsize; };        // pa_buffer_attr

enum { PA_CONTEXT_READY = 4, PA_CONTEXT_FAILED = 5, PA_CONTEXT_TERMINATED = 6 };
enum { PA_STREAM_READY = 2, PA_STREAM_FAILED = 3, PA_STREAM_TERMINATED = 4 };
enum { PA_STREAM_ADJUST_LATENCY = 0x2000U };

typedef void (*PaContextNotifyCb)(void *c, void *userdata);
typedef void (*PaStreamNotifyCb)(void *s, void *userdata);
typedef void (*PaStreamRequestCb)(void *s, size_t nbytes, void *userdata);

struct PaApi {
    void *(*mainloopNew)();
    int (*mainloopStart)(void *m);
    void (*mainloopStop)(void *m);
    void (*mainloopFree)(void *m);
    void (*mainloopLock)(void *m);
    void (*mainloopUnlock)(void *m);
    void (*mainloopWait)(void *m);
    void (*mainloopSignal)(void *m, int waitForAccept);
    void *(*mainloopGetApi)(void *m);

    void *(*contextNew)(void *api, const char *name);
    int (*contextConnect)(void *c, const char *server, int flags, const void *api);
    void (*contextDisconnect)(void *c);
    void (*contextUnref)(void *c);
    void (*contextSetStateCallback)(void *c, PaContextNotifyCb cb, void *userdata);
    int (*contextGetState)(void *c);
    int (*contextErrno)(void *c);

    void *(*streamNew)(void *c, const char *name, const SampleSpec *ss, const void *map);
    int (*streamConnectRecord)(void *s, const char *dev, const BufferAttr *attr, unsigned int flags);
    int (*streamDisconnect)(void *s);
    void (*streamUnref)(void *s);
    void (*streamSetStateCallback)(void *s, PaStreamNotifyCb cb, void *userdata);
    void (*streamSetReadCallback)(void *s, PaStreamRequestCb cb, void *userdata);
    int (*streamGetState)(void *s);
    int (*streamPeek)(void *s, const void **data, size_t *nbytes);
    int (*streamDrop)(void *s);

    const char *(*strError)(int error);
};

std::mutex gLock;
bool gLoaded = false;
PaApi gPa{};
std::string gError;

struct Tap {
    void *mainloop = nullptr;
    void *ctx = nullptr;
    void *stream = nullptr;
    bool mainloopStarted = false;

    std::mutex qMutex;
    std::condition_variable qCv;
    std::vector<uint8_t> queue;
    bool closing = false;
    bool ended = false;
    bool inRead = false;
    bool freeOnExit = false;
};

void setError(const std::string &text) {
    std::lock_guard<std::mutex> g(gLock);
    gError = text;
    __android_log_print(ANDROID_LOG_WARN, TAG, "%s", text.c_str());
}

std::string toString(JNIEnv *env, jstring s) {
    if (!s) return "";
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out = c ? c : "";
    if (c) env->ReleaseStringUTFChars(s, c);
    return out;
}

bool loadLibraries(const std::string &dir) {
    std::lock_guard<std::mutex> g(gLock);
    if (gLoaded) return true;

    const char *names[] = {"libltdl.so", "libsndfile.so", "libpulsecommon-13.0.so", "libpulse.so"};
    void *pulseHandle = nullptr;
    std::string lastError;
    for (const char *name : names) {
        std::string path = dir + "/" + name;
        void *h = dlopen(path.c_str(), RTLD_NOW | RTLD_GLOBAL);
        if (h) {
            if (strcmp(name, "libpulse.so") == 0) pulseHandle = h;
        } else {
            const char *e = dlerror();
            lastError = std::string(name) + ": " + (e ? e : "?");
        }
    }
    if (!pulseHandle) {
        gError = "could not load libpulse.so: " + lastError;
        __android_log_print(ANDROID_LOG_WARN, TAG, "%s", gError.c_str());
        return false;
    }

    auto loadSym = [&](auto &dst, const char *sym) -> bool {
        dst = reinterpret_cast<std::decay_t<decltype(dst)>>(dlsym(pulseHandle, sym));
        if (!dst) {
            gError = std::string("libpulse.so missing symbol ") + sym;
            __android_log_print(ANDROID_LOG_WARN, TAG, "%s", gError.c_str());
            return false;
        }
        return true;
    };

    if (!loadSym(gPa.mainloopNew, "pa_threaded_mainloop_new") ||
        !loadSym(gPa.mainloopStart, "pa_threaded_mainloop_start") ||
        !loadSym(gPa.mainloopStop, "pa_threaded_mainloop_stop") ||
        !loadSym(gPa.mainloopFree, "pa_threaded_mainloop_free") ||
        !loadSym(gPa.mainloopLock, "pa_threaded_mainloop_lock") ||
        !loadSym(gPa.mainloopUnlock, "pa_threaded_mainloop_unlock") ||
        !loadSym(gPa.mainloopWait, "pa_threaded_mainloop_wait") ||
        !loadSym(gPa.mainloopSignal, "pa_threaded_mainloop_signal") ||
        !loadSym(gPa.mainloopGetApi, "pa_threaded_mainloop_get_api") ||
        !loadSym(gPa.contextNew, "pa_context_new") ||
        !loadSym(gPa.contextConnect, "pa_context_connect") ||
        !loadSym(gPa.contextDisconnect, "pa_context_disconnect") ||
        !loadSym(gPa.contextUnref, "pa_context_unref") ||
        !loadSym(gPa.contextSetStateCallback, "pa_context_set_state_callback") ||
        !loadSym(gPa.contextGetState, "pa_context_get_state") ||
        !loadSym(gPa.contextErrno, "pa_context_errno") ||
        !loadSym(gPa.streamNew, "pa_stream_new") ||
        !loadSym(gPa.streamConnectRecord, "pa_stream_connect_record") ||
        !loadSym(gPa.streamDisconnect, "pa_stream_disconnect") ||
        !loadSym(gPa.streamUnref, "pa_stream_unref") ||
        !loadSym(gPa.streamSetStateCallback, "pa_stream_set_state_callback") ||
        !loadSym(gPa.streamSetReadCallback, "pa_stream_set_read_callback") ||
        !loadSym(gPa.streamGetState, "pa_stream_get_state") ||
        !loadSym(gPa.streamPeek, "pa_stream_peek") ||
        !loadSym(gPa.streamDrop, "pa_stream_drop") ||
        !loadSym(gPa.strError, "pa_strerror")) {
        return false;
    }

    gLoaded = true;
    return true;
}

void contextStateCb(void *c, void *userdata) {
    auto *tap = static_cast<Tap *>(userdata);
    int st = gPa.contextGetState(c);
    if (st == PA_CONTEXT_FAILED || st == PA_CONTEXT_TERMINATED) {
        std::lock_guard<std::mutex> g(tap->qMutex);
        tap->ended = true;
        tap->qCv.notify_all();
    }
    gPa.mainloopSignal(tap->mainloop, 0);
}

void streamStateCb(void *s, void *userdata) {
    auto *tap = static_cast<Tap *>(userdata);
    int st = gPa.streamGetState(s);
    if (st == PA_STREAM_FAILED || st == PA_STREAM_TERMINATED) {
        std::lock_guard<std::mutex> g(tap->qMutex);
        tap->ended = true;
        tap->qCv.notify_all();
    }
    gPa.mainloopSignal(tap->mainloop, 0);
}

void streamReadCb(void *s, size_t, void *userdata) {
    auto *tap = static_cast<Tap *>(userdata);
    const void *data = nullptr;
    size_t nbytes = 0;
    while (gPa.streamPeek(s, &data, &nbytes) == 0 && nbytes > 0) {
        if (data != nullptr) {
            const auto *bytes = static_cast<const uint8_t *>(data);
            std::lock_guard<std::mutex> g(tap->qMutex);
            if (!tap->closing) {
                constexpr size_t kMaxQueueBytes = 1 << 16;
                if (nbytes >= kMaxQueueBytes) {
                    size_t keep = kMaxQueueBytes & ~size_t(3);
                    tap->queue.assign(bytes + (nbytes - keep), bytes + nbytes);
                } else {
                    if (tap->queue.size() + nbytes > kMaxQueueBytes) {
                        size_t drop = ((tap->queue.size() + nbytes - kMaxQueueBytes) + 3) & ~size_t(3);
                        drop = std::min(drop, tap->queue.size());
                        tap->queue.erase(tap->queue.begin(), tap->queue.begin() + static_cast<ptrdiff_t>(drop));
                    }
                    tap->queue.insert(tap->queue.end(), bytes, bytes + nbytes);
                }
                tap->qCv.notify_all();
            }
        }
        gPa.streamDrop(s);
    }
}

void teardownTapPulse(Tap *tap) {
    if (tap->mainloop) {
        if (tap->mainloopStarted) gPa.mainloopLock(tap->mainloop);
        if (tap->stream) {
            gPa.streamSetReadCallback(tap->stream, nullptr, nullptr);
            gPa.streamSetStateCallback(tap->stream, nullptr, nullptr);
            gPa.streamDisconnect(tap->stream);
            gPa.streamUnref(tap->stream);
            tap->stream = nullptr;
        }
        if (tap->ctx) {
            gPa.contextSetStateCallback(tap->ctx, nullptr, nullptr);
            gPa.contextDisconnect(tap->ctx);
            gPa.contextUnref(tap->ctx);
            tap->ctx = nullptr;
        }
        if (tap->mainloopStarted) {
            gPa.mainloopUnlock(tap->mainloop);
            gPa.mainloopStop(tap->mainloop);
            tap->mainloopStarted = false;
        }
        gPa.mainloopFree(tap->mainloop);
        tap->mainloop = nullptr;
    }
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_orion_emu_xenvironment_components_PulseAudioComponent_nativeOpenTap(JNIEnv *env, jclass, jstring jdir, jstring jserver, jstring jdevice) {
    std::string dir = toString(env, jdir), server = toString(env, jserver), device = toString(env, jdevice);
    if (!loadLibraries(dir)) return 0;

    std::string conf = dir + "/rec_client.conf";
    if (FILE *f = fopen(conf.c_str(), "w")) {
        fprintf(f, "autospawn = no\nenable-shm = no\ncookie-file = %s/rec_cookie\n", dir.c_str());
        fclose(f);
    }
    setenv("PULSE_CLIENTCONFIG", conf.c_str(), 1);

    auto *tap = new Tap();
    tap->mainloop = gPa.mainloopNew();
    if (!tap->mainloop || gPa.mainloopStart(tap->mainloop) < 0) {
        setError("pa_threaded_mainloop_start failed");
        teardownTapPulse(tap);
        delete tap;
        return 0;
    }
    tap->mainloopStarted = true;
    gPa.mainloopLock(tap->mainloop);

    tap->ctx = gPa.contextNew(gPa.mainloopGetApi(tap->mainloop), "Orion recorder");
    if (!tap->ctx) {
        setError("pa_context_new failed");
        gPa.mainloopUnlock(tap->mainloop);
        teardownTapPulse(tap);
        delete tap;
        return 0;
    }

    gPa.contextSetStateCallback(tap->ctx, contextStateCb, tap);
    if (gPa.contextConnect(tap->ctx, server.c_str(), 0, nullptr) < 0) {
        int err = gPa.contextErrno(tap->ctx);
        setError(std::string("pa_context_connect failed: ") + gPa.strError(err));
        gPa.mainloopUnlock(tap->mainloop);
        teardownTapPulse(tap);
        delete tap;
        return 0;
    }

    while (true) {
        int st = gPa.contextGetState(tap->ctx);
        if (st == PA_CONTEXT_READY) break;
        if (st == PA_CONTEXT_FAILED || st == PA_CONTEXT_TERMINATED) {
            int err = gPa.contextErrno(tap->ctx);
            setError(std::string("PulseAudio context failed: ") + gPa.strError(err));
            gPa.mainloopUnlock(tap->mainloop);
            teardownTapPulse(tap);
            delete tap;
            return 0;
        }
        gPa.mainloopWait(tap->mainloop);
    }

    SampleSpec spec = {3 /* PA_SAMPLE_S16LE */, 48000, 2};
    tap->stream = gPa.streamNew(tap->ctx, "game sound", &spec, nullptr);
    if (!tap->stream) {
        int err = gPa.contextErrno(tap->ctx);
        setError(std::string("pa_stream_new failed: ") + gPa.strError(err));
        gPa.mainloopUnlock(tap->mainloop);
        teardownTapPulse(tap);
        delete tap;
        return 0;
    }

    gPa.streamSetStateCallback(tap->stream, streamStateCb, tap);
    gPa.streamSetReadCallback(tap->stream, streamReadCb, tap);

    BufferAttr attr;
    attr.maxlength = attr.tlength = attr.prebuf = attr.minreq = static_cast<uint32_t>(-1);
    attr.fragsize = 4096;  // 1024 frames: ~21 ms per fragment
    if (gPa.streamConnectRecord(tap->stream, device.c_str(), &attr, PA_STREAM_ADJUST_LATENCY) < 0) {
        int err = gPa.contextErrno(tap->ctx);
        setError(std::string("pa_stream_connect_record(") + device + ") failed: " + gPa.strError(err));
        gPa.mainloopUnlock(tap->mainloop);
        teardownTapPulse(tap);
        delete tap;
        return 0;
    }

    while (true) {
        int st = gPa.streamGetState(tap->stream);
        if (st == PA_STREAM_READY) break;
        if (st == PA_STREAM_FAILED || st == PA_STREAM_TERMINATED) {
            int err = gPa.contextErrno(tap->ctx);
            setError(std::string("record stream(") + device + ") failed: " + gPa.strError(err));
            gPa.mainloopUnlock(tap->mainloop);
            teardownTapPulse(tap);
            delete tap;
            return 0;
        }
        gPa.mainloopWait(tap->mainloop);
    }

    gPa.mainloopUnlock(tap->mainloop);
    return reinterpret_cast<jlong>(tap);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_orion_emu_xenvironment_components_PulseAudioComponent_nativeReadTap(JNIEnv *env, jclass, jlong handle, jbyteArray buffer, jint length) {
    auto *tap = reinterpret_cast<Tap *>(handle);
    if (!tap || length <= 0) return -1;
    uint8_t chunk[8192];
    int maxRead = std::min<int>(length, sizeof(chunk)) & ~3;
    if (maxRead <= 0) return -1;

    int copyLen = -1;
    bool shouldDelete = false;
    {
        std::unique_lock<std::mutex> lock(tap->qMutex);
        if (tap->closing) {
            return -1;
        }
        tap->inRead = true;
        tap->qCv.wait(lock, [&] {
            return tap->closing || tap->ended || tap->queue.size() >= 4;
        });

        if (!tap->closing && tap->queue.size() >= 4) {
            copyLen = static_cast<int>(std::min<size_t>(tap->queue.size(), static_cast<size_t>(maxRead)) & ~size_t(3));
            memcpy(chunk, tap->queue.data(), static_cast<size_t>(copyLen));
            tap->queue.erase(tap->queue.begin(), tap->queue.begin() + copyLen);
        } else if (tap->ended && !tap->closing) {
            setError("PulseAudio monitor stream ended");
        }
        tap->inRead = false;
        if (tap->freeOnExit) shouldDelete = true;
    }

    if (shouldDelete) {
        delete tap;
        return -1;
    }
    if (copyLen <= 0) return -1;
    env->SetByteArrayRegion(buffer, 0, copyLen, reinterpret_cast<const jbyte *>(chunk));
    return copyLen;
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_emu_xenvironment_components_PulseAudioComponent_nativeCloseTap(JNIEnv *, jclass, jlong handle) {
    auto *tap = reinterpret_cast<Tap *>(handle);
    if (!tap) return;
    {
        std::lock_guard<std::mutex> lock(tap->qMutex);
        tap->closing = true;
        tap->qCv.notify_all();
    }
    teardownTapPulse(tap);
    bool shouldDelete = false;
    {
        std::lock_guard<std::mutex> lock(tap->qMutex);
        if (!tap->inRead) shouldDelete = true;
        else tap->freeOnExit = true;
    }
    if (shouldDelete) delete tap;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_orion_emu_xenvironment_components_PulseAudioComponent_nativeLastError(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> g(gLock);
    return env->NewStringUTF(gError.c_str());
}

// ---- DirectAudio / AAudio LD_PRELOAD tap server (AF_UNIX stream socket) ----

namespace {
struct SocketTap {
    std::mutex m;
    int serverFd = -1;
    int clientFd = -1;
    std::string path;
    std::atomic_bool closed{false};
    bool inRead = false;
    bool freeOnExit = false;
};

std::mutex gSockErrLock;
std::string gSockError;

void setSockError(const std::string &err) {
    std::lock_guard<std::mutex> g(gSockErrLock);
    gSockError = err;
    __android_log_print(ANDROID_LOG_WARN, "DirectAudioTap", "%s", err.c_str());
}
}  // namespace

extern "C" JNIEXPORT jlong JNICALL
Java_com_orion_emu_widget_DirectAudioTap_nativeOpenSocketTap(JNIEnv *env, jclass, jstring jpath) {
    std::string path = toString(env, jpath);
    if (path.empty() || path.size() >= sizeof(sockaddr_un::sun_path)) {
        setSockError("invalid audio tap socket path");
        return 0;
    }
    unlink(path.c_str());
    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) {
        setSockError(std::string("socket() failed: ") + strerror(errno));
        return 0;
    }
    struct sockaddr_un addr{};
    addr.sun_family = AF_UNIX;
    memcpy(addr.sun_path, path.c_str(), path.size() + 1);
    if (bind(fd, reinterpret_cast<struct sockaddr *>(&addr), sizeof(addr)) < 0) {
        setSockError(std::string("bind(") + path + ") failed: " + strerror(errno));
        close(fd);
        return 0;
    }
    if (listen(fd, 2) < 0) {
        setSockError(std::string("listen() failed: ") + strerror(errno));
        close(fd);
        unlink(path.c_str());
        return 0;
    }
    auto *tap = new SocketTap();
    tap->serverFd = fd;
    tap->path = path;
    return reinterpret_cast<jlong>(tap);
}

extern "C" JNIEXPORT jint JNICALL
Java_com_orion_emu_widget_DirectAudioTap_nativeReadSocketTap(JNIEnv *env, jclass, jlong handle, jbyteArray buffer, jint length) {
    auto *tap = reinterpret_cast<SocketTap *>(handle);
    if (!tap || length <= 0) return -1;
    uint8_t chunk[8192];
    if (length > (jint) sizeof(chunk)) length = (jint) sizeof(chunk);

    {
        std::lock_guard<std::mutex> g(tap->m);
        if (tap->closed.load() || tap->serverFd < 0) return -1;
        tap->inRead = true;
    }

    int out = -1;
    while (!tap->closed.load()) {
        int client = -1;
        int server = -1;
        {
            std::lock_guard<std::mutex> g(tap->m);
            client = tap->clientFd;
            server = tap->serverFd;
        }
        if (server < 0) break;

        if (client < 0) {
            struct pollfd pfd{server, POLLIN, 0};
            int pr = poll(&pfd, 1, 200);
            if (pr < 0) {
                if (errno == EINTR) continue;
                break;
            }
            if (pr == 0) continue;
            int accepted = accept(server, nullptr, nullptr);
            if (accepted < 0) {
                if (errno == EINTR || errno == EAGAIN) continue;
                break;
            }
            std::lock_guard<std::mutex> g(tap->m);
            if (tap->closed.load()) {
                close(accepted);
                break;
            }
            tap->clientFd = accepted;
            client = accepted;
        }

        struct pollfd pfd{client, POLLIN, 0};
        int pr = poll(&pfd, 1, 200);
        if (pr < 0) {
            if (errno == EINTR) continue;
            break;
        }
        if (pr == 0) continue;

        ssize_t n = recv(client, chunk, (size_t) length, 0);
        if (n > 0) {
            out = (jint) n;
            break;
        }
        if (n < 0 && errno == EINTR) continue;
        // Client disconnected (e.g. game restarted stream); close and wait for reconnect
        std::lock_guard<std::mutex> g(tap->m);
        if (tap->clientFd == client) {
            close(tap->clientFd);
            tap->clientFd = -1;
        }
    }

    if (out > 0) {
        env->SetByteArrayRegion(buffer, 0, out, reinterpret_cast<const jbyte *>(chunk));
    }

    bool doFree = false;
    {
        std::lock_guard<std::mutex> g(tap->m);
        tap->inRead = false;
        if (tap->freeOnExit) doFree = true;
    }
    if (doFree) delete tap;
    return out;
}

extern "C" JNIEXPORT void JNICALL
Java_com_orion_emu_widget_DirectAudioTap_nativeCloseSocketTap(JNIEnv *, jclass, jlong handle) {
    auto *tap = reinterpret_cast<SocketTap *>(handle);
    if (!tap) return;
    bool doFree = false;
    {
        std::lock_guard<std::mutex> g(tap->m);
        tap->closed = true;
        if (tap->clientFd >= 0) {
            shutdown(tap->clientFd, SHUT_RDWR);
            close(tap->clientFd);
            tap->clientFd = -1;
        }
        if (tap->serverFd >= 0) {
            shutdown(tap->serverFd, SHUT_RDWR);
            close(tap->serverFd);
            tap->serverFd = -1;
        }
        if (!tap->path.empty()) unlink(tap->path.c_str());
        if (!tap->inRead) doFree = true;
        else tap->freeOnExit = true;
    }
    if (doFree) delete tap;
}

extern "C" JNIEXPORT jstring JNICALL
Java_com_orion_emu_widget_DirectAudioTap_nativeLastError(JNIEnv *env, jclass) {
    std::lock_guard<std::mutex> g(gSockErrLock);
    return env->NewStringUTF(gSockError.c_str());
}
