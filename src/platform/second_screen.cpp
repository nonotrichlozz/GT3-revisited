// The second screen's data, handed to GT3Activity (platform/second_screen.h).

#include "platform/second_screen.h"

#include "platform/android_activity.h"

namespace gt3r::platform {

#if defined(SDL_PLATFORM_ANDROID)

void second_screen_course(const SecondCourse& c) {
    with_activity_method("secondScreenCourse", "([III[F)Z", [&](JNIEnv* env, jobject activity, jmethodID m) -> bool {
        const jintArray map = env->NewIntArray(jsize(c.map.size()));
        const jfloatArray line = env->NewFloatArray(jsize(c.line.size()));
        bool ok = false;
        if (map && line) {
            env->SetIntArrayRegion(map, 0, jsize(c.map.size()), reinterpret_cast<const jint*>(c.map.data()));
            env->SetFloatArrayRegion(line, 0, jsize(c.line.size()), c.line.data());
            ok = env->CallBooleanMethod(activity, m, map, jint(c.map_w), jint(c.map_h), line) != JNI_FALSE;
        }
        if (map) env->DeleteLocalRef(map);
        if (line) env->DeleteLocalRef(line);
        return ok;
    });
}

bool second_screen_frame(const SecondFrame& f) {
    // (SecondScreen.java reads them in this order.)
    std::vector<float> v{f.speed,         f.imperial ? 1.0f : 0.0f, f.rpm,          f.tach_max_rpm,
                         f.shift_rpm,     float(f.gear),            float(f.lap),   float(f.laps),
                         float(f.position), float(f.cars),          float(f.car_points.size() / 2),
                         float(f.times.size() / 3), float(f.tyres.size())};
    for (const int t : f.times) v.push_back(float(t)); // (exact: milliseconds below 4 h 39 min)
    for (const u32 c : f.tyres) v.push_back(float(c));
    v.insert(v.end(), f.car_points.begin(), f.car_points.end());
    v.insert(v.end(), f.marks.begin(), f.marks.end());
    return with_activity_method("secondScreenFrame", "([F)Z", [&](JNIEnv* env, jobject activity, jmethodID m) -> bool {
        const jfloatArray values = env->NewFloatArray(jsize(v.size()));
        if (!values) return false;
        env->SetFloatArrayRegion(values, 0, jsize(v.size()), v.data());
        const bool shown = env->CallBooleanMethod(activity, m, values) != JNI_FALSE;
        env->DeleteLocalRef(values);
        return shown && !env->ExceptionCheck();
    });
}

void second_screen_mirror(const u32* rgba, int w, int h) {
    with_activity_method("secondScreenMirror", "(Ljava/nio/ByteBuffer;II)Z", [&](JNIEnv* env, jobject activity, jmethodID m) -> bool {
        const jobject pixels = env->NewDirectByteBuffer(const_cast<u32*>(rgba), jlong(w) * h * 4);
        if (!pixels) return false;
        const bool taken = env->CallBooleanMethod(activity, m, pixels, jint(w), jint(h)) != JNI_FALSE;
        env->DeleteLocalRef(pixels);
        return taken && !env->ExceptionCheck();
    });
}

#else

void second_screen_course(const SecondCourse&) {}
bool second_screen_frame(const SecondFrame&) { return false; }
void second_screen_mirror(const u32*, int, int) {}

#endif

} // namespace gt3r::platform
