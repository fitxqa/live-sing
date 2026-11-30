// Live Sing studio vocal engine (Oboe), stereo output.
// Chain: high-pass -> soft noise expander -> EQ (bass, mud cut, presence, air, treble)
//        -> de-esser -> RMS soft-knee compressor -> voice volume
//        -> stereo ping-pong echo + pre-delayed stereo hall reverb -> peak limiter.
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
    void set(float nb0, float nb1, float nb2, float a0, float na1, float na2) {
        b0 = nb0 / a0; b1 = nb1 / a0; b2 = nb2 / a0; a1 = na1 / a0; a2 = na2 / a0;
    }
    void highPass(float sr, float f, float q) {
        float w = 2 * kPi * f / sr, c = cosf(w), alpha = sinf(w) / (2 * q);
        set((1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + alpha, -2 * c, 1 - alpha);
    }
    void lowShelf(float sr, float f, float db) {
        float A = powf(10.f, db / 40.f), w = 2 * kPi * f / sr, c = cosf(w), s = sinf(w);
        float sq = 2 * sqrtf(A) * (s / 2 * sqrtf(2.f));
        set(A * ((A + 1) - (A - 1) * c + sq), 2 * A * ((A - 1) - (A + 1) * c), A * ((A + 1) - (A - 1) * c - sq),
            (A + 1) + (A - 1) * c + sq, -2 * ((A - 1) + (A + 1) * c), (A + 1) + (A - 1) * c - sq);
    }
    void highShelf(float sr, float f, float db) {
        float A = powf(10.f, db / 40.f), w = 2 * kPi * f / sr, c = cosf(w), s = sinf(w);
        float sq = 2 * sqrtf(A) * (s / 2 * sqrtf(2.f));
        set(A * ((A + 1) + (A - 1) * c + sq), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - sq),
            (A + 1) - (A - 1) * c + sq, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - sq);
    }
    void peak(float sr, float f, float q, float db) {
        float A = powf(10.f, db / 40.f), w = 2 * kPi * f / sr, c = cosf(w), alpha = sinf(w) / (2 * q);
        set(1 + alpha * A, -2 * c, 1 - alpha * A, 1 + alpha / A, -2 * c, 1 - alpha / A);
    }
};

struct OnePole {  // simple low-pass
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

struct DelayLine {
    std::vector<float> buf; size_t i = 0;
    inline float read() const { return buf[i]; }
    inline void write(float v) { buf[i] = v; if (++i >= buf.size()) i = 0; }
};

struct Params {
    float gain = 1.0f, reverb = 0.25f, room = 0.45f, echo = 0.05f, bassDb = 0, trebleDb = 1.8f;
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
        const float revFb = 0.74f + p.room * 0.24f;    // decay
        const float revDamp = 0.35f - p.room * 0.15f;  // bigger room = brighter tail
        const float revWet = p.reverb * 3.0f;
        const float echoFb = 0.35f;
        double sum = 0.0;

        for (int i = 0; i < numFrames; i++) {
            float x = i < got ? mInBuf[i] : 0.0f;
            sum += (double) x * x;

            // 1. High-pass 100 Hz (rumble, pops)
            float y = mHp.process(x);

            // 2. Soft noise expander (gentle, never chops word endings)
            if (p.gate) {
                float a = y * y;
                mExpEnv += (a > mExpEnv ? mExpAtk : mExpRel) * (a - mExpEnv);
                float rms = sqrtf(mExpEnv);
                float target = 1.0f;
                if (rms < 0.004f) {
                    float ratio = rms / 0.004f;
                    target = ratio * ratio;          // 3:1 downward expansion
                    if (target < 0.03f) target = 0.03f;
                }
                mExpGain += (target > mExpGain ? 0.01f : mExpFall) * (target - mExpGain);
                y *= mExpGain;
            }

            // 3. Studio EQ
            y = mBass.process(y);
            if (p.clarity) {
                y = mMud.process(y);
                y = mPresence.process(y);
                y = mAir.process(y);
            }
            y = mTreble.process(y);

            // 4. De-esser: tame harsh "s" sounds
            if (p.clarity) {
                float s = mSib.process(y);
                float sa = s * s;
                mSibEnv += (sa > mSibEnv ? mCompAtk : mSibRel) * (sa - mSibEnv);
                float se = sqrtf(mSibEnv);
                if (se > 0.025f) {
                    float g = sqrtf(0.025f / se);
                    y -= s * (1.0f - g);
                }
            }

            // 5. RMS soft-knee compressor (-20 dB, 3:1, 6 dB knee, +5 dB makeup)
            if (p.autoLevel) {
                float a = y * y;
                mRms += mRmsCoef * (a - mRms);
                float lvl = 10.0f * log10f(mRms + 1e-10f);
                float over = lvl + 20.0f;
                float gr;
                if (over <= -3.0f) gr = 0.0f;
                else if (over < 3.0f) gr = -0.6667f * (over + 3.0f) * (over + 3.0f) / 12.0f;
                else gr = -0.6667f * over;
                mGrDb += (gr < mGrDb ? mCompAtk : mCompRel) * (gr - mGrDb);
                y *= powf(10.0f, (mGrDb + 5.0f) / 20.0f);
            }

            float dry = y * p.gain;

            // 6. Stereo ping-pong echo
            float eL = mEchoL.read(), eR = mEchoR.read();
            mEchoL.write(mEchoLp.process(dry + eR * echoFb));
            mEchoR.write(mEchoLp2.process(eL * echoFb));

            // 7. Stereo hall reverb with 25 ms pre-delay and filtered input
            float rL = 0.0f, rR = 0.0f;
            float pre = mPre.read();
            mPre.write(dry);
            if (p.reverb > 0.001f) {
                float rin = mRevLp.process(pre - mRevHpLp.process(pre)) * 0.015f;
                for (auto &c : mCombL) rL += c.process(rin, revFb, revDamp);
                for (auto &c : mCombR) rR += c.process(rin, revFb, revDamp);
                for (auto &a : mApL) rL = a.process(rL);
                for (auto &a : mApR) rR = a.process(rR);
            }

            float L = dry + eL * p.echo + rL * revWet;
            float R = dry + eR * p.echo + rR * revWet;

            // 8. Peak limiter at -1 dBFS, then safety clip
            float pk = fabsf(L) > fabsf(R) ? fabsf(L) : fabsf(R);
            if (pk > mLimEnv) mLimEnv = pk; else mLimEnv += mLimRel * (pk - mLimEnv);
            float lg = mLimEnv > 0.89f ? 0.89f / mLimEnv : 1.0f;
            L *= lg; R *= lg;
            if (L > 1.f) L = 1.f; else if (L < -1.f) L = -1.f;
            if (R > 1.f) R = 1.f; else if (R < -1.f) R = -1.f;
            out[2 * i] = L;
            out[2 * i + 1] = R;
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

    std::vector<float> mInBuf;
    Biquad mHp, mBass, mMud, mPresence, mAir, mTreble, mSib;
    OnePole mEchoLp, mEchoLp2, mRevLp, mRevHpLp;
    DelayLine mEchoL, mEchoR, mPre;
    std::vector<Comb> mCombL, mCombR;
    std::vector<Allpass> mApL, mApR;
    float mExpEnv = 0, mExpGain = 1, mExpAtk = 0.01f, mExpRel = 0.001f, mExpFall = 0.0002f;
    float mSibEnv = 0, mSibRel = 0.001f;
    float mRms = 0, mRmsCoef = 0.002f, mGrDb = 0, mCompAtk = 0.004f, mCompRel = 0.0002f;
    float mLimEnv = 0, mLimRel = 0.0002f;

    void updateFilters() {
        mBass.lowShelf(mSr, 180.f, mP.bassDb);
        mMud.peak(mSr, 350.f, 1.0f, -2.5f);
        mPresence.peak(mSr, 3500.f, 0.8f, 2.5f);
        mAir.highShelf(mSr, 10000.f, 2.0f);
        mTreble.highShelf(mSr, 5000.f, mP.trebleDb);
    }

    static float coef(float sr, float sec) { return 1.0f - expf(-1.0f / (sec * sr)); }

    void setupDsp() {
        mSr = (float) mOut->getSampleRate();
        float scale = mSr / 44100.f;
        static const int combLen[8] = {1116, 1188, 1277, 1356, 1422, 1491, 1557, 1617};
        static const int apLen[4] = {556, 441, 341, 225};
        const int spread = 23;
        mCombL.assign(8, Comb()); mCombR.assign(8, Comb());
        for (int i = 0; i < 8; i++) {
            mCombL[i].buf.assign((size_t) (combLen[i] * scale), 0.0f);
            mCombR[i].buf.assign((size_t) ((combLen[i] + spread) * scale), 0.0f);
        }
        mApL.assign(4, Allpass()); mApR.assign(4, Allpass());
        for (int i = 0; i < 4; i++) {
            mApL[i].buf.assign((size_t) (apLen[i] * scale), 0.0f);
            mApR[i].buf.assign((size_t) ((apLen[i] + spread) * scale), 0.0f);
        }
        mEchoL.buf.assign((size_t) (mSr * 0.18f), 0.0f); mEchoL.i = 0;
        mEchoR.buf.assign((size_t) (mSr * 0.18f), 0.0f); mEchoR.i = 0;
        mPre.buf.assign((size_t) (mSr * 0.025f), 0.0f); mPre.i = 0;
        mInBuf.assign(8192, 0.0f);

        mHp = Biquad(); mHp.highPass(mSr, 100.f, 0.707f);
        mSib = Biquad(); mSib.highPass(mSr, 5500.f, 0.707f);
        mBass = Biquad(); mMud = Biquad(); mPresence = Biquad(); mAir = Biquad(); mTreble = Biquad();
        mEchoLp = OnePole(); mEchoLp.setLow(mSr, 4500.f);
        mEchoLp2 = OnePole(); mEchoLp2.setLow(mSr, 4500.f);
        mRevLp = OnePole(); mRevLp.setLow(mSr, 7000.f);
        mRevHpLp = OnePole(); mRevHpLp.setLow(mSr, 250.f);

        mExpAtk = coef(mSr, 0.002f); mExpRel = coef(mSr, 0.05f); mExpFall = coef(mSr, 0.2f);
        mSibRel = coef(mSr, 0.03f);
        mRmsCoef = coef(mSr, 0.01f); mCompAtk = coef(mSr, 0.008f); mCompRel = coef(mSr, 0.15f);
        mLimRel = coef(mSr, 0.1f);
        mExpEnv = mSibEnv = mRms = mGrDb = mLimEnv = 0;
        mExpGain = 1;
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
