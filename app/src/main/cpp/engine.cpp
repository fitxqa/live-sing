// Live Sing voice engine (Oboe).
// Chain: high-pass -> noise cut -> bass/treble -> clarity -> auto level
//        -> voice volume -> echo + studio reverb -> soft limiter.
// Output is Shared mode so TikTok screen share and recording can capture it.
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

static const float kPi = 3.14159265f;

struct Biquad {
    float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, z1 = 0, z2 = 0;
    inline float process(float x) {
        float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
    void lowShelf(float sr, float f, float db) {
        float A = powf(10.f, db / 40.f), w = 2 * kPi * f / sr, c = cosf(w), s = sinf(w);
        float alpha = s / 2 * sqrtf(2.f), sq = 2 * sqrtf(A) * alpha;
        float a0 = (A + 1) + (A - 1) * c + sq;
        b0 = A * ((A + 1) - (A - 1) * c + sq) / a0;
        b1 = 2 * A * ((A - 1) - (A + 1) * c) / a0;
        b2 = A * ((A + 1) - (A - 1) * c - sq) / a0;
        a1 = -2 * ((A - 1) + (A + 1) * c) / a0;
        a2 = ((A + 1) + (A - 1) * c - sq) / a0;
    }
    void highShelf(float sr, float f, float db) {
        float A = powf(10.f, db / 40.f), w = 2 * kPi * f / sr, c = cosf(w), s = sinf(w);
        float alpha = s / 2 * sqrtf(2.f), sq = 2 * sqrtf(A) * alpha;
        float a0 = (A + 1) - (A - 1) * c + sq;
        b0 = A * ((A + 1) + (A - 1) * c + sq) / a0;
        b1 = -2 * A * ((A - 1) + (A + 1) * c) / a0;
        b2 = A * ((A + 1) + (A - 1) * c - sq) / a0;
        a1 = 2 * ((A - 1) - (A + 1) * c) / a0;
        a2 = ((A + 1) - (A - 1) * c - sq) / a0;
    }
    void peak(float sr, float f, float q, float db) {
        float A = powf(10.f, db / 40.f), w = 2 * kPi * f / sr, c = cosf(w), s = sinf(w);
        float alpha = s / (2 * q);
        float a0 = 1 + alpha / A;
        b0 = (1 + alpha * A) / a0;
        b1 = -2 * c / a0;
        b2 = (1 - alpha * A) / a0;
        a1 = -2 * c / a0;
        a2 = (1 - alpha / A) / a0;
    }
};

struct Comb {
    std::vector<float> buf; size_t i = 0; float store = 0;
    inline float process(float x, float fb, float damp) {
        float o = buf[i];
        store = o * (1 - damp) + store * damp;
        buf[i] = x + store * fb;
        if (++i >= buf.size()) i = 0;
        return o;
    }
};

struct Allpass {
    std::vector<float> buf; size_t i = 0;
    inline float process(float x) {
        float b = buf[i];
        float o = -x + b;
        buf[i] = x + b * 0.5f;
        if (++i >= buf.size()) i = 0;
        return o;
    }
};

struct Params {
    float gain = 1.0f, reverb = 0.3f, room = 0.45f, echo = 0.05f, bassDb = 0, trebleDb = 1.8f;
    bool autoLevel = true, gate = true, clarity = true;
};

class Engine : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    std::atomic<float> level{0.0f};
    std::atomic<bool> running{false};

    void setParams(const Params &p) {
        std::lock_guard<std::mutex> l(mParamMutex);
        mPending = p;
        mDirty = true;
    }

    bool start(int preset, bool lowDelay) {
        std::lock_guard<std::mutex> lock(mMutex);
        mPreset = preset;
        mLowDelay = lowDelay;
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

    // Called about once a second: if the sound crackles (underruns), add a little buffer.
    void tune() {
        std::unique_lock<std::mutex> l(mMutex, std::try_to_lock);
        if (!l.owns_lock() || !mOut) return;
        auto x = mOut->getXRunCount();
        if (x && x.value() > mLastXrun) {
            mLastXrun = x.value();
            int32_t burst = mOut->getFramesPerBurst();
            int32_t cur = mOut->getBufferSizeInFrames();
            if (cur < burst * 6) mOut->setBufferSizeInFrames(cur + burst);
        }
    }

    oboe::DataCallbackResult onAudioReady(oboe::AudioStream *, void *audioData, int32_t numFrames) override {
        float *out = static_cast<float *>(audioData);
        auto input = mIn;
        if (!input || numFrames > (int32_t) mInBuf.size()) {
            for (int i = 0; i < numFrames; i++) out[i] = 0.0f;
            return oboe::DataCallbackResult::Continue;
        }
        if (mDirty && mParamMutex.try_lock()) {
            mP = mPending;
            mDirty = false;
            mParamMutex.unlock();
            updateFilters();
        }

        // Keep the mic backlog tiny so the voice stays in time.
        int32_t maxBacklog = numFrames * (mLowDelay ? 2 : 4);
        auto avail = input->getAvailableFrames();
        if (avail && avail.value() > maxBacklog) {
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

        const Params &p = mP;
        const float fbEcho = 0.25f;
        const float revFb = 0.70f + p.room * 0.27f;
        const float revDamp = 0.25f;
        const size_t dlen = mDelay.size();
        double sum = 0.0;

        for (int i = 0; i < numFrames; i++) {
            float x = i < got ? mInBuf[i] : 0.0f;
            sum += (double) x * x;

            // High-pass ~90 Hz
            float y = mHpA * (mHpY + x - mHpX);
            mHpX = x;
            mHpY = y;

            // Noise cut (gate)
            float ax = fabsf(y);
            mGateEnv = ax > mGateEnv ? ax : mGateEnv * mGateRel;
            float target = (!p.gate || mGateEnv > 0.006f) ? 1.0f : 0.0f;
            mGateGain += (target - mGateGain) * (target > mGateGain ? 0.02f : mGateFall);
            y *= mGateGain;

            // Tone
            y = mBass.process(y);
            y = mTreble.process(y);
            if (p.clarity) y = mPresence.process(y);

            // Auto level (compressor)
            if (p.autoLevel) {
                float a = fabsf(y);
                mCompEnv += (a > mCompEnv ? mCompAtk : mCompRel) * (a - mCompEnv);
                float g = 1.0f;
                if (mCompEnv > 0.08f) g = powf(mCompEnv / 0.08f, -0.6667f); // 3:1
                y *= g * 1.8f;
            }

            float dry = y * p.gain;

            // Echo
            float wetEcho = 0.0f;
            if (dlen > 0) {
                wetEcho = mDelay[mDpos];
                mLp += 0.35f * ((dry + wetEcho * fbEcho) - mLp);
                mDelay[mDpos] = mLp;
                if (++mDpos >= dlen) mDpos = 0;
            }

            // Studio reverb
            float rev = 0.0f;
            if (p.reverb > 0.001f) {
                float rin = dry * 0.015f;
                for (auto &c : mCombs) rev += c.process(rin, revFb, revDamp);
                for (auto &a : mAllpass) rev = a.process(rev);
            }

            float v = dry + wetEcho * p.echo * 0.8f + rev * p.reverb * 2.5f;

            // Soft limiter (only touches loud peaks)
            float av = fabsf(v);
            if (av > 0.8f) v = (v > 0 ? 1.f : -1.f) * (0.8f + 0.2f * tanhf((av - 0.8f) / 0.2f));
            out[i] = v;
        }
        level = numFrames > 0 ? (float) std::sqrt(sum / numFrames) : 0.0f;
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream *, oboe::Result err) override {
        LOGI("stream closed: %s", oboe::convertToText(err));
        if (!running) return;
        std::thread([this]() {
            std::lock_guard<std::mutex> lock(mMutex);
            if (!running) return;
            closeStreams();
            running = openStreams();
        }).detach();
    }

private:
    std::shared_ptr<oboe::AudioStream> mIn, mOut;
    std::mutex mMutex, mParamMutex;
    std::atomic<bool> mDirty{true};
    Params mPending, mP;
    int mPreset = 10;
    bool mLowDelay = true;
    int32_t mLastXrun = 0;
    float mSr = 48000;

    std::vector<float> mInBuf, mDelay;
    size_t mDpos = 0;
    float mHpA = 0.99f, mHpX = 0, mHpY = 0, mLp = 0;
    float mGateEnv = 0, mGateGain = 1, mGateRel = 0.999f, mGateFall = 0.0002f;
    float mCompEnv = 0, mCompAtk = 0.004f, mCompRel = 0.0002f;
    Biquad mBass, mTreble, mPresence;
    std::vector<Comb> mCombs;
    std::vector<Allpass> mAllpass;

    void updateFilters() {
        mBass.lowShelf(mSr, 200.f, mP.bassDb);
        mTreble.highShelf(mSr, 4500.f, mP.trebleDb);
        mPresence.peak(mSr, 3000.f, 0.9f, 4.0f);
    }

    void setupDsp() {
        mSr = (float) mOut->getSampleRate();
        float scale = mSr / 44100.f;
        static const int combLen[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
        static const int apLen[4] = {556, 441, 341, 225};
        mCombs.assign(8, Comb());
        for (int i = 0; i < 8; i++) mCombs[i].buf.assign((size_t) (combLen[i] * scale), 0.0f);
        mAllpass.assign(4, Allpass());
        for (int i = 0; i < 4; i++) mAllpass[i].buf.assign((size_t) (apLen[i] * scale), 0.0f);

        mInBuf.assign(8192, 0.0f);
        mDelay.assign((size_t) (mSr * 0.16f), 0.0f);
        mDpos = 0;
        float rc = 1.0f / (2.0f * kPi * 90.0f), dt = 1.0f / mSr;
        mHpA = rc / (rc + dt);
        mHpX = mHpY = mLp = 0;
        mGateRel = expf(-1.0f / (0.10f * mSr));
        mGateFall = 1.0f - expf(-1.0f / (0.15f * mSr));
        mCompAtk = 1.0f - expf(-1.0f / (0.005f * mSr));
        mCompRel = 1.0f - expf(-1.0f / (0.12f * mSr));
        mGateEnv = mCompEnv = 0;
        mGateGain = 1;
        {
            std::lock_guard<std::mutex> l(mParamMutex);
            mP = mPending;
            mDirty = false;
        }
        updateFilters();
    }

    bool openOutput() {
        oboe::AudioStreamBuilder b;
        b.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(mLowDelay ? oboe::PerformanceMode::LowLatency : oboe::PerformanceMode::None)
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
        mOut->setBufferSizeInFrames(burst * (mLowDelay ? 2 : 4));
        auto x = mOut->getXRunCount();
        mLastXrun = x ? x.value() : 0;
        setupDsp();
        LOGI("out sr=%d burst=%d lowDelay=%d", mOut->getSampleRate(), burst, (int) mLowDelay);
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
Java_qa_fitx_livesing_NativeEngine_nativeStart(JNIEnv *, jobject, jint preset, jboolean lowDelay) {
    return gEngine.start(preset, lowDelay == JNI_TRUE) ? JNI_TRUE : JNI_FALSE;
}
JNIEXPORT void JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeStop(JNIEnv *, jobject) { gEngine.stop(); }
JNIEXPORT void JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeSetParams(JNIEnv *, jobject, jfloat gain, jfloat reverb, jfloat room,
                                                   jfloat echo, jfloat bassDb, jfloat trebleDb,
                                                   jboolean autoLevel, jboolean gate, jboolean clarity) {
    Params p;
    p.gain = gain; p.reverb = reverb; p.room = room; p.echo = echo;
    p.bassDb = bassDb; p.trebleDb = trebleDb;
    p.autoLevel = autoLevel == JNI_TRUE; p.gate = gate == JNI_TRUE; p.clarity = clarity == JNI_TRUE;
    gEngine.setParams(p);
}
JNIEXPORT jfloat JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeLevel(JNIEnv *, jobject) { return gEngine.level.load(); }
JNIEXPORT void JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeTune(JNIEnv *, jobject) { gEngine.tune(); }
}
