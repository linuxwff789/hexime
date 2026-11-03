// SPDX-License-Identifier: GPL-3.0-or-later
//
// hexime 输入法 · librime JNI 封装
// 对应 Kotlin 侧 com.hexime.ime.engine.RimeNative。

#include <jni.h>

#include <android/log.h>
#include <rime_api.h>

#include <cstring>
#include <exception>
#include <string>
#include <vector>

#define LOG_TAG "HeximeRime"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

// rime_require_module_* 是 C++ 链接（定义时无 extern "C"），不能包 extern "C"。
#ifdef HEXIME_FORCE_LINK_PLUGINS
void rime_require_module_lua();
static void force_link_modules() {
  rime_require_module_lua();
}
#else
static void force_link_modules() {}
#endif

static RimeApi* g_rime = nullptr;
static bool g_initialized = false;

static RimeApi* api() {
  if (g_rime == nullptr) g_rime = rime_get_api();
  return g_rime;
}

static void to_string(JNIEnv* env, jstring s, std::string* out) {
  out->clear();
  if (s == nullptr) return;
  const char* c = env->GetStringUTFChars(s, nullptr);
  if (c != nullptr) {
    out->assign(c);
    env->ReleaseStringUTFChars(s, c);
  }
}

static jobjectArray to_string_array(JNIEnv* env, const std::vector<std::string>& items) {
  jclass string_class = env->FindClass("java/lang/String");
  jobjectArray arr =
      env->NewObjectArray(static_cast<jsize>(items.size()), string_class, nullptr);
  for (jsize i = 0; i < static_cast<jsize>(items.size()); ++i) {
    jstring s = env->NewStringUTF(items[i].c_str());
    env->SetObjectArrayElement(arr, i, s);
    env->DeleteLocalRef(s);
  }
  return arr;
}

extern "C" {

JNIEXPORT jboolean JNICALL
Java_com_hexime_ime_engine_RimeNative_init(JNIEnv* env, jobject, jstring j_shared,
                                           jstring j_user, jstring j_log,
                                           jstring j_dist_name, jstring j_dist_version) {
  RimeApi* rime = api();
  if (rime == nullptr) return JNI_FALSE;
  force_link_modules();

  std::string shared, user, log_dir, dist_name, dist_version;
  to_string(env, j_shared, &shared);
  to_string(env, j_user, &user);
  to_string(env, j_log, &log_dir);
  to_string(env, j_dist_name, &dist_name);
  to_string(env, j_dist_version, &dist_version);

  RIME_STRUCT(RimeTraits, traits);
  traits.shared_data_dir = shared.c_str();
  traits.user_data_dir = user.c_str();
  traits.log_dir = log_dir.c_str();
  traits.distribution_name = dist_name.c_str();
  traits.distribution_code_name = "hexime";
  traits.distribution_version = dist_version.c_str();
  traits.app_name = "rime.hexime";

  rime->setup(&traits);
  rime->initialize(&traits);
  g_initialized = true;
  LOGI("initialized: shared=%s user=%s", shared.c_str(), user.c_str());
  return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_com_hexime_ime_engine_RimeNative_deploy(JNIEnv*, jobject, jboolean full_check) {
  RimeApi* rime = api();
  if (rime == nullptr) return JNI_FALSE;
  // 部署要编译/加载所有方案，同样可能抛异常（某个方案的数据坏了）
  Bool started = False;
  try {
    started = rime->start_maintenance(full_check ? True : False);
    if (started) rime->join_maintenance_thread();
  } catch (const std::exception& e) {
    LOGE("deploy 抛异常: %s", e.what());
    return JNI_FALSE;
  } catch (...) {
    LOGE("deploy 抛未知异常");
    return JNI_FALSE;
  }
  return started ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_hexime_ime_engine_RimeNative_createSession(JNIEnv*, jobject) {
  RimeApi* rime = api();
  if (rime == nullptr) return 0;
  // 建会话会去加载当前方案的码表。码表损坏（例如被截成 0 字节）时 librime 会抛
  // C++ 异常，异常穿过 JNI 边界会直接 abort 整个进程 —— 用户看到的就是"打不开"。
  // 这里兜住，退化成"没会话"，而不是整个输入法挂掉。
  try {
    return static_cast<jlong>(rime->create_session());
  } catch (const std::exception& e) {
    LOGE("create_session 抛异常: %s", e.what());
  } catch (...) {
    LOGE("create_session 抛未知异常");
  }
  return 0;
}

JNIEXPORT void JNICALL
Java_com_hexime_ime_engine_RimeNative_destroySession(JNIEnv*, jobject, jlong sid) {
  RimeApi* rime = api();
  if (rime != nullptr) rime->destroy_session(static_cast<RimeSessionId>(sid));
}

JNIEXPORT jboolean JNICALL
Java_com_hexime_ime_engine_RimeNative_selectSchema(JNIEnv* env, jobject, jlong sid,
                                                   jstring j_schema) {
  RimeApi* rime = api();
  if (rime == nullptr) return JNI_FALSE;
  std::string schema;
  to_string(env, j_schema, &schema);
  if (schema.empty()) return JNI_FALSE;
  // 同 create_session：切方案要加载码表，损坏的码表会把异常抛到 JNI 边界外。
  try {
    return rime->select_schema(static_cast<RimeSessionId>(sid), schema.c_str()) ? JNI_TRUE
                                                                                 : JNI_FALSE;
  } catch (const std::exception& e) {
    LOGE("select_schema(%s) 抛异常: %s", schema.c_str(), e.what());
  } catch (...) {
    LOGE("select_schema(%s) 抛未知异常", schema.c_str());
  }
  return JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_hexime_ime_engine_RimeNative_currentSchema(JNIEnv* env, jobject, jlong sid) {
  RimeApi* rime = api();
  if (rime == nullptr) return env->NewStringUTF("");
  char buffer[256] = {0};
  if (rime->get_current_schema(static_cast<RimeSessionId>(sid), buffer, sizeof(buffer))) {
    return env->NewStringUTF(buffer);
  }
  return env->NewStringUTF("");
}

JNIEXPORT jboolean JNICALL
Java_com_hexime_ime_engine_RimeNative_processKey(JNIEnv*, jobject, jlong sid,
                                                 jint key_sym, jint mask) {
  RimeApi* rime = api();
  if (rime == nullptr) return JNI_FALSE;
  return rime->process_key(static_cast<RimeSessionId>(sid), key_sym, mask) ? JNI_TRUE
                                                                           : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_hexime_ime_engine_RimeNative_selectCandidate(JNIEnv*, jobject, jlong sid,
                                                      jint index) {
  RimeApi* rime = api();
  if (rime == nullptr || index < 0) return JNI_FALSE;
  // index 是**当前页**里的第几个（候选栏点击、数字键选第 n 个都按页内下标）。
  // 必须用 select_candidate_on_current_page，不能用 select_candidate：
  // 后者收的是**全局**候选下标（MergedTranslation 里的绝对位置），把页内下标
  // 直接传进去，第 2 页点第 1 个就会选中全局第 0 个 —— 表现正是
  // 「翻页后点上屏的还是第一页的候选」。librime 内部按 schema 的 page_size
  // 把页内下标换算成绝对下标（page_start = selected_index / page_size * page_size）。
  return rime->select_candidate_on_current_page(
             static_cast<RimeSessionId>(sid), static_cast<size_t>(index))
             ? JNI_TRUE
             : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_com_hexime_ime_engine_RimeNative_composition(JNIEnv* env, jobject, jlong sid) {
  RimeApi* rime = api();
  if (rime == nullptr) return env->NewStringUTF("");
  RIME_STRUCT(RimeContext, ctx);
  if (!rime->get_context(static_cast<RimeSessionId>(sid), &ctx)) {
    return env->NewStringUTF("");
  }
  jstring result =
      env->NewStringUTF(ctx.composition.preedit ? ctx.composition.preedit : "");
  rime->free_context(&ctx);
  return result;
}

JNIEXPORT jobjectArray JNICALL
Java_com_hexime_ime_engine_RimeNative_candidates(JNIEnv* env, jobject, jlong sid) {
  RimeApi* rime = api();
  std::vector<std::string> out;
  if (rime == nullptr) return to_string_array(env, out);

  RIME_STRUCT(RimeContext, ctx);
  if (rime->get_context(static_cast<RimeSessionId>(sid), &ctx)) {
    for (int i = 0; i < ctx.menu.num_candidates; ++i) {
      const RimeCandidate& c = ctx.menu.candidates[i];
      std::string item = c.text ? c.text : "";
      if (c.comment && c.comment[0] != '\0') {
        item += '\t';
        item += c.comment;
      }
      out.push_back(std::move(item));
    }
    rime->free_context(&ctx);
  }
  return to_string_array(env, out);
}

JNIEXPORT jobjectArray JNICALL
Java_com_hexime_ime_engine_RimeNative_snapshot(JNIEnv* env, jobject, jlong sid) {
  // 一次 JNI 拿齐按键后要刷新的全部状态（原来是 composition/candidates/pageInfo 三次往返）：
  //   [0] 组合串  [1] 页码  [2] 是否末页("1"/"0")  [3..] 候选（"text\tcomment"，无 comment 时就是 "text"）
  // comment 必须带上：反查的编码就是 reverse_lookup_translator 填在这一项里的，
  // 不带的话候选栏只能显示字、看不到码。常规输入时 comment 为空串、不拼 '\t'，
  // 多出来的开销只是 String 末尾可能多几个字节。
  RimeApi* rime = api();
  std::vector<std::string> out;
  if (rime != nullptr) {
    RIME_STRUCT(RimeContext, ctx);
    if (rime->get_context(static_cast<RimeSessionId>(sid), &ctx)) {
      out.emplace_back(ctx.composition.preedit ? ctx.composition.preedit : "");
      out.emplace_back(std::to_string(ctx.menu.page_no));
      out.emplace_back(ctx.menu.is_last_page ? "1" : "0");
      for (int i = 0; i < ctx.menu.num_candidates; ++i) {
        const RimeCandidate& c = ctx.menu.candidates[i];
        std::string item = c.text ? c.text : "";
        if (c.comment && c.comment[0] != '\0') {
          item += '\t';
          item += c.comment;
        }
        out.push_back(std::move(item));
      }
      rime->free_context(&ctx);
    }
  }
  return to_string_array(env, out);
}

JNIEXPORT jintArray JNICALL
Java_com_hexime_ime_engine_RimeNative_pageInfo(JNIEnv* env, jobject, jlong sid) {
  RimeApi* rime = api();
  jint values[2] = {0, 1};
  if (rime != nullptr) {
    RIME_STRUCT(RimeContext, ctx);
    if (rime->get_context(static_cast<RimeSessionId>(sid), &ctx)) {
      values[0] = ctx.menu.page_no;
      values[1] = ctx.menu.is_last_page ? 1 : 0;
      rime->free_context(&ctx);
    }
  }
  jintArray result = env->NewIntArray(2);
  env->SetIntArrayRegion(result, 0, 2, values);
  return result;
}

JNIEXPORT jstring JNICALL
Java_com_hexime_ime_engine_RimeNative_commit(JNIEnv* env, jobject, jlong sid) {
  RimeApi* rime = api();
  if (rime == nullptr) return env->NewStringUTF("");
  RIME_STRUCT(RimeCommit, commit);
  if (rime->get_commit(static_cast<RimeSessionId>(sid), &commit)) {
    jstring result = env->NewStringUTF(commit.text ? commit.text : "");
    rime->free_commit(&commit);
    return result;
  }
  return env->NewStringUTF("");
}

JNIEXPORT void JNICALL
Java_com_hexime_ime_engine_RimeNative_clearComposition(JNIEnv*, jobject, jlong sid) {
  RimeApi* rime = api();
  if (rime != nullptr) rime->clear_composition(static_cast<RimeSessionId>(sid));
}

JNIEXPORT void JNICALL
Java_com_hexime_ime_engine_RimeNative_setOption(JNIEnv* env, jobject, jlong sid,
                                                jstring j_name, jboolean value) {
  RimeApi* rime = api();
  if (rime == nullptr) return;
  std::string name;
  to_string(env, j_name, &name);
  rime->set_option(static_cast<RimeSessionId>(sid), name.c_str(), value ? True : False);
}

JNIEXPORT jstring JNICALL
Java_com_hexime_ime_engine_RimeNative_version(JNIEnv* env, jobject) {
  RimeApi* rime = api();
  const char* version = (rime != nullptr) ? rime->get_version() : nullptr;
  return env->NewStringUTF(version ? version : "unknown");
}

JNIEXPORT void JNICALL
Java_com_hexime_ime_engine_RimeNative_shutdown(JNIEnv*, jobject) {
  RimeApi* rime = api();
  if (rime != nullptr && g_initialized) {
    rime->cleanup_all_sessions();
    rime->finalize();
    g_initialized = false;
    LOGI("finalized");
  }
}

}  // extern "C"
