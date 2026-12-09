#include <jni.h>
#include <aaudio/AAudio.h>
#include <android/log.h>
#include <android/hardware_buffer.h>
#include <android/native_window_jni.h>
#include <media/NdkImageReader.h>
#include <media/NdkMediaCodec.h>
#include <media/NdkMediaFormat.h>
#include <pthread.h>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <cstring>
#include <mutex>
#include <shared_mutex>
#include <string>
#include <thread>
#include <vector>

extern "C" {
#include "dnssd.h"
#include "logger.h"
#include "raop.h"
}

#define TAG "AirPlayNative"
#define LOGD(...) __android_log_print(ANDROID_LOG_DEBUG, TAG, __VA_ARGS__)
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

// Must match NativeAirPlay.kt
enum Event {
    EVENT_CLIENT = 1,
    EVENT_MIRROR_START = 2,
    EVENT_MIRROR_STOP = 3,
    EVENT_VIDEO_SIZE = 4,
    EVENT_DISCONNECTED = 5,
};

constexpr int MISSED_FEEDBACK_LIMIT_SECONDS = 15;

JavaVM *g_vm = nullptr;
pthread_key_t g_detach_key;
std::mutex g_listener_mutex;
jobject g_listener = nullptr;
jmethodID g_on_event = nullptr;

JNIEnv *env_for_current_thread() {
    JNIEnv *env = nullptr;
    if (g_vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) == JNI_OK) return env;
    if (g_vm->AttachCurrentThread(&env, nullptr) != JNI_OK) return nullptr;
    pthread_setspecific(g_detach_key, env);
    return env;
}

// Text goes up as raw UTF-8 bytes: NewStringUTF aborts on 4-byte sequences such as emoji in device names.
void post_event(int type, int a = 0, int b = 0, const char *text = nullptr) {
    std::lock_guard<std::mutex> lock(g_listener_mutex);
    if (!g_listener) return;
    JNIEnv *env = env_for_current_thread();
    if (!env) return;
    jbyteArray bytes = nullptr;
    if (text) {
        jsize len = static_cast<jsize>(strlen(text));
        bytes = env->NewByteArray(len);
        env->SetByteArrayRegion(bytes, 0, len, reinterpret_cast<const jbyte *>(text));
    }
    env->CallVoidMethod(g_listener, g_on_event, type, a, b, bytes);
    if (env->ExceptionCheck()) env->ExceptionClear();
    if (bytes) env->DeleteLocalRef(bytes);
}

bool contains_parameter_sets(const uint8_t *data, int len, bool h265) {
    for (int i = 0; i + 4 < len; i++) {
        if (data[i] == 0 && data[i + 1] == 0 && data[i + 2] == 0 && data[i + 3] == 1) {
            uint8_t header = data[i + 4];
            int type = h265 ? (header >> 1) & 0x3f : header & 0x1f;
            if ((!h265 && type == 7) || (h265 && type == 33)) return true;
            i += 3;
        }
    }
    return false;
}

class VideoRenderer {
public:
    // Moves the picture to another surface (full-screen view, floating window, or none) without
    // restarting the decoder, so the switch doesn't wait for the iPhone's next keyframe.
    void set_window(ANativeWindow *window) {
        std::unique_lock<std::shared_mutex> lock(rw_);
        ANativeWindow *old = window_;
        window_ = window;
        if (codec_) {
            ANativeWindow *target = output_window_locked();
            if (!target || AMediaCodec_setOutputSurface(codec_, target) != AMEDIA_OK) {
                LOGW("could not switch decoder output surface; restarting decoder");
                release_codec_locked();
            }
        }
        if (!codec_ && !keyframe_.empty() && create_codec_locked()) {
            queue_locked(keyframe_.data(), static_cast<int>(keyframe_.size()), 0);
            resync_ = false;
        }
        if (old) ANativeWindow_release(old);
    }

    void set_codec(bool h265) {
        std::unique_lock<std::shared_mutex> lock(rw_);
        if (h265 != h265_) {
            release_codec_locked();
            h265_ = h265;
            keyframe_.clear();
        }
    }

    // Called only from the mirror receive thread.
    void render(const uint8_t *data, int len, int64_t pts_us) {
        bool has_params = contains_parameter_sets(data, len, h265_);
        if (has_params) {
            std::unique_lock<std::shared_mutex> lock(rw_);
            keyframe_.assign(data, data + len);
        }

        bool needs_codec;
        {
            std::shared_lock<std::shared_mutex> lock(rw_);
            needs_codec = codec_ == nullptr || resync_;
        }
        if (needs_codec) {
            std::unique_lock<std::shared_mutex> lock(rw_);
            if (!codec_ && !create_codec_locked()) return;
            // A fresh or flushed decoder needs SPS/PPS + IDR before any delta frame.
            if (resync_ && !has_params) {
                if (keyframe_.empty()) return;
                queue_locked(keyframe_.data(), static_cast<int>(keyframe_.size()), pts_us);
            }
            resync_ = false;
        }
        std::shared_lock<std::shared_mutex> lock(rw_);
        if (codec_) queue_locked(data, len, pts_us);
    }

    // Runs on its own thread so the last frame is shown even when the sender goes quiet.
    void drain_once() {
        std::shared_lock<std::shared_mutex> lock(rw_);
        if (!codec_) {
            lock.unlock();
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
            return;
        }
        AMediaCodecBufferInfo info;
        ssize_t index = AMediaCodec_dequeueOutputBuffer(codec_, &info, 10000);
        if (index >= 0) {
            // With no visible surface the frame is decoded (keeping the reference chain intact) but not shown.
            AMediaCodec_releaseOutputBuffer(codec_, index, info.size > 0 && window_ != nullptr);
        } else if (index == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
            report_output_size_locked();
        }
    }

    void flush() {
        std::unique_lock<std::shared_mutex> lock(rw_);
        if (codec_) {
            AMediaCodec_flush(codec_);
            resync_ = true;
        }
    }

    void stop() {
        std::unique_lock<std::shared_mutex> lock(rw_);
        release_codec_locked();
        keyframe_.clear();
    }

private:
    // While nothing is on screen the decoder outputs to an invisible placeholder surface, so it
    // keeps running and can be pointed at a real surface later with setOutputSurface.
    ANativeWindow *output_window_locked() {
        if (window_) return window_;
        if (!placeholder_) {
            if (AImageReader_newWithUsage(1920, 1080, AIMAGE_FORMAT_PRIVATE, AHARDWAREBUFFER_USAGE_GPU_SAMPLED_IMAGE,
                                          2, &placeholder_) != AMEDIA_OK) {
                placeholder_ = nullptr;
                return nullptr;
            }
        }
        ANativeWindow *window = nullptr;
        AImageReader_getWindow(placeholder_, &window);
        return window;
    }

    bool create_codec_locked() {
        ANativeWindow *target = output_window_locked();
        if (!target) return false;
        const char *mime = h265_ ? "video/hevc" : "video/avc";
        codec_ = AMediaCodec_createDecoderByType(mime);
        if (!codec_) {
            LOGE("no decoder for %s", mime);
            return false;
        }
        // Some TV-box decoders reject the adaptive-playback size hints, so retry without them.
        for (int attempt = 0; attempt < 2; attempt++) {
            AMediaFormat *format = AMediaFormat_new();
            AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, mime);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_WIDTH, 1920);
            AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_HEIGHT, 1080);
            if (attempt == 0) {
                AMediaFormat_setInt32(format, "max-width", 1920);
                AMediaFormat_setInt32(format, "max-height", 1920);
                AMediaFormat_setInt32(format, "low-latency", 1);
                AMediaFormat_setInt32(format, "priority", 0);
            }
            media_status_t status = AMediaCodec_configure(codec_, format, target, nullptr, 0);
            AMediaFormat_delete(format);
            if (status == AMEDIA_OK && AMediaCodec_start(codec_) == AMEDIA_OK) {
                LOGI("video decoder started (%s)", mime);
                resync_ = true;
                return true;
            }
            LOGW("video decoder configure attempt %d failed (%d)", attempt, status);
            AMediaCodec_delete(codec_);
            codec_ = AMediaCodec_createDecoderByType(mime);
            if (!codec_) return false;
        }
        AMediaCodec_delete(codec_);
        codec_ = nullptr;
        return false;
    }

    void release_codec_locked() {
        if (codec_) {
            AMediaCodec_stop(codec_);
            AMediaCodec_delete(codec_);
            codec_ = nullptr;
        }
    }

    void queue_locked(const uint8_t *data, int len, int64_t pts_us) {
        ssize_t index = AMediaCodec_dequeueInputBuffer(codec_, 50000);
        if (index < 0) {
            LOGW("video decoder busy, dropping frame");
            return;
        }
        size_t capacity = 0;
        uint8_t *buffer = AMediaCodec_getInputBuffer(codec_, index, &capacity);
        if (!buffer || static_cast<size_t>(len) > capacity) {
            LOGW("video frame of %d bytes exceeds input buffer (%zu)", len, capacity);
            AMediaCodec_queueInputBuffer(codec_, index, 0, 0, pts_us, 0);
            return;
        }
        memcpy(buffer, data, len);
        AMediaCodec_queueInputBuffer(codec_, index, 0, len, pts_us, 0);
    }

    void report_output_size_locked() {
        AMediaFormat *format = AMediaCodec_getOutputFormat(codec_);
        int32_t width = 0, height = 0, left = 0, right = -1, top = 0, bottom = -1;
        AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_WIDTH, &width);
        AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_HEIGHT, &height);
        if (AMediaFormat_getInt32(format, "crop-left", &left) &&
            AMediaFormat_getInt32(format, "crop-right", &right) &&
            AMediaFormat_getInt32(format, "crop-top", &top) &&
            AMediaFormat_getInt32(format, "crop-bottom", &bottom)) {
            width = right - left + 1;
            height = bottom - top + 1;
        }
        AMediaFormat_delete(format);
        LOGI("video size %dx%d", width, height);
        if (width > 0 && height > 0) post_event(EVENT_VIDEO_SIZE, width, height);
    }

    std::shared_mutex rw_;
    ANativeWindow *window_ = nullptr;
    AImageReader *placeholder_ = nullptr;  // lives for the whole process
    AMediaCodec *codec_ = nullptr;
    bool h265_ = false;
    bool resync_ = true;
    std::vector<uint8_t> keyframe_;
};

class AudioRenderer {
public:
    void start(unsigned char ct) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (codec_ && ct == ct_) return;
        release_locked();
        ct_ = ct;

        const char *mime = nullptr;
        std::vector<uint8_t> csd;
        switch (ct) {
        case 8:  // AAC-ELD 44100/2, 480 samples per frame: used for screen mirroring
            mime = "audio/mp4a-latm";
            csd = {0xf8, 0xe8, 0x50, 0x00};
            break;
        case 4:  // AAC-LC 44100/2
            mime = "audio/mp4a-latm";
            csd = {0x12, 0x10};
            break;
        case 2:  // ALAC 44100/16/2: AirPlay audio-only; few Android devices ship a decoder
            mime = "audio/alac";
            csd = {0x00, 0x00, 0x00, 0x24, 0x61, 0x6c, 0x61, 0x63, 0x00, 0x00, 0x00, 0x00,
                   0x00, 0x00, 0x01, 0x60, 0x00, 0x10, 0x28, 0x0a, 0x0e, 0x02, 0x00, 0xff,
                   0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xac, 0x44};
            break;
        default:
            LOGW("unsupported audio compression type %d", ct);
            return;
        }

        codec_ = AMediaCodec_createDecoderByType(mime);
        if (!codec_) {
            LOGW("no audio decoder for %s (ct=%d): audio disabled", mime, ct);
            return;
        }
        AMediaFormat *format = AMediaFormat_new();
        AMediaFormat_setString(format, AMEDIAFORMAT_KEY_MIME, mime);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_SAMPLE_RATE, 44100);
        AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_CHANNEL_COUNT, 2);
        AMediaFormat_setBuffer(format, "csd-0", csd.data(), csd.size());
        if (ct == 8) AMediaFormat_setInt32(format, AMEDIAFORMAT_KEY_AAC_PROFILE, 39);
        media_status_t status = AMediaCodec_configure(codec_, format, nullptr, nullptr, 0);
        AMediaFormat_delete(format);
        if (status != AMEDIA_OK || AMediaCodec_start(codec_) != AMEDIA_OK) {
            LOGW("audio decoder for ct=%d failed to start (%d)", ct, status);
            AMediaCodec_delete(codec_);
            codec_ = nullptr;
            return;
        }
        open_stream_locked(44100, 2);
        LOGI("audio decoder started (ct=%d)", ct);
    }

    void render(const uint8_t *data, int len) {
        std::lock_guard<std::mutex> lock(mutex_);
        if (!codec_ || len <= 0) return;
        ssize_t index = AMediaCodec_dequeueInputBuffer(codec_, 10000);
        if (index >= 0) {
            size_t capacity = 0;
            uint8_t *buffer = AMediaCodec_getInputBuffer(codec_, index, &capacity);
            if (buffer && static_cast<size_t>(len) <= capacity) {
                memcpy(buffer, data, len);
                AMediaCodec_queueInputBuffer(codec_, index, 0, len, 0, 0);
            } else {
                AMediaCodec_queueInputBuffer(codec_, index, 0, 0, 0, 0);
            }
        }
        for (;;) {
            AMediaCodecBufferInfo info;
            ssize_t out = AMediaCodec_dequeueOutputBuffer(codec_, &info, 0);
            if (out >= 0) {
                size_t size = 0;
                uint8_t *pcm = AMediaCodec_getOutputBuffer(codec_, out, &size);
                if (pcm && info.size > 0 && stream_) {
                    write_pcm_locked(reinterpret_cast<int16_t *>(pcm + info.offset), info.size);
                }
                AMediaCodec_releaseOutputBuffer(codec_, out, false);
            } else if (out == AMEDIACODEC_INFO_OUTPUT_FORMAT_CHANGED) {
                AMediaFormat *format = AMediaCodec_getOutputFormat(codec_);
                int32_t rate = 44100, channels = 2;
                AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_SAMPLE_RATE, &rate);
                AMediaFormat_getInt32(format, AMEDIAFORMAT_KEY_CHANNEL_COUNT, &channels);
                AMediaFormat_delete(format);
                if (rate != rate_ || channels != channels_) open_stream_locked(rate, channels);
            } else if (out != AMEDIACODEC_INFO_OUTPUT_BUFFERS_CHANGED) {
                break;
            }
        }
    }

    void flush() {
        std::lock_guard<std::mutex> lock(mutex_);
        if (codec_) AMediaCodec_flush(codec_);
    }

    // AirPlay volume is in dB from -30 (quietest) to 0, with -144 meaning mute.
    void set_volume(float db) {
        gain_ = (db <= -144.0f) ? 0.0f : std::pow(10.0f, std::max(-30.0f, std::min(0.0f, db)) / 20.0f);
        volume_db_ = db;
    }

    double volume_db() const { return volume_db_; }

    void stop() {
        std::lock_guard<std::mutex> lock(mutex_);
        release_locked();
    }

private:
    void open_stream_locked(int rate, int channels) {
        close_stream_locked();
        AAudioStreamBuilder *builder = nullptr;
        if (AAudio_createStreamBuilder(&builder) != AAUDIO_OK) return;
        AAudioStreamBuilder_setSampleRate(builder, rate);
        AAudioStreamBuilder_setChannelCount(builder, channels);
        AAudioStreamBuilder_setFormat(builder, AAUDIO_FORMAT_PCM_I16);
        AAudioStreamBuilder_setPerformanceMode(builder, AAUDIO_PERFORMANCE_MODE_LOW_LATENCY);
        if (AAudioStreamBuilder_openStream(builder, &stream_) == AAUDIO_OK) {
            AAudioStream_requestStart(stream_);
            rate_ = rate;
            channels_ = channels;
        } else {
            stream_ = nullptr;
            LOGE("could not open audio output stream");
        }
        AAudioStreamBuilder_delete(builder);
    }

    void write_pcm_locked(int16_t *samples, int32_t bytes) {
        int32_t sample_count = bytes / static_cast<int32_t>(sizeof(int16_t));
        float gain = gain_;
        if (gain < 0.999f) {
            for (int32_t i = 0; i < sample_count; i++) samples[i] = static_cast<int16_t>(samples[i] * gain);
        }
        int32_t frames = sample_count / channels_;
        aaudio_result_t written = AAudioStream_write(stream_, samples, frames, 50 * 1000000LL);
        if (written < 0) {
            LOGW("audio write failed (%d): reopening stream", written);
            open_stream_locked(rate_, channels_);
        }
    }

    void close_stream_locked() {
        if (stream_) {
            AAudioStream_requestStop(stream_);
            AAudioStream_close(stream_);
            stream_ = nullptr;
        }
    }

    void release_locked() {
        if (codec_) {
            AMediaCodec_stop(codec_);
            AMediaCodec_delete(codec_);
            codec_ = nullptr;
        }
        close_stream_locked();
        ct_ = 0;
    }

    std::mutex mutex_;
    AMediaCodec *codec_ = nullptr;
    AAudioStream *stream_ = nullptr;
    unsigned char ct_ = 0;
    int32_t rate_ = 44100;
    int32_t channels_ = 2;
    std::atomic<float> gain_{1.0f};
    std::atomic<double> volume_db_{0.0};
};

VideoRenderer g_video;
AudioRenderer g_audio;

std::mutex g_server_mutex;
raop_t *g_raop = nullptr;
dnssd_t *g_dnssd = nullptr;
std::atomic<bool> g_running{false};
std::atomic<bool> g_reset_httpd{false};
std::atomic<int> g_open_connections{0};
std::atomic<int> g_missed_feedback{0};
std::thread g_housekeeping_thread;
std::thread g_video_output_thread;

// --- UxPlay callbacks ---

void cb_conn_init(void *) {
    g_open_connections++;
}

void cb_conn_destroy(void *) {
    if (--g_open_connections <= 0) {
        g_open_connections = 0;
        g_audio.stop();
        post_event(EVENT_DISCONNECTED);
    }
}

void cb_conn_feedback(void *) {
    g_missed_feedback = 0;
}

void cb_conn_reset(void *, int reason) {
    LOGI("connection reset requested (reason %d)", reason);
    g_reset_httpd = true;
}

void cb_report_client_request(void *, char *deviceid, char *model, char *name, bool *admit) {
    LOGI("connection request from %s (%s), deviceID %s", name ? name : "?", model ? model : "?",
         deviceid ? deviceid : "?");
    *admit = true;
    post_event(EVENT_CLIENT, 0, 0, name ? name : (model ? model : "iPhone"));
}

void cb_video_process(void *, raop_ntp_t *, video_decode_struct *data) {
    g_video.render(data->data, data->data_len, static_cast<int64_t>(data->ntp_time_remote / 1000));
}

int cb_video_set_codec_and_size(void *, video_codec_t codec, unsigned short, unsigned short, unsigned short,
                                unsigned short, unsigned short width, unsigned short height) {
    LOGI("video codec %s, %ux%u", codec == VIDEO_CODEC_H265 ? "H265" : "H264", width, height);
    g_video.set_codec(codec == VIDEO_CODEC_H265);
    return 0;
}

void cb_video_reset(void *, reset_type_t type) {
    LOGI("video reset (type %d)", type);
    g_video.stop();
    post_event(EVENT_MIRROR_STOP);
}

void cb_mirror_video_running(void *, bool running) {
    post_event(running ? EVENT_MIRROR_START : EVENT_MIRROR_STOP);
}

void cb_video_flush(void *) { g_video.flush(); }
void cb_video_pause(void *) {}
void cb_video_resume(void *) {}

void cb_audio_get_format(void *, unsigned char *ct, unsigned short *spf, bool *using_screen, bool *is_media,
                         uint64_t *) {
    LOGI("audio format ct=%d spf=%d screen=%d media=%d", *ct, *spf, *using_screen, *is_media);
    g_audio.start(*ct);
}

void cb_audio_process(void *, raop_ntp_t *, audio_decode_struct *data) {
    g_audio.render(data->data, data->data_len);
}

void cb_audio_flush(void *) { g_audio.flush(); }
double cb_audio_set_client_volume(void *) { return g_audio.volume_db(); }
void cb_audio_set_volume(void *, float volume) { g_audio.set_volume(volume); }
void cb_audio_set_metadata(void *, const void *, int) {}
void cb_audio_set_coverart(void *, const void *, int) {}
void cb_audio_stop_coverart_rendering(void *) {}
void cb_audio_set_progress(void *, uint32_t *, uint32_t *, uint32_t *) {}
void cb_audio_remote_control_id(void *, const char *, const char *) {}
void cb_export_dacp(void *, const char *, const char *) {}
void cb_display_pin(void *, char *pin) { LOGI("PIN requested: %s", pin); }
void cb_register_client(void *, const char *, const char *, const char *) {}
bool cb_check_register(void *, const char *) { return true; }
void cb_get_custom_profile(void *, const char **profile) { *profile = nullptr; }

const char *cb_passwd(void *, int *len) {
    *len = 0;  // no access control
    return nullptr;
}

// HLS ("AirPlay video" from apps like YouTube) is not advertised, but the library calls these without checks.
void cb_on_video_play(void *, const char *, const float) {}
void cb_on_video_scrub(void *, const float) {}
void cb_on_video_rate(void *, const float) {}
void cb_on_video_stop(void *) {}
float cb_on_video_playlist_remove(void *) { return 0.0f; }
void cb_on_video_acquire_playback_info(void *, playback_info_t *info) {
    info->position = -1.0;
    info->duration = -1.0;
}

void cb_log(void *, int level, const char *msg) {
    switch (level) {
    case LOGGER_ERR: LOGE("%s", msg); break;
    case LOGGER_WARNING: LOGW("%s", msg); break;
    case LOGGER_DEBUG: LOGD("%s", msg); break;
    default: LOGI("%s", msg); break;
    }
}

// Mirrors uxplay.cpp's main loop: drop the session when heartbeats stop, and restart the
// HTTP server when the library asks for a reset.
void housekeeping_loop() {
    int ticks = 0;
    while (g_running) {
        std::this_thread::sleep_for(std::chrono::milliseconds(100));
        if (++ticks % 10 == 0) {
            if (g_open_connections > 0) {
                if (++g_missed_feedback > MISSED_FEEDBACK_LIMIT_SECONDS) {
                    LOGW("no heartbeat from client for %d s: dropping connection", MISSED_FEEDBACK_LIMIT_SECONDS);
                    g_reset_httpd = true;
                }
            } else {
                g_missed_feedback = 0;
            }
        }
        if (g_reset_httpd.exchange(false)) {
            std::lock_guard<std::mutex> lock(g_server_mutex);
            if (!g_raop) continue;
            raop_stop_httpd(g_raop);
            g_video.stop();
            g_audio.stop();
            raop_remove_known_connections(g_raop);
            unsigned short port = raop_get_port(g_raop);
            raop_start_httpd(g_raop, &port);
            raop_set_port(g_raop, port);
            g_missed_feedback = 0;
            post_event(EVENT_DISCONNECTED);
        }
    }
}

void video_output_loop() {
    while (g_running) g_video.drain_once();
}

bool parse_mac(const std::string &mac, std::vector<char> &out) {
    out.clear();
    unsigned int b[6];
    if (sscanf(mac.c_str(), "%2x:%2x:%2x:%2x:%2x:%2x", &b[0], &b[1], &b[2], &b[3], &b[4], &b[5]) != 6) return false;
    for (unsigned int v : b) out.push_back(static_cast<char>(v));
    return true;
}

void set_airplay_features(dnssd_t *dnssd) {
    // Same feature set as uxplay.cpp's defaults (no HLS, no H.265, no legacy pairing).
    static const int on_bits[] = {1, 2, 5, 6, 7, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22, 25, 28, 30};
    for (int bit = 0; bit < 62; bit++) dnssd_set_airplay_features(dnssd, bit, 0);
    for (int bit : on_bits) dnssd_set_airplay_features(dnssd, bit, 1);
}

std::string jstring_to_string(JNIEnv *env, jstring s) {
    const char *chars = env->GetStringUTFChars(s, nullptr);
    std::string out(chars);
    env->ReleaseStringUTFChars(s, chars);
    return out;
}

void stop_server_locked() {
    if (g_raop) {
        raop_destroy(g_raop);
        g_raop = nullptr;
    }
    if (g_dnssd) {
        dnssd_destroy(g_dnssd);
        g_dnssd = nullptr;
    }
}

}  // namespace

extern "C" JNIEXPORT jint JNI_OnLoad(JavaVM *vm, void *) {
    g_vm = vm;
    pthread_key_create(&g_detach_key, [](void *) { g_vm->DetachCurrentThread(); });
    ntp_global_init();
    return JNI_VERSION_1_6;
}

extern "C" JNIEXPORT jint JNICALL
Java_com_airplayreceiver_airplay_NativeAirPlay_nativeStart(JNIEnv *env, jobject thiz, jstring jname, jstring jmac,
                                                          jstring jkeyfile, jint width, jint height, jint fps) {
    std::lock_guard<std::mutex> lock(g_server_mutex);
    if (g_raop) return -1;

    std::string name = jstring_to_string(env, jname);
    std::string mac = jstring_to_string(env, jmac);
    std::string keyfile = jstring_to_string(env, jkeyfile);
    std::vector<char> hw_addr;
    if (!parse_mac(mac, hw_addr)) {
        LOGE("invalid MAC address %s", mac.c_str());
        return -2;
    }

    {
        std::lock_guard<std::mutex> listener_lock(g_listener_mutex);
        g_listener = env->NewGlobalRef(thiz);
        jclass cls = env->GetObjectClass(thiz);
        g_on_event = env->GetMethodID(cls, "onNativeEvent", "(III[B)V");
        env->DeleteLocalRef(cls);
    }

    int error = 0;
    g_dnssd = dnssd_init(name.c_str(), static_cast<int>(name.size()), hw_addr.data(),
                         static_cast<int>(hw_addr.size()), 0, &error);
    if (error || !g_dnssd) {
        LOGE("dnssd_init failed (%d)", error);
        g_dnssd = nullptr;
        return -3;
    }
    set_airplay_features(g_dnssd);

    raop_callbacks_t cbs;
    memset(&cbs, 0, sizeof(cbs));
    cbs.conn_init = cb_conn_init;
    cbs.conn_destroy = cb_conn_destroy;
    cbs.conn_reset = cb_conn_reset;
    cbs.conn_feedback = cb_conn_feedback;
    cbs.audio_process = cb_audio_process;
    cbs.video_process = cb_video_process;
    cbs.audio_flush = cb_audio_flush;
    cbs.video_flush = cb_video_flush;
    cbs.video_pause = cb_video_pause;
    cbs.video_resume = cb_video_resume;
    cbs.audio_set_client_volume = cb_audio_set_client_volume;
    cbs.audio_set_volume = cb_audio_set_volume;
    cbs.audio_get_format = cb_audio_get_format;
    cbs.audio_set_metadata = cb_audio_set_metadata;
    cbs.audio_set_coverart = cb_audio_set_coverart;
    cbs.audio_stop_coverart_rendering = cb_audio_stop_coverart_rendering;
    cbs.audio_set_progress = cb_audio_set_progress;
    cbs.audio_remote_control_id = cb_audio_remote_control_id;
    cbs.report_client_request = cb_report_client_request;
    cbs.display_pin = cb_display_pin;
    cbs.register_client = cb_register_client;
    cbs.check_register = cb_check_register;
    cbs.passwd = cb_passwd;
    cbs.export_dacp = cb_export_dacp;
    cbs.video_reset = cb_video_reset;
    cbs.video_set_codec_and_size = cb_video_set_codec_and_size;
    cbs.mirror_video_running = cb_mirror_video_running;
    cbs.get_custom_profile = cb_get_custom_profile;
    cbs.on_video_play = cb_on_video_play;
    cbs.on_video_scrub = cb_on_video_scrub;
    cbs.on_video_rate = cb_on_video_rate;
    cbs.on_video_stop = cb_on_video_stop;
    cbs.on_video_playlist_remove = cb_on_video_playlist_remove;
    cbs.on_video_acquire_playback_info = cb_on_video_acquire_playback_info;

    g_raop = raop_init(&cbs);
    if (!g_raop) {
        LOGE("raop_init failed");
        stop_server_locked();
        return -4;
    }
    raop_set_log_callback(g_raop, cb_log, nullptr);
    raop_set_log_level(g_raop, LOGGER_INFO);
    if (raop_init2(g_raop, 1, mac.c_str(), keyfile.c_str())) {
        LOGE("raop_init2 failed");
        free(g_raop);
        g_raop = nullptr;
        stop_server_locked();
        return -5;
    }
    raop_set_plist(g_raop, "width", width);
    raop_set_plist(g_raop, "height", height);
    raop_set_plist(g_raop, "refreshRate", fps);
    raop_set_plist(g_raop, "maxFPS", fps);

    unsigned short tcp[2] = {0, 0};
    unsigned short udp[3] = {0, 0, 0};
    raop_set_tcp_ports(g_raop, tcp);
    raop_set_udp_ports(g_raop, udp);

    unsigned short port = raop_get_port(g_raop);
    if (raop_start_httpd(g_raop, &port) < 0) {
        LOGE("could not start the AirPlay server");
        stop_server_locked();
        return -6;
    }
    raop_set_port(g_raop, port);
    raop_set_dnssd(g_raop, g_dnssd);

    if (dnssd_register_raop(g_dnssd, port) || dnssd_register_airplay(g_dnssd, port)) {
        LOGE("could not build service records");
        stop_server_locked();
        return -7;
    }

    g_running = true;
    g_reset_httpd = false;
    g_open_connections = 0;
    g_missed_feedback = 0;
    g_housekeeping_thread = std::thread(housekeeping_loop);
    g_video_output_thread = std::thread(video_output_loop);
    LOGI("AirPlay server \"%s\" listening on port %u", name.c_str(), port);
    return port;
}

extern "C" JNIEXPORT void JNICALL
Java_com_airplayreceiver_airplay_NativeAirPlay_nativeStop(JNIEnv *env, jobject) {
    g_running = false;
    if (g_housekeeping_thread.joinable()) g_housekeeping_thread.join();
    if (g_video_output_thread.joinable()) g_video_output_thread.join();
    {
        std::lock_guard<std::mutex> lock(g_server_mutex);
        stop_server_locked();
    }
    g_video.stop();
    g_audio.stop();
    std::lock_guard<std::mutex> listener_lock(g_listener_mutex);
    if (g_listener) {
        env->DeleteGlobalRef(g_listener);
        g_listener = nullptr;
    }
}

extern "C" JNIEXPORT void JNICALL
Java_com_airplayreceiver_airplay_NativeAirPlay_nativeSetSurface(JNIEnv *env, jobject, jobject surface) {
    g_video.set_window(surface ? ANativeWindow_fromSurface(env, surface) : nullptr);
}

// Drops the current iPhone session (the same reset used when heartbeats stop).
extern "C" JNIEXPORT void JNICALL
Java_com_airplayreceiver_airplay_NativeAirPlay_nativeDisconnect(JNIEnv *, jobject) {
    if (g_running) g_reset_httpd = true;
}

extern "C" JNIEXPORT jobjectArray JNICALL
Java_com_airplayreceiver_airplay_NativeAirPlay_nativeGetTxt(JNIEnv *env, jobject, jint service) {
    std::vector<std::string> entries;
    {
        std::lock_guard<std::mutex> lock(g_server_mutex);
        if (g_dnssd) {
            int length = 0;
            const char *txt = service == 0 ? dnssd_get_airplay_txt(g_dnssd, &length)
                                           : dnssd_get_raop_txt(g_dnssd, &length);
            int i = 0;
            while (i < length) {
                int entry_len = static_cast<unsigned char>(txt[i++]);
                if (i + entry_len > length) break;
                entries.emplace_back(txt + i, entry_len);
                i += entry_len;
            }
        }
    }
    jclass string_class = env->FindClass("java/lang/String");
    jobjectArray result = env->NewObjectArray(static_cast<jsize>(entries.size()), string_class, nullptr);
    for (size_t i = 0; i < entries.size(); i++) {
        jstring s = env->NewStringUTF(entries[i].c_str());
        env->SetObjectArrayElement(result, static_cast<jsize>(i), s);
        env->DeleteLocalRef(s);
    }
    return result;
}
