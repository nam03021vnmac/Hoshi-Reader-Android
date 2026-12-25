// Reads the PDFium values the pdfiumandroid binding doesn't expose: exact page boxes, each
// character's origin and matrix, and the images on a page. libpdfium.so comes from that binding and is already
// loaded, so its public C API is looked up here instead of being linked.
//
// PDFium isn't thread-safe. Callers hold the same lock as every other PDFium call.

#include <dlfcn.h>
#include <jni.h>

#include <vector>

namespace {

struct Matrix { float a, b, c, d, e, f; };
struct Rect { float left, top, right, bottom; };

// FPDF_IMAGEOBJ_METADATA
struct ImageMetadata {
    unsigned int width, height;
    float horizontalDpi, verticalDpi;
    unsigned int bitsPerPixel;
    int colorspace, markedContentId;
};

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
    int (*countObjects)(void*);
    void* (*object)(void*, int);
    int (*objectType)(void*);
    int (*objectMatrix)(void*, Matrix*);
    int (*countFormObjects)(void*);
    void* (*formObject)(void*, unsigned long);
    int (*imageMetadata)(void*, void*, ImageMetadata*);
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
            && load(library, "FPDFPage_GetRotation", rotation)
            && load(library, "FPDFPage_CountObjects", countObjects)
            && load(library, "FPDFPage_GetObject", object)
            && load(library, "FPDFPageObj_GetType", objectType)
            && load(library, "FPDFPageObj_GetMatrix", objectMatrix)
            && load(library, "FPDFFormObj_CountObjects", countFormObjects)
            && load(library, "FPDFFormObj_GetObject", formObject)
            && load(library, "FPDFImageObj_GetImageMetadata", imageMetadata);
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
constexpr int kMaxObjects = 200'000;
constexpr int kMaxFormDepth = 8;
constexpr int kImageObject = 3;
constexpr int kFormObject = 5;

// Applies inner first
Matrix concat(const Matrix& inner, const Matrix& outer) {
    return {
        inner.a * outer.a + inner.b * outer.c, inner.a * outer.b + inner.b * outer.d,
        inner.c * outer.a + inner.d * outer.c, inner.c * outer.b + inner.d * outer.d,
        inner.e * outer.a + inner.f * outer.c + outer.e, inner.e * outer.b + inner.f * outer.d + outer.f,
    };
}

struct ImageScan {
    void* page;
    int objects;
    std::vector<jfloat> values;

    void visit(void* object, const Matrix& outer, int depth) {
        if (!object || ++objects > kMaxObjects) return;
        int type = pdfium().objectType(object);
        if (type != kImageObject && type != kFormObject) return;
        Matrix own{};
        if (!pdfium().objectMatrix(object, &own)) return;
        Matrix matrix = concat(own, outer);
        if (type == kFormObject) {
            if (depth == kMaxFormDepth) return;
            int count = pdfium().countFormObjects(object);
            for (int i = 0; i < count && objects <= kMaxObjects; ++i) {
                visit(pdfium().formObject(object, static_cast<unsigned long>(i)), matrix, depth + 1);
            }
            return;
        }
        ImageMetadata image{};
        if (!pdfium().imageMetadata(object, page, &image)) return;
        values.insert(values.end(), {
            static_cast<float>(image.width), static_cast<float>(image.height), static_cast<float>(image.bitsPerPixel),
            matrix.a, matrix.b, matrix.c, matrix.d, matrix.e, matrix.f,
        });
    }
};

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

// Per image, also in forms: width, height, bits per pixel, then the matrix that places it in user space
extern "C" JNIEXPORT jfloatArray JNICALL
Java_moe_antimony_hoshi_features_pdf_engine_PdfiumNative_pageImages(JNIEnv* env, jobject, jlong page) {
    if (!pdfium().ready) return nullptr;
    ImageScan scan{reinterpret_cast<void*>(page), 0, {}};
    int count = pdfium().countObjects(scan.page);
    for (int i = 0; i < count && scan.objects <= kMaxObjects; ++i) {
        scan.visit(pdfium().object(scan.page, i), {1, 0, 0, 1, 0, 0}, 0);
    }
    return floats(env, scan.values);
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
