// JNI bridge between android-overlay/BergamotNative.kt and Mozilla's Bergamot translator
// (mozilla/translations inference/, MPL-2.0). See docs/translation-engine.md.
//
// Threading: one BlockingService per handle; the Kotlin side serialises every call on a single
// thread, so no locking is done here. Marian aborts are turned into exceptions so a bad model
// file is reported to the user instead of killing the app.
#include <jni.h>

#include <exception>
#include <memory>
#include <string>
#include <utility>
#include <vector>

#include "common/logging.h"
#include "translator/parser.h"
#include "translator/response.h"
#include "translator/response_options.h"
#include "translator/service.h"
#include "translator/translation_model.h"

using marian::bergamot::BlockingService;
using marian::bergamot::Response;
using marian::bergamot::ResponseOptions;
using marian::bergamot::TranslationModel;

namespace {

struct ModelHandle {
  std::shared_ptr<TranslationModel> model;
};

// Defence in depth: Kotlin caps input at TranslationText.MAX_INPUT_CHARS (2,000 UTF-16 units, at most 6,000 UTF-8
// bytes); configs are a few hundred bytes. Anything larger is rejected before it reaches the engine.
constexpr jsize kMaxTextBytes = 16 * 1024;
constexpr jsize kMaxConfigBytes = 16 * 1024;

void throwJava(JNIEnv *env, const char *message) {
  if (env->ExceptionCheck()) return;
  jclass cls = env->FindClass("java/lang/IllegalStateException");
  if (cls != nullptr) env->ThrowNew(cls, message);
}

/** Sets [ok] to false (with a pending Java exception) on null input, JNI failure or more than [maxBytes]. */
std::string toUtf8(JNIEnv *env, jstring value, jsize maxBytes, bool &ok) {
  ok = false;
  if (value == nullptr) {
    throwJava(env, "Missing text");
    return {};
  }
  // GetStringUTFChars returns modified UTF-8 (wrong for non-BMP characters), so go through
  // String.getBytes("UTF-8") instead.
  jclass stringClass = env->GetObjectClass(value);
  jmethodID getBytes = env->GetMethodID(stringClass, "getBytes", "(Ljava/lang/String;)[B");
  env->DeleteLocalRef(stringClass);
  if (getBytes == nullptr) return {};
  jstring charset = env->NewStringUTF("UTF-8");
  if (charset == nullptr) return {};
  auto bytes = static_cast<jbyteArray>(env->CallObjectMethod(value, getBytes, charset));
  env->DeleteLocalRef(charset);
  if (env->ExceptionCheck() || bytes == nullptr) return {};
  jsize length = env->GetArrayLength(bytes);
  if (length > maxBytes) {
    env->DeleteLocalRef(bytes);
    throwJava(env, "Text is too long to translate at once");
    return {};
  }
  std::string out(static_cast<size_t>(length), '\0');
  env->GetByteArrayRegion(bytes, 0, length, reinterpret_cast<jbyte *>(out.data()));
  env->DeleteLocalRef(bytes);
  ok = !env->ExceptionCheck();
  return out;
}

jstring fromUtf8(JNIEnv *env, const std::string &value) {
  jbyteArray bytes = env->NewByteArray(static_cast<jsize>(value.size()));
  if (bytes == nullptr) return nullptr;
  env->SetByteArrayRegion(bytes, 0, static_cast<jsize>(value.size()), reinterpret_cast<const jbyte *>(value.data()));
  jclass stringClass = env->FindClass("java/lang/String");
  jmethodID ctor = stringClass == nullptr ? nullptr : env->GetMethodID(stringClass, "<init>", "([BLjava/lang/String;)V");
  jstring charset = ctor == nullptr ? nullptr : env->NewStringUTF("UTF-8");
  jstring result = nullptr;
  if (charset != nullptr) result = static_cast<jstring>(env->NewObject(stringClass, ctor, bytes, charset));
  if (charset != nullptr) env->DeleteLocalRef(charset);
  env->DeleteLocalRef(bytes);
  if (stringClass != nullptr) env->DeleteLocalRef(stringClass);
  return result;
}

template <class F>
auto guarded(JNIEnv *env, F &&body) -> decltype(body()) {
  try {
    return body();
  } catch (const std::exception &e) {
    throwJava(env, e.what());
  } catch (...) {
    throwJava(env, "Unknown translation engine error");
  }
  return decltype(body())();
}

}  // namespace

#define JNI_FN(name) Java_com_meta_wearable_dat_externalsampleapps_cameraaccess_translation_BergamotNative_##name

extern "C" {

JNIEXPORT jlong JNICALL JNI_FN(nativeCreateService)(JNIEnv *env, jobject) {
  return guarded(env, [&]() -> jlong {
    marian::setThrowExceptionOnAbort(true);
    BlockingService::Config config;
    config.cacheSize = 0;  // no retention of translated text
    config.logger.level = "off";
    return reinterpret_cast<jlong>(new BlockingService(config));
  });
}

JNIEXPORT void JNICALL JNI_FN(nativeDestroyService)(JNIEnv *, jobject, jlong service) {
  delete reinterpret_cast<BlockingService *>(service);
}

/** [config] is a Marian YAML config with absolute model/vocab/shortlist paths (MarianConfig in TranslationCore.kt). */
JNIEXPORT jlong JNICALL JNI_FN(nativeLoadModel)(JNIEnv *env, jobject, jstring config) {
  return guarded(env, [&]() -> jlong {
    bool ok = false;
    std::string yaml = toUtf8(env, config, kMaxConfigBytes, ok);
    if (!ok) return 0;
    auto options = marian::bergamot::parseOptionsFromString(yaml, /*validate=*/false);
    auto handle = std::make_unique<ModelHandle>();
    handle->model = std::make_shared<TranslationModel>(options, /*replicas=*/1);
    return reinterpret_cast<jlong>(handle.release());
  });
}

JNIEXPORT void JNICALL JNI_FN(nativeFreeModel)(JNIEnv *, jobject, jlong model) {
  delete reinterpret_cast<ModelHandle *>(model);
}

/** Translate with [first]; when [second] is non-zero, pivot first -> second (e.g. ru->en->uk). */
JNIEXPORT jstring JNICALL JNI_FN(nativeTranslate)(JNIEnv *env, jobject, jlong service, jlong first, jlong second,
                                                  jstring text) {
  return guarded(env, [&]() -> jstring {
    auto *svc = reinterpret_cast<BlockingService *>(service);
    auto *a = reinterpret_cast<ModelHandle *>(first);
    auto *b = reinterpret_cast<ModelHandle *>(second);
    if (svc == nullptr || a == nullptr) {
      throwJava(env, "Translation engine is not loaded");
      return nullptr;
    }
    bool ok = false;
    std::vector<std::string> sources{toUtf8(env, text, kMaxTextBytes, ok)};
    if (!ok) return nullptr;
    std::vector<ResponseOptions> options(1);
    std::vector<Response> responses = b == nullptr
                                          ? svc->translateMultiple(a->model, std::move(sources), options)
                                          : svc->pivotMultiple(a->model, b->model, std::move(sources), options);
    if (responses.empty()) return fromUtf8(env, "");
    return fromUtf8(env, responses.front().target.text);
  });
}

}  // extern "C"
