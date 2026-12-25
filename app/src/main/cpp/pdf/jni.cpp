// Reads the PDFium values the pdfiumandroid binding doesn't expose: exact page boxes and
// each character's origin and matrix. libpdfium.so comes from that binding and is already
// loaded, so its public C API is looked up here instead of being linked.
//
// PDFium isn't thread-safe. Callers hold the same lock as every other PDFium call.

#include <dlfcn.h>
#include <jni.h>

#include <vector>

namespace {

struct Matrix { float a, b, c, d, e, f; };
struct Rect { float left, top, right, bottom; };

struct Pdfium {
    int (*countChars)(void*);
    unsigned int (*unicode)(void*, int);
    int (*isGenerated)(void*, int);
    double (*fontSize)(void*, int);
    int (*charBox)(void*, int, double*, double*, double*, double*);
    int (*charOrigin)(void*, int, double*, double*);
    int (*matrix)(void*, int, Matrix*);
    int (*pageBox)(void*, Rect*);
    int (*rotation)(void*);
    bool ready = false;

    Pdfium() {
        void* library = dlopen("libpdfium.so", RTLD_NOW | RTLD_NOLOAD);
        if (!library) return;
        ready = load(library, "FPDFText_CountChars", countChars)
            && load(library, "FPDFText_GetUnicode", unicode)
            && load(library, "FPDFText_IsGenerated", isGenerated)
            && load(library, "FPDFText_GetFontSize", fontSize)
            && load(library, "FPDFText_GetCharBox", charBox)
            && load(library, "FPDFText_GetCharOrigin", charOrigin)
            && load(library, "FPDFText_GetMatrix", matrix)
            && load(library, "FPDF_GetPageBoundingBox", pageBox)
            && load(library, "FPDFPage_GetRotation", rotation);
    }

private:
    template<class Function>
    static bool load(void* library, const char* name, Function& target) {
        target = reinterpret_cast<Function>(dlsym(library, name));
        return target != nullptr;
    }
};

const Pdfium& pdfium() {
    static const Pdfium instance;
    return instance;
}

jfloatArray floats(JNIEnv* env, const std::vector<jfloat>& values) {
    jfloatArray result = env->NewFloatArray(static_cast<jsize>(values.size()));
    if (result) env->SetFloatArrayRegion(result, 0, static_cast<jsize>(values.size()), values.data());
    return result;
}

constexpr int kMaxChars = 200'000;

}  // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_moe_antimony_hoshi_features_pdf_engine_PdfiumNative_isReady(JNIEnv*, jobject) {
    return pdfium().ready;
}

// left, bottom, right, top of the visible box in user space, then the quarter turns
extern "C" JNIEXPORT jfloatArray JNICALL
Java_moe_antimony_hoshi_features_pdf_engine_PdfiumNative_pageGeometry(JNIEnv* env, jobject, jlong page) {
    Rect box{};
    void* handle = reinterpret_cast<void*>(page);
    if (!pdfium().ready || !pdfium().pageBox(handle, &box)) return nullptr;
    return floats(env, {box.left, box.bottom, box.right, box.top, static_cast<float>(pdfium().rotation(handle))});
}

extern "C" JNIEXPORT jintArray JNICALL
Java_moe_antimony_hoshi_features_pdf_engine_PdfiumNative_textCodePoints(JNIEnv* env, jobject, jlong textPage) {
    if (!pdfium().ready) return nullptr;
    void* handle = reinterpret_cast<void*>(textPage);
    int count = pdfium().countChars(handle);
    if (count < 0 || count > kMaxChars) return nullptr;
    std::vector<jint> values(count);
    for (int i = 0; i < count; ++i) {
        // PDFium inserts line breaks and spaces of its own, they have no position
        values[i] = pdfium().isGenerated(handle, i) == 1 ? 0 : static_cast<jint>(pdfium().unicode(handle, i));
    }
    jintArray result = env->NewIntArray(count);
    if (result) env->SetIntArrayRegion(result, 0, count, values.data());
    return result;
}

// Per character: origin x, y, the x and y axes of the em square, then the ink box l, b, r, t
extern "C" JNIEXPORT jfloatArray JNICALL
Java_moe_antimony_hoshi_features_pdf_engine_PdfiumNative_textGeometry(JNIEnv* env, jobject, jlong textPage) {
    if (!pdfium().ready) return nullptr;
    void* handle = reinterpret_cast<void*>(textPage);
    int count = pdfium().countChars(handle);
    if (count < 0 || count > kMaxChars) return nullptr;
    std::vector<jfloat> values;
    values.reserve(static_cast<size_t>(count) * 10);
    for (int i = 0; i < count; ++i) {
        double x = 0, y = 0, left = 0, right = 0, bottom = 0, top = 0;
        Matrix matrix{};
        pdfium().charOrigin(handle, i, &x, &y);
        pdfium().charBox(handle, i, &left, &right, &bottom, &top);
        pdfium().matrix(handle, i, &matrix);
        auto size = static_cast<float>(pdfium().fontSize(handle, i));
        for (float value : {static_cast<float>(x), static_cast<float>(y),
                            matrix.a * size, matrix.b * size, matrix.c * size, matrix.d * size,
                            static_cast<float>(left), static_cast<float>(bottom),
                            static_cast<float>(right), static_cast<float>(top)}) {
            values.push_back(value);
        }
    }
    return floats(env, values);
}
