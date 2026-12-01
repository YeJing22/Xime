#include "t9_correction_translator.h"

#include <algorithm>
#include <cmath>
#include <cstdlib>
#include <sstream>
#include <unordered_map>
#include <unordered_set>

#include "t9_log.h"
#include "t9_pinyin_map.h"
#include "t9_processor.h"

#include <rime/algo/syllabifier.h>
#include <rime/candidate.h>
#include <rime/config.h>
#include <rime/engine.h>
#include <rime/schema.h>
#include <rime/segmentation.h>

namespace rime {

// ════════════════════════════════════════════════════════════════
// T9CorrectionState（线程安全侧信道 + 个人错题本内存表）
// ════════════════════════════════════════════════════════════════

T9CorrectionState& T9CorrectionState::Instance() {
  static T9CorrectionState state;
  return state;
}

void T9CorrectionState::SetEnabled(bool enabled) {
  std::lock_guard<std::mutex> lock(mutex_);
  enabled_ = enabled;
  if (!enabled_) taps_.clear();
}

bool T9CorrectionState::enabled() const {
  std::lock_guard<std::mutex> lock(mutex_);
  return enabled_;
}

void T9CorrectionState::PushTap(char digit, float off_x, float off_y, bool has_offset) {
  std::lock_guard<std::mutex> lock(mutex_);
  if (!enabled_) return;
  T9TapInfo t;
  t.digit = digit;
  t.has_offset = has_offset && std::isfinite(off_x) && std::isfinite(off_y);
  t.off_x = t.has_offset ? off_x : 0.0f;
  t.off_y = t.has_offset ? off_y : 0.0f;
  taps_.push_back(t);
  if (taps_.size() > kMaxTaps) {
    taps_.erase(taps_.begin(), taps_.end() - kMaxTaps);
  }
}

void T9CorrectionState::PopTap() {
  std::lock_guard<std::mutex> lock(mutex_);
  if (!taps_.empty()) taps_.pop_back();
}

void T9CorrectionState::ClearTaps() {
  std::lock_guard<std::mutex> lock(mutex_);
  taps_.clear();
}

void T9CorrectionState::TrimToLength(size_t len) {
  std::lock_guard<std::mutex> lock(mutex_);
  if (len == 0) {
    taps_.clear();
  } else if (taps_.size() > len) {
    taps_.erase(taps_.begin(), taps_.end() - len);
  }
}

void T9CorrectionState::SetChannelParams(float sigma_x, float sigma_y) {
  std::lock_guard<std::mutex> lock(mutex_);
  if (sigma_x > 0.05f && sigma_y > 0.05f) {
    sigma_x_ = sigma_x;
    sigma_y_ = sigma_y;
  } else {
    sigma_x_ = 0.0f;
    sigma_y_ = 0.0f;
  }
}

float T9CorrectionState::sigma_x() const {
  std::lock_guard<std::mutex> lock(mutex_);
  return sigma_x_;
}

float T9CorrectionState::sigma_y() const {
  std::lock_guard<std::mutex> lock(mutex_);
  return sigma_y_;
}

void T9CorrectionState::SyncPersonalTypos(const std::string& serialized) {
  std::unordered_map<std::string, std::vector<T9PersonalTypoEntry>> parsed;
  std::istringstream iss(serialized);
  std::string line;
  while (std::getline(iss, line)) {
    if (!line.empty() && line.back() == '\r') line.pop_back();
    if (line.empty()) continue;
    const size_t t1 = line.find('\t');
    if (t1 == std::string::npos) continue;
    const size_t t2 = line.find('\t', t1 + 1);
    if (t2 == std::string::npos) continue;
    const size_t t3 = line.find('\t', t2 + 1);

    std::string wrong = line.substr(0, t1);
    std::string text = line.substr(t1 + 1, t2 - t1 - 1);
    std::string pinyin = (t3 == std::string::npos)
                             ? line.substr(t2 + 1)
                             : line.substr(t2 + 1, t3 - t2 - 1);
    int count = (t3 == std::string::npos) ? 2 : std::atoi(line.substr(t3 + 1).c_str());
    if (wrong.empty() || text.empty()) continue;
    parsed[wrong].push_back(T9PersonalTypoEntry{std::move(text), std::move(pinyin), count});
  }
  for (auto& kv : parsed) {
    std::sort(kv.second.begin(), kv.second.end(),
              [](const T9PersonalTypoEntry& a, const T9PersonalTypoEntry& b) {
                return a.count > b.count;
              });
  }
  std::lock_guard<std::mutex> lock(mutex_);
  personal_typos_ = std::move(parsed);
}

std::vector<T9PersonalTypoEntry> T9CorrectionState::LookupPersonalTypos(
    const std::string& wrong_digits) const {
  std::lock_guard<std::mutex> lock(mutex_);
  auto it = personal_typos_.find(wrong_digits);
  if (it == personal_typos_.end()) return {};
  return it->second;
}

bool T9CorrectionState::AlignTapsFor(const std::string& code,
                                     std::vector<T9TapInfo>* out) const {
  std::lock_guard<std::mutex> lock(mutex_);
  if (!out || code.empty()) return false;
  const size_t n = code.size();
  out->assign(n, T9TapInfo{});
  for (size_t i = 0; i < n; ++i) {
    (*out)[i].digit = code[i];
    (*out)[i].has_offset = false;
  }
  if (taps_.size() < n) {
    return true;
  }
  const size_t off = taps_.size() - n;
  size_t matched = 0;
  for (size_t i = 0; i < n; ++i) {
    if (taps_[off + i].digit == code[i]) ++matched;
  }
  if (matched * 2 < n) {
    return true;
  }
  for (size_t i = 0; i < n; ++i) {
    if (taps_[off + i].digit == code[i]) {
      (*out)[i] = taps_[off + i];
    }
  }
  return true;
}

// ════════════════════════════════════════════════════════════════
// T9CorrectionTranslator
// ════════════════════════════════════════════════════════════════

namespace {

struct T9DictLookup {
  T9CodeEval eval;
  double best_quality_weight = -100.0;
  std::vector<an<DictEntry>> entries;
};

std::string BuildPinyinFromEntry(Dictionary* dict, const an<DictEntry>& e) {
  if (!dict || !dict->primary_table() || !e || e->code.empty()) return "";
  std::string out;
  for (size_t i = 0; i < e->code.size(); ++i) {
    std::string syl = dict->primary_table()->GetSyllableById(e->code[i]);
    if (syl.empty()) continue;
    if (!out.empty()) out += ' ';
    out += NormalizePinyinComment(syl);
  }
  return out;
}

T9DictLookup LookupExactT9Code(Dictionary* dict,
                               UserDictionary* user_dict,
                               const std::string& code,
                               const hash_set<std::string>* blacklist,
                               size_t max_entries,
                               bool use_user_dict) {
  T9DictLookup r;
  if (code.empty() || !dict || !dict->loaded() || !dict->prism()) return r;

  float lang = -30.0f;
  T9CodeState state = T9CodeState::kEmpty;

  Syllabifier syllabifier;
  SyllableGraph graph;
  const int furthest = syllabifier.BuildSyllableGraph(code, *dict->prism(), &graph);
  if (furthest >= static_cast<int>(code.size())) {
    state = T9CodeState::kFragment;
    lang = -6.0f;

    if (use_user_dict && user_dict && user_dict->loaded()) {
      auto user_buckets = user_dict->Lookup(graph, 0);
      if (user_buckets) {
        auto full = user_buckets->find(code.size());
        if (full != user_buckets->end()) {
          UserDictEntryIterator& uter = full->second;
          for (; !uter.exhausted() && r.entries.size() < max_entries; uter.Next()) {
            const an<DictEntry>& e = uter.Peek();
            if (!e || e->text.empty()) continue;
            const float w = static_cast<float>(e->weight) + 0.5f;
            lang = std::max(lang, w);
            r.best_quality_weight = std::max(r.best_quality_weight, e->weight + 0.5);
            r.eval.has_entry = true;
            state = T9CodeState::kWord;
            r.entries.push_back(e);
          }
        }
      }
    }

    auto buckets = dict->LookupAll(graph, {0}, blacklist);
    const auto start_it = buckets.find(0);
    if (start_it != buckets.end() && start_it->second) {
      const auto full = start_it->second->find(code.size());
      if (full != start_it->second->end()) {
        DictEntryIterator& iter = full->second;
        for (; !iter.exhausted() && r.entries.size() < max_entries; iter.Next()) {
          const an<DictEntry>& e = iter.Peek();
          if (!e || e->text.empty()) continue;
          const double raw_weight = e->weight + 18.420680743952367;
          const float w = raw_weight > -30.0 ? static_cast<float>(raw_weight) : 0.0f;
          lang = std::max(lang, w);
          r.best_quality_weight = std::max(r.best_quality_weight, e->weight);
          r.eval.has_entry = true;
          state = T9CodeState::kWord;
          r.entries.push_back(e);
        }
      }
    }
  }

  r.eval.state = state;
  r.eval.lang_weight = lang;
  return r;
}

}  // namespace

T9CorrectionTranslator::T9CorrectionTranslator(const Ticket& ticket)
    : Translator(ticket), TranslatorOptions(ticket) {
  if (!engine_) return;
  if (auto* schema = ticket.schema) {
    if (auto* config = schema->config()) {
      if (auto translators = config->GetList("engine/translators")) {
        for (auto it = translators->begin(); it != translators->end(); ++it) {
          auto value = As<ConfigValue>(*it);
          if (value && value->str() == "script_translator") {
            is_pinyin_schema_ = true;
            break;
          }
        }
      }
      config->GetDouble("translator/initial_quality", &translator_initial_quality_);
      double d = 0.0;
      if (config->GetDouble("t9_correction/lambda", &d)) config_.lambda = static_cast<float>(d);
      if (config->GetDouble("t9_correction/margin_word", &d)) config_.margin_word = static_cast<float>(d);
      if (config->GetDouble("t9_correction/margin_dead", &d)) config_.margin_dead = static_cast<float>(d);
      config->GetInt("t9_correction/max_candidates", &config_.max_candidates);
    }
  }
  if (!is_pinyin_schema_) return;

  if (auto dictionary = Dictionary::Require("dictionary")) {
    dict_.reset(dictionary->Create(Ticket(engine_, "translator")));
    if (dict_) dict_->Load();
  }
  if (auto user_dictionary = UserDictionary::Require("user_dictionary")) {
    user_dict_.reset(user_dictionary->Create(Ticket(engine_, "translator")));
    if (user_dict_) {
      user_dict_->Load();
      if (dict_) user_dict_->Attach(dict_->primary_table(), dict_->prism());
    }
  }
}

an<Translation> T9CorrectionTranslator::Query(const string& input,
                                              const Segment& segment) {
  if (!is_pinyin_schema_) return nullptr;
  auto& state = T9CorrectionState::Instance();
  if (!state.enabled()) return nullptr;
  if (!dict_ || !dict_->loaded()) return nullptr;
  if (!segment.HasTag("abc") && !segment.HasAnyTagIn(tags())) return nullptr;

  // 用户已在左侧锁定拼音时自动退避，不干扰精细选音节
  if (auto* proc = T9ProcessorRequire()) {
    if (!proc->GetSelections().empty()) return nullptr;
  }

  const int len = static_cast<int>(input.size());
  if (len < config_.min_code_length || len > config_.max_code_length) return nullptr;
  for (char c : input) {
    if (!IsT9LetterDigit(c)) return nullptr;
  }

  std::unordered_map<std::string, T9DictLookup> lookup_cache;
  auto lookup = [&](const std::string& c) -> const T9DictLookup& {
    auto it = lookup_cache.find(c);
    if (it == lookup_cache.end()) {
      it = lookup_cache.emplace(
          c, LookupExactT9Code(dict_.get(), user_dict_.get(), c,
                               &blacklist(), 2, !IsUserDictDisabledFor(c))).first;
    }
    return it->second;
  };

  const auto personal = state.LookupPersonalTypos(input);
  std::vector<T9TapInfo> taps;
  state.AlignTapsFor(input, &taps);

  T9CorrectionConfig cfg = config_;
  if (state.sigma_x() > 0.05f && state.sigma_y() > 0.05f) {
    cfg.sigma_x = state.sigma_x();
    cfg.sigma_y = state.sigma_y();
  }

  auto hits = RankT9Corrections(
      input, taps, cfg,
      [&](const std::string& c) -> T9CodeEval { return lookup(c).eval; });

  if (personal.empty() && hits.empty()) return nullptr;

  const T9DictLookup& base_lk = lookup(input);
  const bool base_has_word = base_lk.eval.has_entry;
  const double base_quality =
      base_has_word ? std::max(std::exp(base_lk.best_quality_weight), 1e-9) : 0.0;

  auto translation = New<FifoTranslation>();
  std::unordered_set<std::string> seen;
  int produced = 0;

  // ── 轨道 2 优先：个人自学习错题本命中（O(1) 精确匹配你真实重打过的习惯错码）──
  for (const auto& p : personal) {
    if (produced >= cfg.max_candidates) break;
    if (p.text.empty() || !seen.insert(p.text).second) continue;
    const double cand_quality =
        translator_initial_quality_ +
        (!base_has_word ? 5.0 : (base_quality - 0.02));
    const std::string norm_py = NormalizePinyinComment(p.pinyin);
    const std::string comment = norm_py.empty()
                                    ? std::string(1, kT9CorrectionCommentPrefix)
                                    : (std::string(1, kT9CorrectionCommentPrefix) + norm_py);
    auto cand = New<SimpleCandidate>(
        kT9CorrectionCandidateType,
        segment.start,
        segment.end,
        p.text,
        comment,
        norm_py.empty() ? p.text : norm_py);
    cand->set_quality(cand_quality);
    translation->Append(cand);
    ++produced;
  }

  // ── 轨道 1 补充：物理压线邻键纠错 ──
  for (const auto& hit : hits) {
    if (produced >= cfg.max_candidates) break;
    const T9DictLookup& lk = lookup(hit.code);
    const double raw_q = std::max(std::exp(lk.best_quality_weight), 1e-9);
    const double cand_quality =
        translator_initial_quality_ +
        (hit.promote_to_top ? (raw_q + 2.0) : (std::min(raw_q, base_quality) - 0.05));
    for (const auto& e : lk.entries) {
      if (!e || e->text.empty() || !seen.insert(e->text).second) continue;
      std::string pinyin = BuildPinyinFromEntry(dict_.get(), e);
      std::string comment = pinyin.empty()
                                ? std::string(1, kT9CorrectionCommentPrefix)
                                : (std::string(1, kT9CorrectionCommentPrefix) + pinyin);
      auto cand = New<SimpleCandidate>(
          kT9CorrectionCandidateType,
          segment.start,
          segment.end,
          e->text,
          comment,
          pinyin.empty() ? e->text : pinyin);
      cand->set_quality(cand_quality);
      translation->Append(cand);
      ++produced;
      if (produced >= cfg.max_candidates) break;
    }
  }
  if (produced == 0) return nullptr;
  return translation;
}

}  // namespace rime
