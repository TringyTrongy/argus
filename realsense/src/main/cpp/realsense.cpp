// The RealSense camera for Sago: librealsense 2.50 over the file descriptor Android's UsbManager
// gives Sago (the rsusb backend), colour and depth streamed on one thread, drawn into the feed
// screen's two views and kept for a still that Sago describes.
//
// What the Hearsight app learned with a D455 on this phone is kept: the IMU stays off (starting it
// stalled the camera), 30 frames a second with 15 as the fallback, depth is lined up with colour only
// for a still (doing it every frame cost 35-86 ms on the CPU), and a pipeline whose depth comes back
// empty after a USB reset is restarted.

#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <librealsense2/rs.hpp>

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cstring>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#define TAG "SagoRealSense"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

// librealsense's Android backend takes devices from Java through these (src/usbhost/enumerator-usbhost.cpp).
extern "C" void Java_com_intel_realsense_librealsense_DeviceWatcher_nAddUsbDevice(JNIEnv*, jclass, jstring, jint);
extern "C" void Java_com_intel_realsense_librealsense_DeviceWatcher_nRemoveUsbDevice(JNIEnv*, jclass, jint);

namespace {

using Clock = std::chrono::steady_clock;

double secondsSince(Clock::time_point t) { return std::chrono::duration<double>(Clock::now() - t).count(); }

// Depth that stays (almost) empty this long: restart the pipeline, at most once per cooldown, so a
// scene with truly no depth (a hand over the lens) can't loop.
constexpr float kDepthDeadFraction = 0.02f;
constexpr double kDepthDeadSeconds = 2.0;
constexpr double kDepthRestartCooldownSeconds = 10.0;
// No frame for this long while streaming: the camera stalled (the USB link reset, say). The pipeline
// is restarted, and a restart that fails is tried again, this often.
constexpr double kStalledSeconds = 3.0;
constexpr double kRetrySeconds = 3.0;

std::mutex g_ctxMutex;  // the context and its devices
std::unique_ptr<rs2::context> g_ctx;

std::mutex g_pipeMutex;  // start and stop
std::unique_ptr<rs2::pipeline> g_pipe;
rs2::config g_config;
std::thread g_thread;
std::atomic<bool> g_streaming{false};

// A view the pictures are drawn into: the feed screen's two, and the small colour picture beside the
// grille while Sago uses the camera (in the app and the overlay, which can both be up at once).
struct View {
    int id;
    bool depth;
    ANativeWindow* window;
    int width = 0, height = 0;
};
std::mutex g_viewsMutex;
std::vector<View> g_views;
int g_nextViewId = 1;

// The newest frames, for a still and for distances.
std::mutex g_latestMutex;
rs2::frameset g_latest;

std::atomic<float> g_fps{0}, g_centre{0}, g_depthValid{0};
std::atomic<long long> g_frames{0};
std::atomic<bool> g_stalled{false};

bool hasDepthView() {
    std::lock_guard<std::mutex> lock(g_viewsMutex);
    return std::any_of(g_views.begin(), g_views.end(), [](const View& v) { return v.depth; });
}

// Copies an RGBA (4 bytes a pixel) or RGB (3) picture into a view, sizing the window's buffer to the
// picture; the view scales it on screen. Called with g_viewsMutex held.
void draw(View& v, const uint8_t* pixels, int width, int height, int bytesPerPixel) {
    if (v.width != width || v.height != height) {
        if (ANativeWindow_setBuffersGeometry(v.window, width, height, WINDOW_FORMAT_RGBA_8888) != 0) return;
        v.width = width;
        v.height = height;
    }
    ANativeWindow_Buffer buffer;
    if (ANativeWindow_lock(v.window, &buffer, nullptr) != 0) return;
    if (buffer.width >= width && buffer.height >= height) {
        auto* out = static_cast<uint8_t*>(buffer.bits);
        for (int y = 0; y < height; ++y) {
            uint8_t* row = out + static_cast<size_t>(y) * buffer.stride * 4;
            const uint8_t* in = pixels + static_cast<size_t>(y) * width * bytesPerPixel;
            if (bytesPerPixel == 4) {
                std::memcpy(row, in, static_cast<size_t>(width) * 4);
            } else {
                for (int x = 0; x < width; ++x) {
                    row[x * 4] = in[x * 3];
                    row[x * 4 + 1] = in[x * 3 + 1];
                    row[x * 4 + 2] = in[x * 3 + 2];
                    row[x * 4 + 3] = 255;
                }
            }
        }
    }
    ANativeWindow_unlockAndPost(v.window);
}

// Draws a picture into every view of its kind.
void drawAll(bool depth, const uint8_t* pixels, int width, int height, int bytesPerPixel) {
    std::lock_guard<std::mutex> lock(g_viewsMutex);
    for (View& v : g_views)
        if (v.depth == depth) draw(v, pixels, width, height, bytesPerPixel);
}

// The median distance (metres) in a square of depth pixels around (cx, cy), holes left out.
float medianAround(const rs2::depth_frame& depth, int cx, int cy, int radius) {
    const int w = depth.get_width(), h = depth.get_height();
    const auto* z = static_cast<const uint16_t*>(depth.get_data());
    std::vector<uint16_t> v;
    v.reserve((2 * radius + 1) * (2 * radius + 1));
    for (int y = std::max(0, cy - radius); y <= std::min(h - 1, cy + radius); ++y)
        for (int x = std::max(0, cx - radius); x <= std::min(w - 1, cx + radius); ++x)
            if (uint16_t d = z[static_cast<size_t>(y) * w + x]) v.push_back(d);
    if (v.empty()) return 0.0f;
    std::nth_element(v.begin(), v.begin() + v.size() / 2, v.end());
    return v[v.size() / 2] * depth.get_units();
}

// The share of the depth image that has a distance, on a 40x30 grid.
float validFraction(const rs2::depth_frame& depth) {
    const int w = depth.get_width(), h = depth.get_height();
    const auto* z = static_cast<const uint16_t*>(depth.get_data());
    int valid = 0;
    for (int gy = 0; gy < 30; ++gy) {
        const uint16_t* row = z + static_cast<size_t>((gy * h) / 30) * w;
        for (int gx = 0; gx < 40; ++gx)
            if (row[(gx * w) / 40]) ++valid;
    }
    return valid / 1200.0f;
}

void startPipe() {
    g_pipe = std::make_unique<rs2::pipeline>(*g_ctx);
    g_pipe->start(g_config);
}

void forgetLatest() {
    std::lock_guard<std::mutex> lock(g_latestMutex);
    g_latest = rs2::frameset();
}

// Stops and starts the pipeline again; false if it didn't start (the next try comes later).
bool restartPipe() {
    forgetLatest();
    try {
        if (g_pipe) g_pipe->stop();
    } catch (const std::exception& e) {
        LOGW("Stopping for a restart: %s", e.what());
    }
    try {
        startPipe();
        return true;
    } catch (const std::exception& e) {
        LOGE("Restart failed: %s", e.what());
        return false;
    }
}

void streamLoop() {
    LOGI("Stream thread started");
    rs2::colorizer colorizer;
    auto secondStart = Clock::now();
    int framesThisSecond = 0;
    auto lastFrame = Clock::now();
    bool depthDead = false;
    auto depthDeadSince = Clock::now();
    auto lastRestart = Clock::now() - std::chrono::seconds(static_cast<int>(kDepthRestartCooldownSeconds));
    // A restart that failed leaves no running pipeline to wait on: it is tried again until one starts.
    bool broken = false;

    while (g_streaming) {
        if (broken) {
            if (secondsSince(lastRestart) < kRetrySeconds) {
                std::this_thread::sleep_for(std::chrono::milliseconds(100));
                continue;
            }
            lastRestart = Clock::now();
            broken = !restartPipe();
            lastFrame = Clock::now();
            continue;
        }
        rs2::frameset frames;
        bool got = false;
        try {
            got = g_pipe->try_wait_for_frames(&frames, 200);
        } catch (const std::exception& e) {
            LOGE("Waiting for frames failed: %s", e.what());
            std::this_thread::sleep_for(std::chrono::milliseconds(100));
        }
        if (!got) {
            if (secondsSince(lastFrame) > kStalledSeconds) {
                if (!g_stalled) {
                    // An old picture must never pass for what is in front of the camera now.
                    g_stalled = true;
                    g_fps = 0;
                    forgetLatest();
                }
                if (secondsSince(lastRestart) >= kRetrySeconds) {
                    LOGW("No frames for %.1f s: restarting the pipeline", secondsSince(lastFrame));
                    lastRestart = Clock::now();
                    broken = !restartPipe();
                }
            }
            continue;
        }
        lastFrame = Clock::now();
        g_stalled = false;
        try {
            rs2::video_frame color = frames.get_color_frame();
            rs2::depth_frame depth = frames.get_depth_frame();
            {
                std::lock_guard<std::mutex> lock(g_latestMutex);
                g_latest = frames;
            }
            const long long frame = ++g_frames;
            ++framesThisSecond;
            double second = secondsSince(secondStart);
            if (second >= 1.0) {
                g_fps = static_cast<float>(framesThisSecond / second);
                framesThisSecond = 0;
                secondStart = Clock::now();
            }
            if (color) {
                drawAll(false, static_cast<const uint8_t*>(color.get_data()), color.get_width(), color.get_height(), 4);
            }
            if (!depth) continue;
            g_centre = medianAround(depth, depth.get_width() / 2, depth.get_height() / 2, 3);
            if (hasDepthView()) {
                rs2::video_frame painted = colorizer.process(depth);
                drawAll(true, static_cast<const uint8_t*>(painted.get_data()), painted.get_width(), painted.get_height(), 3);
            }
            if (frame % 10 != 0) continue;
            // A USB reset at start can leave depth empty while colour keeps coming (Hearsight saw
            // 0.2-0.5% of pixels with a distance, against 54-81% normally); a restart brings it back.
            float valid = validFraction(depth);
            g_depthValid = valid;
            if (valid >= kDepthDeadFraction) {
                depthDead = false;
                continue;
            }
            if (!depthDead) {
                depthDead = true;
                depthDeadSince = Clock::now();
            }
            if (secondsSince(depthDeadSince) >= kDepthDeadSeconds && secondsSince(lastRestart) >= kDepthRestartCooldownSeconds) {
                LOGW("Depth empty for %.1f s: restarting the pipeline", secondsSince(depthDeadSince));
                lastRestart = Clock::now();
                depthDead = false;
                broken = !restartPipe();
                lastFrame = Clock::now();
            }
        } catch (const std::exception& e) {
            LOGE("Frame failed: %s", e.what());
        }
    }
    LOGI("Stream thread stopped");
}

void stopLocked() {
    if (!g_streaming) return;
    g_streaming = false;
    if (g_thread.joinable()) g_thread.join();
    forgetLatest();
    if (g_pipe) {
        try {
            g_pipe->stop();
        } catch (const std::exception& e) {
            LOGW("Stopping the pipeline: %s", e.what());
        }
        g_pipe.reset();
    }
    g_fps = 0;
    g_stalled = false;
}

// The distances (metres, sorted) in one cell of a grid over a depth image, every 4th pixel.
std::vector<float> cellDistances(const rs2::depth_frame& depth, int col, int row, int cols, int rows) {
    const int w = depth.get_width(), h = depth.get_height();
    const auto* z = static_cast<const uint16_t*>(depth.get_data());
    const float units = depth.get_units();
    std::vector<float> v;
    for (int y = row * h / rows; y < (row + 1) * h / rows; y += 4)
        for (int x = col * w / cols; x < (col + 1) * w / cols; x += 4)
            if (uint16_t d = z[static_cast<size_t>(y) * w + x]) v.push_back(d * units);
    std::sort(v.begin(), v.end());
    return v;
}

}  // namespace

extern "C" {

// Hands librealsense the camera Android opened for Sago. Returns "name|serial|USB|firmware", or ""
// when no camera came of it.
JNIEXPORT jstring JNICALL
Java_dev_sago_realsense_Native_addDevice(JNIEnv* env, jobject, jstring path, jint fd) {
    std::lock_guard<std::mutex> lock(g_ctxMutex);
    try {
        // librealsense logs to logcat itself on Android, under the tag "librs".
        if (!g_ctx) g_ctx = std::make_unique<rs2::context>();
        Java_com_intel_realsense_librealsense_DeviceWatcher_nAddUsbDevice(env, nullptr, path, fd);
        rs2::device_list devices = g_ctx->query_devices();
        if (devices.size() == 0) return env->NewStringUTF("");
        rs2::device d = devices[0];
        auto info = [&](rs2_camera_info i) { return std::string(d.supports(i) ? d.get_info(i) : ""); };
        std::string about = info(RS2_CAMERA_INFO_NAME) + "|" + info(RS2_CAMERA_INFO_SERIAL_NUMBER) + "|" +
                            info(RS2_CAMERA_INFO_USB_TYPE_DESCRIPTOR) + "|" + info(RS2_CAMERA_INFO_FIRMWARE_VERSION);
        LOGI("Camera: %s", about.c_str());
        return env->NewStringUTF(about.c_str());
    } catch (const std::exception& e) {
        LOGE("Adding the camera failed: %s", e.what());
        return env->NewStringUTF("");
    }
}

JNIEXPORT void JNICALL
Java_dev_sago_realsense_Native_removeDevice(JNIEnv* env, jobject, jint fd) {
    std::lock_guard<std::mutex> lock(g_ctxMutex);
    try {
        Java_com_intel_realsense_librealsense_DeviceWatcher_nRemoveUsbDevice(env, nullptr, fd);
    } catch (const std::exception& e) {
        LOGE("Removing the camera failed: %s", e.what());
    }
}

// Starts colour (RGBA) and depth; "" when they run, else why not. Falls back to 15 frames a second
// if the camera or the USB link refuses the rate asked for.
JNIEXPORT jstring JNICALL
Java_dev_sago_realsense_Native_start(JNIEnv* env, jobject, jint colorWidth, jint colorHeight,
                                     jint depthWidth, jint depthHeight, jint fps) {
    std::lock_guard<std::mutex> pipeLock(g_pipeMutex);
    if (g_streaming) return env->NewStringUTF("");
    std::lock_guard<std::mutex> ctxLock(g_ctxMutex);
    if (!g_ctx) return env->NewStringUTF("no camera");
    int rate = fps;
    for (;;) {
        try {
            g_config = rs2::config();
            g_config.enable_stream(RS2_STREAM_COLOR, colorWidth, colorHeight, RS2_FORMAT_RGBA8, rate);
            g_config.enable_stream(RS2_STREAM_DEPTH, depthWidth, depthHeight, RS2_FORMAT_Z16, rate);
            startPipe();
            break;
        } catch (const std::exception& e) {
            g_pipe.reset();
            if (rate <= 15) {
                LOGE("Start failed: %s", e.what());
                return env->NewStringUTF(e.what());
            }
            LOGW("Start at %d fps failed (%s): trying 15", rate, e.what());
            rate = 15;
        }
    }
    LOGI("Streaming colour %dx%d and depth %dx%d at %d fps", colorWidth, colorHeight, depthWidth, depthHeight, rate);
    g_frames = 0;
    g_fps = 0;
    g_stalled = false;
    g_streaming = true;
    g_thread = std::thread(streamLoop);
    return env->NewStringUTF("");
}

JNIEXPORT void JNICALL
Java_dev_sago_realsense_Native_stop(JNIEnv*, jobject) {
    std::lock_guard<std::mutex> lock(g_pipeMutex);
    stopLocked();
}

// Starts drawing the colour (or depth) pictures into [surface]; returns the view's id, 0 if it can't.
JNIEXPORT jint JNICALL
Java_dev_sago_realsense_Native_addSurface(JNIEnv* env, jobject, jobject surface, jboolean depth) {
    ANativeWindow* window = surface ? ANativeWindow_fromSurface(env, surface) : nullptr;
    if (!window) return 0;
    std::lock_guard<std::mutex> lock(g_viewsMutex);
    View v{g_nextViewId++, depth == JNI_TRUE, window};
    g_views.push_back(v);
    return v.id;
}

// Stops drawing into a view; after this returns, its surface may be released.
JNIEXPORT void JNICALL
Java_dev_sago_realsense_Native_removeSurface(JNIEnv*, jobject, jint id) {
    std::lock_guard<std::mutex> lock(g_viewsMutex);
    auto it = std::find_if(g_views.begin(), g_views.end(), [id](const View& v) { return v.id == id; });
    if (it == g_views.end()) return;
    ANativeWindow_release(it->window);
    g_views.erase(it);
}

// [frames a second, metres at the middle of the depth image, frames since start, 1 while frames are
// coming, the share of the depth image with a distance]
JNIEXPORT void JNICALL
Java_dev_sago_realsense_Native_stats(JNIEnv* env, jobject, jfloatArray out) {
    jfloat s[5] = {g_fps.load(), g_centre.load(), static_cast<jfloat>(g_frames.load()),
                   g_streaming && !g_stalled ? 1.0f : 0.0f, g_depthValid.load()};
    env->SetFloatArrayRegion(out, 0, 5, s);
}

// Metres at (x, y), each 0-1 across the depth image; 0 where nothing was measured.
JNIEXPORT jfloat JNICALL
Java_dev_sago_realsense_Native_distanceAt(JNIEnv*, jobject, jfloat x, jfloat y) {
    rs2::frameset frames;
    {
        std::lock_guard<std::mutex> lock(g_latestMutex);
        frames = g_latest;
    }
    try {
        if (!frames) return 0.0f;
        rs2::depth_frame depth = frames.get_depth_frame();
        if (!depth) return 0.0f;
        int cx = std::clamp(static_cast<int>(x * depth.get_width()), 0, depth.get_width() - 1);
        int cy = std::clamp(static_cast<int>(y * depth.get_height()), 0, depth.get_height() - 1);
        return medianAround(depth, cx, cy, 4);
    } catch (const std::exception& e) {
        LOGE("Distance failed: %s", e.what());
        return 0.0f;
    }
}

// The newest colour picture into [rgba] (a direct buffer of width x height x 4), with depth lined up
// to it and measured on a 3x3 grid into [distances]: nine medians, then nine near distances (the
// 10th percentile: the closest real surface in that part), row by row from the top left, in metres,
// 0 where too little was measured. Returns [width, height], or null without a picture.
JNIEXPORT jintArray JNICALL
Java_dev_sago_realsense_Native_snapshot(JNIEnv* env, jobject, jobject rgba, jfloatArray distances) {
    rs2::frameset frames;
    {
        std::lock_guard<std::mutex> lock(g_latestMutex);
        frames = g_latest;
    }
    if (!frames) return nullptr;
    try {
        rs2::video_frame color = frames.get_color_frame();
        if (!color) return nullptr;
        const int w = color.get_width(), h = color.get_height();
        auto* out = static_cast<uint8_t*>(env->GetDirectBufferAddress(rgba));
        if (!out || env->GetDirectBufferCapacity(rgba) < static_cast<jlong>(w) * h * 4) return nullptr;
        std::memcpy(out, color.get_data(), static_cast<size_t>(w) * h * 4);

        jfloat grid[18] = {0};
        if (frames.get_depth_frame()) {
            // Lining depth up with colour once, for one still, is cheap; every frame it was not.
            rs2::align toColor(RS2_STREAM_COLOR);
            rs2::frameset aligned = toColor.process(frames);
            rs2::depth_frame depth = aligned.get_depth_frame();
            if (depth) {
                const size_t cellSamples = static_cast<size_t>(depth.get_width() / 3 / 4) * (depth.get_height() / 3 / 4);
                for (int row = 0; row < 3; ++row) {
                    for (int col = 0; col < 3; ++col) {
                        std::vector<float> v = cellDistances(depth, col, row, 3, 3);
                        if (v.size() * 10 < cellSamples) continue;  // under a tenth measured: too little to say
                        grid[row * 3 + col] = v[v.size() / 2];
                        grid[9 + row * 3 + col] = v[v.size() / 10];
                    }
                }
            }
        }
        env->SetFloatArrayRegion(distances, 0, 18, grid);
        jint size[2] = {w, h};
        jintArray result = env->NewIntArray(2);
        env->SetIntArrayRegion(result, 0, 2, size);
        return result;
    } catch (const std::exception& e) {
        LOGE("Snapshot failed: %s", e.what());
        return nullptr;
    }
}

}  // extern "C"
