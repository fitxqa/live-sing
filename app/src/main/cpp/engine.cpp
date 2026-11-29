// Low-latency voice monitor: headset mic -> clean-up + echo -> media output.
// Output uses Shared mode so TikTok screen share can still capture it.
#include <jni.h>
#include <oboe/Oboe.h>
#include <android/log.h>
#include <atomic>
#include <cmath>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

#define LOG_TAG "LiveSing"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)

class Engine : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    std::atomic<float> gain{1.0f};
    std::atomic<float> echo{0.15f};
    std::atomic<float> level{0.0f};
    std::atomic<bool> running{false};

    bool start(int preset) {
        std::lock_guard<std::mutex> lock(mMutex);
        mPreset = preset;
        bool ok = openStreams();
        running = ok;
        return ok;
    }

    void stop() {
        std::lock_guard<std::mutex> lock(mMutex);
        running = false;
        closeStreams();
        level = 0.0f;
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *audioData, int32_t numFrames) override {
        float *out = static_cast<float *>(audioData);
        auto input = mIn;
        if (!input || numFrames > (int32_t) mInBuf.size()) {
            for (int i = 0; i < numFrames; i++) out[i] = 0.0f;
            return oboe::DataCallbackResult::Continue;
        }

        // Keep the mic backlog tiny so the voice stays in time.
        auto avail = input->getAvailableFrames();
        if (avail && avail.value() > numFrames * 2) {
            int32_t extra = avail.value() - numFrames;
            while (extra > 0) {
                int32_t chunk = extra < numFrames ? extra : numFrames;
                auto r = input->read(mInBuf.data(), chunk, 0);
                if (!r || r.value() <= 0) break;
                extra -= r.value();
            }
        }

        int32_t got = 0;
        auto r = input->read(mInBuf.data(), numFrames, 0);
        if (r) got = r.value();

        const float g = gain.load();
        const float e = echo.load();
        const float fb = 0.20f + 0.40f * e;
        const size_t dlen = mDelay.size();
        double sum = 0.0;

        for (int i = 0; i < numFrames; i++) {
            float x = i < got ? mInBuf[i] : 0.0f;
            // High-pass ~90 Hz: removes rumble and handling noise.
            float y = mHpA * (mHpY + x - mHpX);
            mHpX = x;
            mHpY = y;
            float dry = y * g;
            sum += (double) dry * dry;
            float wet = 0.0f;
            if (dlen > 0) {
                wet = mDelay[mDpos];
                // Soft low-pass on the echo tail so it sounds smooth, not metallic.
                mLp += 0.35f * ((dry + wet * fb) - mLp);
                mDelay[mDpos] = mLp;
                if (++mDpos >= dlen) mDpos = 0;
            }
            float v = dry + wet * e * 0.8f;
            // Gentle limiter instead of hard clipping.
            out[i] = v / (1.0f + 0.25f * std::fabs(v));
        }
        level = numFrames > 0 ? (float) std::sqrt(sum / numFrames) : 0.0f;
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream *, oboe::Result err) override {
        LOGI("stream closed: %s", oboe::convertToText(err));
        if (!running) return;
        // Headset plugged/unplugged etc.: reopen on a new thread.
        std::thread([this]() {
            std::lock_guard<std::mutex> lock(mMutex);
            if (!running) return;
            closeStreams();
            running = openStreams();
        }).detach();
    }

private:
    std::shared_ptr<oboe::AudioStream> mIn, mOut;
    std::mutex mMutex;
    int mPreset = 10;
    std::vector<float> mInBuf;
    std::vector<float> mDelay;
    size_t mDpos = 0;
    float mHpA = 0.99f, mHpX = 0.0f, mHpY = 0.0f, mLp = 0.0f;

    bool openOutput() {
        oboe::AudioStreamBuilder b;
        b.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setUsage(oboe::Usage::Media)
            ->setContentType(oboe::ContentType::Music)
            ->setDataCallback(this)
            ->setErrorCallback(this);
        return b.openStream(mOut) == oboe::Result::OK;
    }

    bool openInput(int preset, oboe::SharingMode mode) {
        oboe::AudioStreamBuilder b;
        b.setDirection(oboe::Direction::Input)
            ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
            ->setSharingMode(mode)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Mono)
            ->setSampleRate(mOut->getSampleRate())
            ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Medium)
            ->setInputPreset(static_cast<oboe::InputPreset>(preset));
        return b.openStream(mIn) == oboe::Result::OK;
    }

    bool openStreams() {
        if (!openOutput()) return false;
        bool inOk = openInput(mPreset, oboe::SharingMode::Exclusive)
                    || openInput(mPreset, oboe::SharingMode::Shared)
                    || openInput((int) oboe::InputPreset::VoiceRecognition, oboe::SharingMode::Shared)
                    || openInput((int) oboe::InputPreset::Generic, oboe::SharingMode::Shared);
        if (!inOk) {
            mOut->close();
            mOut.reset();
            return false;
        }

        int32_t burst = mOut->getFramesPerBurst();
        mOut->setBufferSizeInFrames(burst * 2);
        mInBuf.assign(8192, 0.0f);

        float sr = (float) mOut->getSampleRate();
        mDelay.assign((size_t) (sr * 0.16f), 0.0f);  // 160 ms echo
        mDpos = 0;
        float rc = 1.0f / (2.0f * 3.14159265f * 90.0f);
        float dt = 1.0f / sr;
        mHpA = rc / (rc + dt);
        mHpX = mHpY = mLp = 0.0f;

        LOGI("out sr=%d burst=%d in preset=%d", mOut->getSampleRate(), burst, mPreset);
        if (mIn->requestStart() != oboe::Result::OK || mOut->requestStart() != oboe::Result::OK) {
            closeStreams();
            return false;
        }
        return true;
    }

    void closeStreams() {
        auto o = mOut;
        auto i = mIn;
        mOut.reset();
        mIn.reset();
        if (o) { o->stop(); o->close(); }
        if (i) { i->stop(); i->close(); }
    }
};

static Engine gEngine;

extern "C" {
JNIEXPORT jboolean JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeStart(JNIEnv *, jobject, jint preset) {
    return gEngine.start(preset) ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeStop(JNIEnv *, jobject) { gEngine.stop(); }
JNIEXPORT void JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeSetGain(JNIEnv *, jobject, jfloat g) { gEngine.gain = g; }
JNIEXPORT void JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeSetEcho(JNIEnv *, jobject, jfloat e) { gEngine.echo = e; }
JNIEXPORT jfloat JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeLevel(JNIEnv *, jobject) { return gEngine.level.load(); }
}
