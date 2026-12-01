// 九键（T9）双轨智能纠错插件（librime Translator）：
//   · 轨道 1（即时物理层）：基于真实手指边缘落点的 3×3 邻键误触纠错；
//   · 轨道 2（个人自学习层）：基于「退格/重输/拼音串编辑 → 重打」自动积累的个人错题本，
//     O(1) 哈希匹配，与万象主词库和 zc 造词库完全物理隔离。
#ifndef RIME_T9_CORRECTION_TRANSLATOR_H_
#define RIME_T9_CORRECTION_TRANSLATOR_H_

#include <mutex>
#include <string>
#include <unordered_map>
#include <vector>

#include "t9_correction_core.h"

#ifndef T9_ALGO_ONLY_BUILD
#include <rime/dict/dictionary.h>
#include <rime/dict/user_dictionary.h>
#include <rime/gear/translator_commons.h>
#include <rime/translation.h>
#include <rime/translator.h>
#endif

namespace rime {

inline constexpr char kT9CorrectionCommentPrefix = '\x1F';
inline constexpr const char* kT9CorrectionCandidateType = "t9_correction";

// 已达激活门槛的个人错题本词条（由 Kotlin 侧持久化并同步到内存）
struct T9PersonalTypoEntry {
  std::string text;
  std::string pinyin;
  int count = 0;
};

// 线程安全侧信道：Kotlin ↔ 插件
class T9CorrectionState {
 public:
  static T9CorrectionState& Instance();

  void SetEnabled(bool enabled);
  bool enabled() const;

  void PushTap(char digit, float off_x, float off_y, bool has_offset);
  void PopTap();
  void ClearTaps();
  void TrimToLength(size_t len);

  void SetChannelParams(float sigma_x, float sigma_y);
  float sigma_x() const;
  float sigma_y() const;

  // 批量更新已激活的个人错题本（每行格式：wrongDigits\ttext\tpinyin\tcount）
  void SyncPersonalTypos(const std::string& serialized);
  std::vector<T9PersonalTypoEntry> LookupPersonalTypos(const std::string& wrong_digits) const;

  bool AlignTapsFor(const std::string& code, std::vector<T9TapInfo>* out) const;

  static constexpr size_t kMaxTaps = 16;

 private:
  T9CorrectionState() = default;
  mutable std::mutex mutex_;
  bool enabled_ = false;
  std::vector<T9TapInfo> taps_;
  float sigma_x_ = 0.0f;
  float sigma_y_ = 0.0f;
  std::unordered_map<std::string, std::vector<T9PersonalTypoEntry>> personal_typos_;
};

#ifndef T9_ALGO_ONLY_BUILD
class T9CorrectionTranslator : public Translator, public TranslatorOptions {
 public:
  explicit T9CorrectionTranslator(const Ticket& ticket);
  ~T9CorrectionTranslator() override = default;

  an<Translation> Query(const string& input, const Segment& segment) override;

 private:
  T9CorrectionConfig config_;
  bool is_pinyin_schema_ = false;
  double translator_initial_quality_ = 0.0;
  the<Dictionary> dict_;
  the<UserDictionary> user_dict_;
};
#endif  // T9_ALGO_ONLY_BUILD

}  // namespace rime

#endif  // RIME_T9_CORRECTION_TRANSLATOR_H_
