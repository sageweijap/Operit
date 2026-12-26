// sherpa-onnx/jni/common.h
//
// Copyright (c)  2024  Xiaomi Corporation

#ifndef SHERPA_ONNX_JNI_COMMON_H_
#define SHERPA_ONNX_JNI_COMMON_H_

#include <cstdint>
#include <string>
#include <string_view>

#if __ANDROID_API__ >= 9
#include <strstream>

#include "android/asset_manager.h"
#include "android/asset_manager_jni.h"
#endif

#if defined(_WIN32)
#if defined(SHERPA_ONNX_BUILD_SHARED_LIBS)
#define SHERPA_ONNX_EXPORT __declspec(dllexport)
#define SHERPA_ONNX_IMPORT __declspec(dllimport)
#else
#define SHERPA_ONNX_EXPORT
#define SHERPA_ONNX_IMPORT
#endif
#else  // WIN32
#define SHERPA_ONNX_EXPORT __attribute__((visibility("default")))

#define SHERPA_ONNX_IMPORT SHERPA_ONNX_EXPORT
#endif  // WIN32

#if defined(SHERPA_ONNX_BUILD_MAIN_LIB)
#define SHERPA_ONNX_API SHERPA_ONNX_EXPORT
#else
#define SHERPA_ONNX_API SHERPA_ONNX_IMPORT
#endif

// If you use ndk, you can find "jni.h" inside
// android-ndk/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/include
#include "jni.h"  // NOLINT

#define SHERPA_ONNX_EXTERN_C extern "C" SHERPA_ONNX_API

// defined in jni.cc
jobject NewInteger(JNIEnv *env, int32_t value);
jobject NewFloat(JNIEnv *env, float value);

// ---------------------------------------------------------------------------
// [vc64 ARM32 backport] UTF-8 sanitation helpers + SafeNewStringUTF.
//
// Backported from sherpa-onnx PR #3527 (RemoveInvalidUtf8Sequences) and
// upstream master (Utf8ToUtf32 / Utf8ToUtf16 from csrc/text-utils.cc,
// SafeNewStringUTF from sherpa-onnx/jni/common.h).
//
// Root cause fixed here: NewStringUTF expects *modified* UTF-8 and CheckJNI
// aborts on ill-formed input (e.g. a truncated 3-byte CJK sequence such as
// 0xe5 0xb0 produced by Whisper token boundaries ->
// "input is not valid Modified UTF-8 ... in call to NewStringUTF").
//
// These helpers are intentionally self-contained: v1.10.11's
// csrc/text-utils.cc has no such functions, and adding them there would
// require patching csrc/CMakeLists.txt as well.
// ---------------------------------------------------------------------------

namespace sherpa_onnx_jni {

static inline bool InRange(uint8_t x, uint8_t low, uint8_t high) {
  return low <= x && x <= high;
}

// Strip invalid UTF-8 byte sequences (backport of PR #3527; LOGE removed to
// keep this header dependency-free).
static inline std::string RemoveInvalidUtf8Sequences(
    const std::string &text) {
  int32_t n = static_cast<int32_t>(text.size());

  std::string ans;
  ans.reserve(n);

  int32_t i = 0;
  const uint8_t *p = reinterpret_cast<const uint8_t *>(text.data());
  while (i < n) {
    if (p[i] <= 0x7f) {
      ans.append(text, i, 1);
      i += 1;
      continue;
    }

    if (InRange(p[i], 0xc2, 0xdf) && i + 1 < n &&
        InRange(p[i + 1], 0x80, 0xbf)) {
      ans.append(text, i, 2);
      i += 2;
      continue;
    }

    if (p[i] == 0xe0 && i + 2 < n && InRange(p[i + 1], 0xa0, 0xbf) &&
        InRange(p[i + 2], 0x80, 0xbf)) {
      ans.append(text, i, 3);
      i += 3;
      continue;
    }

    if (InRange(p[i], 0xe1, 0xec) && i + 2 < n &&
        InRange(p[i + 1], 0x80, 0xbf) && InRange(p[i + 2], 0x80, 0xbf)) {
      ans.append(text, i, 3);
      i += 3;
      continue;
    }

    if (p[i] == 0xed && i + 2 < n && InRange(p[i + 1], 0x80, 0x9f) &&
        InRange(p[i + 2], 0x80, 0xbf)) {
      ans.append(text, i, 3);
      i += 3;
      continue;
    }

    if (InRange(p[i], 0xee, 0xef) && i + 2 < n &&
        InRange(p[i + 1], 0x80, 0xbf) && InRange(p[i + 2], 0x80, 0xbf)) {
      ans.append(text, i, 3);
      i += 3;
      continue;
    }

    if (p[i] == 0xf0 && i + 3 < n && InRange(p[i + 1], 0x90, 0xbf) &&
        InRange(p[i + 2], 0x80, 0xbf) && InRange(p[i + 3], 0x80, 0xbf)) {
      ans.append(text, i, 4);
      i += 4;
      continue;
    }

    if (InRange(p[i], 0xf1, 0xf3) && i + 3 < n &&
        InRange(p[i + 1], 0x80, 0xbf) && InRange(p[i + 2], 0x80, 0xbf) &&
        InRange(p[i + 3], 0x80, 0xbf)) {
      ans.append(text, i, 4);
      i += 4;
      continue;
    }

    if (p[i] == 0xf4 && i + 3 < n && InRange(p[i + 1], 0x80, 0x8f) &&
        InRange(p[i + 2], 0x80, 0xbf) && InRange(p[i + 3], 0x80, 0xbf)) {
      ans.append(text, i, 4);
      i += 4;
      continue;
    }

    // Invalid lead byte (C0, C1, F5..FF) or bare continuation byte.
    i += 1;
  }

  return ans;
}

// Convert UTF-8 to UTF-32 with validation, replacing the maximal subpart of
// each ill-formed subsequence with U+FFFD (backport from master
// csrc/text-utils.cc; RFC 3629 / Unicode Table 3-7).
static inline std::u32string Utf8ToUtf32(std::string_view str) {
  std::u32string out;
  out.reserve(str.size());

  const auto *p = reinterpret_cast<const uint8_t *>(str.data());
  const auto *end = p + str.size();

  while (p < end) {
    uint8_t b0 = *p;
    if (b0 <= 0x7F) {
      // ASCII
      out.push_back(static_cast<char32_t>(b0));
      ++p;
    } else if (InRange(b0, 0xC2, 0xDF)) {
      // 2-byte: U+0080..U+07FF (C2..DF starts at C2 to reject overlongs)
      if (p + 1 < end && InRange(p[1], 0x80, 0xBF)) {
        char32_t cp = (static_cast<char32_t>(b0 & 0x1F) << 6) | (p[1] & 0x3F);
        out.push_back(cp);
        p += 2;
      } else {
        out.push_back(0xFFFD);
        ++p;
      }
    } else if (b0 == 0xE0) {
      // 3-byte: U+0800..U+0FFF — second byte must be A0..BF (reject overlongs)
      if (p + 2 < end && InRange(p[1], 0xA0, 0xBF) &&
          InRange(p[2], 0x80, 0xBF)) {
        char32_t cp = (static_cast<char32_t>(b0 & 0x0F) << 12) |
                      (static_cast<char32_t>(p[1] & 0x3F) << 6) | (p[2] & 0x3F);
        out.push_back(cp);
        p += 3;
      } else {
        out.push_back(0xFFFD);
        ++p;
      }
    } else if (InRange(b0, 0xE1, 0xEC)) {
      // 3-byte: U+1000..U+CFFF
      if (p + 2 < end && InRange(p[1], 0x80, 0xBF) &&
          InRange(p[2], 0x80, 0xBF)) {
        char32_t cp = (static_cast<char32_t>(b0 & 0x0F) << 12) |
                      (static_cast<char32_t>(p[1] & 0x3F) << 6) | (p[2] & 0x3F);
        out.push_back(cp);
        p += 3;
      } else {
        out.push_back(0xFFFD);
        ++p;
      }
    } else if (b0 == 0xED) {
      // 3-byte: U+D000..U+D7FF — second byte must be 80..9F (reject surrogates)
      if (p + 2 < end && InRange(p[1], 0x80, 0x9F) &&
          InRange(p[2], 0x80, 0xBF)) {
        char32_t cp = (static_cast<char32_t>(b0 & 0x0F) << 12) |
                      (static_cast<char32_t>(p[1] & 0x3F) << 6) | (p[2] & 0x3F);
        out.push_back(cp);
        p += 3;
      } else {
        out.push_back(0xFFFD);
        ++p;
      }
    } else if (InRange(b0, 0xEE, 0xEF)) {
      // 3-byte: U+E000..U+FFFF
      if (p + 2 < end && InRange(p[1], 0x80, 0xBF) &&
          InRange(p[2], 0x80, 0xBF)) {
        char32_t cp = (static_cast<char32_t>(b0 & 0x0F) << 12) |
                      (static_cast<char32_t>(p[1] & 0x3F) << 6) | (p[2] & 0x3F);
        out.push_back(cp);
        p += 3;
      } else {
        out.push_back(0xFFFD);
        ++p;
      }
    } else if (b0 == 0xF0) {
      // 4-byte: U+10000..U+3FFFF — second byte must be 90..BF (reject
      // overlongs)
      if (p + 3 < end && InRange(p[1], 0x90, 0xBF) &&
          InRange(p[2], 0x80, 0xBF) && InRange(p[3], 0x80, 0xBF)) {
        char32_t cp = (static_cast<char32_t>(b0 & 0x07) << 18) |
                      (static_cast<char32_t>(p[1] & 0x3F) << 12) |
                      (static_cast<char32_t>(p[2] & 0x3F) << 6) | (p[3] & 0x3F);
        out.push_back(cp);
        p += 4;
      } else {
        out.push_back(0xFFFD);
        ++p;
      }
    } else if (InRange(b0, 0xF1, 0xF3)) {
      // 4-byte: U+40000..U+FFFFF
      if (p + 3 < end && InRange(p[1], 0x80, 0xBF) &&
          InRange(p[2], 0x80, 0xBF) && InRange(p[3], 0x80, 0xBF)) {
        char32_t cp = (static_cast<char32_t>(b0 & 0x07) << 18) |
                      (static_cast<char32_t>(p[1] & 0x3F) << 12) |
                      (static_cast<char32_t>(p[2] & 0x3F) << 6) | (p[3] & 0x3F);
        out.push_back(cp);
        p += 4;
      } else {
        out.push_back(0xFFFD);
        ++p;
      }
    } else if (b0 == 0xF4) {
      // 4-byte: U+100000..U+10FFFF — second byte must be 80..8F (reject >
      // U+10FFFF)
      if (p + 3 < end && InRange(p[1], 0x80, 0x8F) &&
          InRange(p[2], 0x80, 0xBF) && InRange(p[3], 0x80, 0xBF)) {
        char32_t cp = (static_cast<char32_t>(b0 & 0x07) << 18) |
                      (static_cast<char32_t>(p[1] & 0x3F) << 12) |
                      (static_cast<char32_t>(p[2] & 0x3F) << 6) | (p[3] & 0x3F);
        out.push_back(cp);
        p += 4;
      } else {
        out.push_back(0xFFFD);
        ++p;
      }
    } else {
      // Invalid lead byte (C0, C1, F5..FF, or bare continuation 80..BF)
      out.push_back(0xFFFD);
      ++p;
    }
  }

  return out;
}

// Convert UTF-32 to UTF-16, encoding supplementary code points as surrogate
// pairs (backport from master csrc/text-utils.cc).
static inline std::u16string Utf8ToUtf16(const std::string &str) {
  std::u16string out;
  out.reserve(str.size());

  // Utf8ToUtf32 never returns surrogates or code points above U+10FFFF
  for (char32_t cp : Utf8ToUtf32(str)) {
    if (cp >= 0x10000) {
      cp -= 0x10000;
      out.push_back(static_cast<char16_t>(0xD800 + (cp >> 10)));
      out.push_back(static_cast<char16_t>(0xDC00 + (cp & 0x3FF)));
    } else {
      out.push_back(static_cast<char16_t>(cp));
    }
  }

  return out;
}

}  // namespace sherpa_onnx_jni

// Create a Java string from UTF-8 text. Invalid UTF-8 byte sequences are
// stripped first. This prevents JNI crashes when the ASR model outputs
// invalid UTF-8 (e.g. a truncated CJK sequence at a Whisper token boundary).
//
// NewStringUTF is not used since it expects modified UTF-8. Given a 4-byte
// sequence (a code point above U+FFFF, e.g., an emoji), it returns garbage
// and drops characters at the end of the string.
inline jstring SafeNewStringUTF(JNIEnv *env, const std::string &s) {
  std::u16string u16 = sherpa_onnx_jni::Utf8ToUtf16(
      sherpa_onnx_jni::RemoveInvalidUtf8Sequences(s));
  static_assert(sizeof(jchar) == sizeof(char16_t), "jchar must be 16-bit");
  return env->NewString(reinterpret_cast<const jchar *>(u16.data()),
                        static_cast<jsize>(u16.size()));
}

inline jstring SafeNewStringUTF(JNIEnv *env, const char *s) {
  if (!s) return env->NewStringUTF("");
  return SafeNewStringUTF(env, std::string(s));
}

#endif  // SHERPA_ONNX_JNI_COMMON_H_