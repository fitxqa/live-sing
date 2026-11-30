// Live Sing lite vocal engine (Oboe).
// Light, clean chain: high-pass -> gentle auto level -> voice volume
//                     -> clean stereo reverb (pre-delayed) -> peak limiter.
// Output is Shared mode so TikTok screen share and recording can capture it.
#include <jni.h>
#include <oboe/Oboe.h>
#include <atomic>
#include <cmath>
#include <memory>
#include <mutex>
#include <thread>
#include <vector>

static const float kPi = 3.14159265f;

struct Biquad {
    float b0 = 1, b1 = 0, b2 = 0, a1 = 0, a2 = 0, z1 = 0, z2 = 0;
    inline float process(float x) {
        float y = b0 * x + z1;
        z1 = b1 * x - a1 * y + z2;
        z2 = b2 * x - a2 * y;
        return y;
    }
    void highPass(float sr, float f) {
        float w = 2 * kPi * f / sr, c = cosf(w), alpha = sinf(w) / (2 * 0.707f), a0 = 1 + alpha;
        b0 = (1 + c) / 2 / a0; b1 = -(1 + c) / a0; b2 = (1 + c) / 2 / a0;
        a1 = -2 * c / a0; a2 = (1 - alpha) / a0;
    }
};

struct OnePole {
    float a = 0.5f, z = 0;
    void setLow(float sr, float f) { a = 1.0f - expf(-2 * kPi * f / sr); }
    inline float process(float x) { z += a * (x - z); return z; }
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

class Engine : public oboe::AudioStreamDataCallback, public oboe::AudioStreamErrorCallback {
public:
    std::atomic<float> gain{1.0f};
    std::atomic<float> reverb{0.25f};
    std::atomic<float> level{0.0f};
    std::atomic<bool> running{false};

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
            for (int i = 0; i < numFrames * 2; i++) out[i] = 0.0f;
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
        const float wet = reverb.load() * 3.0f;
        double sum = 0.0;

        for (int i = 0; i < numFrames; i++) {
            float x = i < got ? mInBuf[i] : 0.0f;
            sum += (double) x * x;

            float y = mHp.process(x);

            // Gentle auto level: 2:1 above -18 dB, smooth
            float a = fabsf(y);
            mEnv += (a > mEnv ? mAtk : mRel) * (a - mEnv);
            float cg = 1.0f;
            if (mEnv > 0.125f) cg = sqrtf(0.125f / mEnv);
            float dry = y * cg * 1.4f * g;

            float rL = 0.0f, rR = 0.0f;
            float pre = mPre[mPrePos];
            mPre[mPrePos] = dry;
            if (++mPrePos >= mPre.size()) mPrePos = 0;
            if (wet > 0.003f) {
                float rin = mRevLp.process(pre - mRevHp.process(pre)) * 0.015f;
                for (auto &c : mCombL) rL += c.process(rin, 0.82f, 0.3f);
                for (auto &c : mCombR) rR += c.process(rin, 0.82f, 0.3f);
                for (auto &ap : mApL) rL = ap.process(rL);
                for (auto &ap : mApR) rR = ap.process(rR);
            }

            float L = dry + rL * wet;
            float R = dry + rR * wet;

            float pk = fabsf(L) > fabsf(R) ? fabsf(L) : fabsf(R);
            if (pk > mLim) mLim = pk; else mLim += mLimRel * (pk - mLim);
            float lg = mLim > 0.9f ? 0.9f / mLim : 1.0f;
            out[2 * i] = L * lg;
            out[2 * i + 1] = R * lg;
        }
        level = numFrames > 0 ? (float) std::sqrt(sum / numFrames) : 0.0f;
        return oboe::DataCallbackResult::Continue;
    }

    void onErrorAfterClose(oboe::AudioStream *, oboe::Result) override {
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
    std::mutex mMutex;
    int mPreset = 10;
    bool mLowDelay = true;
    int32_t mLastXrun = 0;

    std::vector<float> mInBuf, mPre;
    size_t mPrePos = 0;
    Biquad mHp;
    OnePole mRevLp, mRevHp;
    std::vector<Comb> mCombL, mCombR;
    std::vector<Allpass> mApL, mApR;
    float mEnv = 0, mAtk = 0.01f, mRel = 0.0002f, mLim = 0, mLimRel = 0.0002f;

    void setupDsp() {
        float sr = (float) mOut->getSampleRate();
        float scale = sr / 44100.f;
        static const int combLen[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
        static const int apLen[4] = {556, 441, 341, 225};
        mCombL.assign(8, Comb()); mCombR.assign(8, Comb());
        for (int i = 0; i < 8; i++) {
            mCombL[i].buf.assign((size_t) (combLen[i] * scale), 0.0f);
            mCombR[i].buf.assign((size_t) ((combLen[i] + 23) * scale), 0.0f);
        }
        mApL.assign(4, Allpass()); mApR.assign(4, Allpass());
        for (int i = 0; i < 4; i++) {
            mApL[i].buf.assign((size_t) (apLen[i] * scale), 0.0f);
            mApR[i].buf.assign((size_t) ((apLen[i] + 23) * scale), 0.0f);
        }
        mInBuf.assign(8192, 0.0f);
        mPre.assign((size_t) (sr * 0.02f), 0.0f);
        mPrePos = 0;
        mHp = Biquad(); mHp.highPass(sr, 90.f);
        mRevLp = OnePole(); mRevLp.setLow(sr, 6500.f);
        mRevHp = OnePole(); mRevHp.setLow(sr, 250.f);
        mAtk = 1.0f - expf(-1.0f / (0.005f * sr));
        mRel = 1.0f - expf(-1.0f / (0.2f * sr));
        mLimRel = 1.0f - expf(-1.0f / (0.1f * sr));
        mEnv = mLim = 0;
    }

    bool openOutput() {
        oboe::AudioStreamBuilder b;
        b.setDirection(oboe::Direction::Output)
            ->setPerformanceMode(mLowDelay ? oboe::PerformanceMode::LowLatency : oboe::PerformanceMode::None)
            ->setSharingMode(oboe::SharingMode::Shared)
            ->setFormat(oboe::AudioFormat::Float)
            ->setChannelCount(oboe::ChannelCount::Stereo)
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
Java_qa_fitx_livesing_NativeEngine_nativeSetParams(JNIEnv *, jobject, jfloat gain, jfloat reverb) {
    gEngine.gain = gain;
    gEngine.reverb = reverb;
}
JNIEXPORT jfloat JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeLevel(JNIEnv *, jobject) { return gEngine.level.load(); }
JNIEXPORT void JNICALL
Java_qa_fitx_livesing_NativeEngine_nativeTune(JNIEnv *, jobject) { gEngine.tune(); }
}
